import { RecommendationEnv, ServiceError, type WorkersAiBinding } from './types';

const MAX_WAV_BYTES = 640_044; // At most 20 seconds of 16 kHz, mono, PCM16 audio.
const GROQ_TRANSCRIPTION_URL = 'https://api.groq.com/openai/v1/audio/transcriptions';
const WORKERS_AI_WHISPER_MODEL = '@cf/openai/whisper-large-v3-turbo';

export async function boundedBytes(body: ReadableStream<Uint8Array> | null, maximum: number): Promise<Uint8Array> {
  if (!body) throw new ServiceError('INVALID_AUDIO', 'Missing audio sample', 400, false);
  const reader = body.getReader();
  const chunks: Uint8Array[] = [];
  let size = 0;
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      size += value.length;
      if (size > maximum) {
        await reader.cancel();
        throw new ServiceError('PAYLOAD_TOO_LARGE', 'Audio sample is too large', 413, false);
      }
      chunks.push(value);
    }
  } finally { reader.releaseLock(); }
  const result = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) { result.set(chunk, offset); offset += chunk.length; }
  return result;
}

export function validateSubtitleWav(bytes: Uint8Array): number {
  if (bytes.length < 128_044 || bytes.length > MAX_WAV_BYTES) throw new ServiceError('INVALID_AUDIO', 'Use a 4–20 second audio sample', 400, false);
  const data = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const tag = (offset: number) => new TextDecoder().decode(bytes.subarray(offset, offset + 4));
  if (tag(0) !== 'RIFF' || tag(8) !== 'WAVE' || tag(12) !== 'fmt ' || tag(36) !== 'data' ||
      data.getUint32(4, true) !== bytes.length - 8 || data.getUint32(16, true) !== 16 ||
      data.getUint16(20, true) !== 1 || data.getUint16(22, true) !== 1 || data.getUint32(24, true) !== 16000 ||
      data.getUint32(28, true) !== 32000 || data.getUint16(32, true) !== 2 || data.getUint16(34, true) !== 16 ||
      data.getUint32(40, true) !== bytes.length - 44 || (bytes.length - 44) % 2 !== 0) {
    throw new ServiceError('INVALID_AUDIO', 'Expected mono PCM16 WAV at 16 kHz', 400, false);
  }
  return (bytes.length - 44) / 32000;
}

export function speechTimingWords(raw: unknown, duration: number): { language: string; words: { text: string; start: number; end: number }[] } {
  const value = raw as { language?: unknown; words?: unknown; segments?: unknown };
  if (!value || !Array.isArray(value.words) || !Array.isArray(value.segments)) throw new ServiceError('INVALID_SPEECH_RESPONSE', 'Speech timing was unavailable', 502, true);
  const speech = value.segments.filter((segment): segment is { start: number; end: number } => {
    if (!segment || typeof segment !== 'object') return false;
    const s = segment as Record<string, unknown>;
    return typeof s.start === 'number' && typeof s.end === 'number' &&
      typeof s.no_speech_prob === 'number' && s.no_speech_prob < 0.72 &&
      typeof s.avg_logprob === 'number' && s.avg_logprob > -1.35;
  });
  const words = value.words.slice(0, 240).flatMap(item => {
    if (!item || typeof item !== 'object') return [];
    const w = item as Record<string, unknown>;
    if (typeof w.word !== 'string' || w.word.length > 120 || typeof w.start !== 'number' || typeof w.end !== 'number' ||
        !Number.isFinite(w.start) || !Number.isFinite(w.end) || w.start < 0 || w.end <= w.start || w.end > duration + 0.5 ||
        // Word and segment timestamps are independently estimated. A boundary
        // word may straddle adjacent segments; requiring complete containment
        // silently deletes real phrase onsets/endings needed by mobile sync.
        !speech.some(s => Math.min(w.end as number, s.end) - Math.max(w.start as number, s.start) >=
          Math.min(0.05, ((w.end as number) - (w.start as number)) * 0.2))) return [];
    return [{ text: w.word.trim(), start: w.start, end: w.end }];
  });
  return { language: typeof value.language === 'string' ? value.language.slice(0, 30) : '', words };
}

function uint8ToBase64(bytes: Uint8Array): string {
  const chunkSize = 0x8000;
  let binary = '';
  for (let i = 0; i < bytes.length; i += chunkSize) {
    const slice = bytes.subarray(i, Math.min(i + chunkSize, bytes.length));
    binary += String.fromCharCode(...slice);
  }
  return btoa(binary);
}

async function transcribeViaGroq(
  bytes: Uint8Array,
  languageHint: string,
  model: string,
  apiKey: string,
): Promise<{ ok: boolean; status: number; json: unknown | null }> {
  const form = new FormData();
  form.set('file', new Blob([bytes], { type: 'audio/wav' }), 'sample.wav');
  form.set('model', model);
  if (languageHint) form.set('language', languageHint);
  form.set('response_format', 'verbose_json');
  form.set('temperature', '0');
  form.append('timestamp_granularities[]', 'word');
  form.append('timestamp_granularities[]', 'segment');
  let upstream: Response;
  try {
    upstream = await fetch(GROQ_TRANSCRIPTION_URL, {
      method: 'POST',
      headers: { Authorization: `Bearer ${apiKey}` },
      body: form,
      signal: AbortSignal.timeout(18_000),
    });
  } catch {
    return { ok: false, status: 504, json: null };
  }
  if (!upstream.ok) {
    await upstream.body?.cancel();
    return { ok: false, status: upstream.status, json: null };
  }
  try {
    const raw = await boundedBytes(upstream.body, 262_144);
    return { ok: true, status: 200, json: JSON.parse(new TextDecoder().decode(raw)) };
  } catch {
    return { ok: false, status: 502, json: null };
  }
}

async function transcribeViaWorkersAi(
  bytes: Uint8Array,
  languageHint: string,
  ai: WorkersAiBinding,
  duration: number,
): Promise<{ language: string; words: { text: string; start: number; end: number }[] } | null> {
  const input: Record<string, unknown> = {
    audio: uint8ToBase64(bytes),
    task: 'transcribe',
    vad_filter: true,
  };
  if (languageHint) input.language = languageHint;
  let result: unknown;
  try {
    result = await ai.run(WORKERS_AI_WHISPER_MODEL, input);
  } catch {
    return null;
  }
  if (!result || typeof result !== 'object') return null;
  const payload = result as {
    language?: unknown;
    transcription_info?: { language?: unknown };
    words?: unknown;
    segments?: unknown;
  };
  const langRaw = typeof payload.language === 'string'
    ? payload.language
    : typeof payload.transcription_info?.language === 'string'
      ? payload.transcription_info.language
      : languageHint;
  const language = langRaw.slice(0, 30);

  if (Array.isArray(payload.words) && Array.isArray(payload.segments)) {
    try {
      return speechTimingWords({ language, words: payload.words, segments: payload.segments }, duration);
    } catch {
      // Fall through to segment synthesis.
    }
  }

  if (!Array.isArray(payload.segments)) return null;
  const words: { text: string; start: number; end: number }[] = [];
  for (const segItem of payload.segments) {
    if (words.length >= 240) break;
    if (!segItem || typeof segItem !== 'object') continue;
    const s = segItem as Record<string, unknown>;
    const start = s.start;
    const end = s.end;
    const text = typeof s.text === 'string' ? s.text.trim() : '';
    if (typeof start !== 'number' || typeof end !== 'number' || !Number.isFinite(start) || !Number.isFinite(end)) continue;
    if (start < 0 || end <= start || end > duration + 0.5 || text.length === 0) continue;
    const hasQuality = typeof s.no_speech_prob === 'number' && typeof s.avg_logprob === 'number';
    if (hasQuality && ((s.no_speech_prob as number) >= 0.72 || (s.avg_logprob as number) <= -1.35)) continue;

    // If Workers AI returns word timestamps inside a segment, use them directly.
    if (Array.isArray(s.words) && s.words.length > 0) {
      for (const wItem of s.words) {
        if (words.length >= 240) break;
        if (!wItem || typeof wItem !== 'object') continue;
        const w = wItem as Record<string, unknown>;
        const wt = typeof w.word === 'string' ? w.word.trim() : '';
        if (wt && typeof w.start === 'number' && typeof w.end === 'number' &&
            Number.isFinite(w.start) && Number.isFinite(w.end) && w.start >= 0 && w.end > w.start && w.end <= duration + 0.5) {
          words.push({ text: wt, start: w.start, end: w.end });
        }
      }
      continue;
    }

    const tokens = text.split(/\s+/).filter(Boolean);
    if (tokens.length === 0) continue;
    const segDur = end - start;
    const step = segDur / tokens.length;
    for (let i = 0; i < tokens.length && words.length < 240; i++) {
      words.push({
        text: tokens[i].slice(0, 120),
        start: start + i * step,
        end: start + (i + 1) * step,
      });
    }
  }
  return { language, words };
}

/** Only bounded PCM samples are accepted; this endpoint never fetches a client-supplied URL. */
export async function subtitleAudioTiming(request: Request, env: RecommendationEnv): Promise<Response> {
  if (!env.GROQ_API_KEY && !env.AI) throw new ServiceError('SPEECH_UNAVAILABLE', 'Audio matching is unavailable', 503, true);
  if (!request.headers.get('content-type')?.startsWith('audio/wav')) throw new ServiceError('INVALID_AUDIO', 'Expected WAV audio', 415, false);
  const rawLang = new URL(request.url).searchParams.get('language')?.trim().toLowerCase() ?? '';
  const languageHint = /^[a-z]{2}$/.test(rawLang) ? rawLang : '';
  const bytes = await boundedBytes(request.body, MAX_WAV_BYTES);
  const duration = validateSubtitleWav(bytes);
  const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))).map(b => b.toString(16).padStart(2, '0')).join('');
  const cacheKey = new Request(`https://subtitle-timing.aliflix.invalid/v3/${languageHint || 'auto'}/${hash}`);
  const cached = await caches.default.match(cacheKey);
  if (cached) return cached;

  let timing: { language: string; words: { text: string; start: number; end: number }[]; interpolated?: boolean } | null = null;

  if (env.GROQ_API_KEY) {
    for (const model of ['whisper-large-v3', 'whisper-large-v3-turbo']) {
      const attempt = await transcribeViaGroq(bytes, languageHint, model, env.GROQ_API_KEY);
      if (attempt.ok && attempt.json != null) {
        try {
          timing = speechTimingWords(attempt.json, duration);
          break;
        } catch {
          // Malformed upstream JSON: fall through to turbo / Workers AI instead of failing hard.
        }
      }
    }
  }

  if (!timing && env.AI) {
    const aiResult = await transcribeViaWorkersAi(bytes, languageHint, env.AI, duration);
    if (aiResult) {
      timing = { ...aiResult, interpolated: true };
    }
  }

  if (!timing) {
    throw new ServiceError('SPEECH_UNAVAILABLE', 'Audio matching is temporarily unavailable', 503, true);
  }

  const cacheMaxAge = timing.words.length > 0 ? 86400 : 0;
  const response = Response.json(timing, {
    headers: { 'Cache-Control': cacheMaxAge > 0 ? `public, max-age=${cacheMaxAge}` : 'no-store' },
  });
  if (timing.words.length > 0) {
    await caches.default.put(cacheKey, response.clone());
  }
  return response;
}

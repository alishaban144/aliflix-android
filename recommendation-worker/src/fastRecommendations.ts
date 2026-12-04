import {
  cleanGeminiJsonText,
  extractCompletedJsonObjects,
  GEMINI_4_LIVE_MODEL,
  Gemini4LiveError,
  raceGemini4LiveAcrossKeys,
} from './gemini4Live';
import { type GeminiKeySlot } from './geminiKeys';
import { estimateGeminiInput } from './geminiQuota';
import { z } from 'zod';
import type { RecommendationEnv } from './types';
import { ServiceError } from './types';

const Pick = z.object({
  title: z.string().trim().min(1).max(180),
  year: z.number().int().min(1870).max(2200),
  why: z.unknown().optional().transform(value => typeof value === 'string' ? value.trim().slice(0, 180) || undefined : undefined),
});

export const FastPicksSchema = z.object({
  candidates: z.array(z.unknown()).max(32).transform(items => items.flatMap(item => {
    const pick = Pick.safeParse(item);
    return pick.success ? [pick.data] : [];
  })),
});

export type CuratedPick = z.infer<typeof Pick>;

const CURATION_SYSTEM_PROMPT =
  "You are Aliflix's cinema & television curator on Gemini 4 Live. Curate real, released films or TV series that genuinely match the complete viewer request (authoritative mediaType, every constraint, era, exclusions, and tone). For Similar, prioritize the closest substantive creative, narrative, psychological, and tonal affinities while excluding the anchors. Cover international, independent, and classic works where fitting; never pad with superficial genre overlap. Immediately call recommend_titles ONCE with your ranked picks (best matches first, up to targetCount, each with canonical title, integer release year, and crisp 4-8 word spoiler-free why in the viewer's language). Do not speak.";

export async function gemini4LiveRecommendationPicks<T extends { count?: number }>(
  env: RecommendationEnv,
  input: T,
  signal: AbortSignal,
  onPick?: (pick: CuratedPick, index: number) => void,
): Promise<{ picks: CuratedPick[]; model: string; keySlot?: GeminiKeySlot }> {
  const maxItems = Math.min(32, (input.count ?? 12) + 8);
  const maxOutputTokens = Math.min(3_200, Math.max(900, maxItems * 120));
  const payload = JSON.stringify({ ...input, targetCount: maxItems });
  const inputTokens = estimateGeminiInput(payload) + 320;
  try {
    const res = await raceGemini4LiveAcrossKeys(
      env,
      signal,
      18_000,
      inputTokens,
      (socket, attemptSignal) =>
        streamGemini4LivePicks(socket, payload, maxOutputTokens, maxItems, attemptSignal, onPick),
    );
    return { picks: res.data, model: GEMINI_4_LIVE_MODEL, keySlot: res.keySlot };
  } catch (error) {
    const quota =
      (error instanceof ServiceError && (error.code === 'AI_QUOTA' || error.status === 429)) ||
      (error instanceof Gemini4LiveError && error.status === 429);
    throw new ServiceError(quota ? 'AI_QUOTA' : 'GEMINI_UNAVAILABLE', 'Recommendations unavailable', quota ? 429 : 503, true);
  }
}

/** Legacy exported wrappers redirected exclusively to Gemini 4 Live. */
export async function hydrogenRecommendationPicks<T extends { count: number }>(
  env: RecommendationEnv,
  input: T,
  signal: AbortSignal,
  _retain?: (promise: Promise<unknown>) => void,
  onPick?: (pick: CuratedPick, index: number) => void,
) {
  return gemini4LiveRecommendationPicks(env, input, signal, onPick);
}

export async function liveRecommendationPicks(
  env: RecommendationEnv,
  input: unknown,
  signal: AbortSignal,
  onPick?: (pick: CuratedPick, index: number) => void,
): Promise<CuratedPick[]> {
  const payload = input && typeof input === 'object' ? (input as { count?: number }) : {};
  const result = await gemini4LiveRecommendationPicks(env, payload, signal, onPick);
  return result.picks;
}

function streamGemini4LivePicks(
  socket: WebSocket,
  payload: string,
  maxOutputTokens: number,
  maxItems: number,
  deadline: AbortSignal,
  onPick?: (pick: CuratedPick, index: number) => void,
): Promise<CuratedPick[]> {
  return new Promise((resolve, reject) => {
    let settled = false;
    let rawBytes = 0;
    let textBuffer = '';
    let scanOffset = 0;
    const emitted: CuratedPick[] = [];
    const seen = new Set<string>();

    const emitValidated = (candidate: unknown) => {
      const parsed = Pick.safeParse(candidate);
      if (!parsed.success) return;
      const dedupeKey = `${parsed.data.title.toLowerCase()}:${parsed.data.year}`;
      if (seen.has(dedupeKey) || emitted.length >= maxItems) return;
      seen.add(dedupeKey);
      const index = emitted.length;
      emitted.push(parsed.data);
      onPick?.(parsed.data, index);
    };

    const finish = (picks?: CuratedPick[], error?: unknown) => {
      if (settled) return;
      settled = true;
      deadline.removeEventListener('abort', onAbort);
      socket.removeEventListener('message', onMessage);
      socket.removeEventListener('close', onClosed);
      socket.removeEventListener('error', onClosed);
      try { socket.close(1000, 'Complete'); } catch {}
      if (picks?.length) resolve(picks);
      else reject(error || new ServiceError('GEMINI_UNAVAILABLE', 'Recommendations unavailable', 503, true));
    };

    const onAbort = () => finish(undefined, deadline.reason);
    const onClosed = (event?: Event) => {
      const close = event as CloseEvent | undefined;
      const quota = close?.code === 4429 || /quota|RESOURCE_EXHAUSTED|429/i.test(close?.reason || '');
      finish(
        emitted.length ? emitted : undefined,
        new ServiceError(quota ? 'AI_QUOTA' : 'GEMINI_UNAVAILABLE', 'Recommendations unavailable', quota ? 429 : 503, true),
      );
    };

    const onMessage = async (event: MessageEvent) => {
      try {
        const raw = typeof event.data === 'string'
          ? event.data
          : event.data instanceof Blob
            ? await event.data.text()
            : new TextDecoder().decode(event.data as ArrayBuffer);
        if (settled) return;
        rawBytes += raw.length;
        if (rawBytes > 196_608) throw Error('RESPONSE_LIMIT');
        const data = JSON.parse(raw) as {
          error?: { code?: number; status?: string; message?: string };
          setupComplete?: unknown;
          toolCall?: { functionCalls?: Array<{ name?: string; args?: unknown }> };
          serverContent?: {
            modelTurn?: { parts?: Array<{ text?: unknown; thought?: boolean }> };
            outputTranscription?: { text?: unknown };
            turnComplete?: boolean;
          };
        };

        if (data.error) {
          const limited = data.error.code === 429 || data.error.status === 'RESOURCE_EXHAUSTED';
          throw new ServiceError(limited ? 'AI_QUOTA' : 'GEMINI_UNAVAILABLE', 'Recommendations unavailable', limited ? 429 : 503, true);
        }

        if (data.setupComplete) {
          socket.send(JSON.stringify({
            clientContent: {
              turns: [{ role: 'user', parts: [{ text: payload }] }],
              turnComplete: true,
            },
          }));
          return;
        }

        for (const call of data.toolCall?.functionCalls || []) {
          if (call.name === 'recommend_titles') {
            for (const item of FastPicksSchema.parse(call.args).candidates) emitValidated(item);
            if (emitted.length) {
              finish(emitted);
              return;
            }
          }
        }

        const parts = data.serverContent?.modelTurn?.parts;
        if (Array.isArray(parts)) {
          for (const part of parts) {
            if (!part.thought && typeof part.text === 'string' && part.text.length > 0) {
              textBuffer += part.text;
            }
          }
        }
        const tx = data.serverContent?.outputTranscription?.text;
        if (typeof tx === 'string' && tx.length > 0 && !parts?.some(p => !p.thought && typeof p.text === 'string' && p.text.length > 0)) {
          textBuffer += tx;
        }

        if (textBuffer.length > scanOffset) {
          const { objects, nextOffset } = extractCompletedJsonObjects(textBuffer, scanOffset);
          scanOffset = nextOffset;
          for (const obj of objects) emitValidated(obj);
        }

        if (data.serverContent?.turnComplete) {
          if (!emitted.length && textBuffer.trim()) {
            const cleaned = cleanGeminiJsonText(textBuffer);
            const fallback = runParseCandidates(cleaned);
            for (const item of fallback) emitValidated(item);
          }
          finish(emitted.length ? emitted : undefined, new ServiceError('GEMINI_UNAVAILABLE', 'No recommendations returned', 503, true));
        }
      } catch (error) {
        finish(emitted.length ? emitted : undefined, error);
      }
    };

    socket.addEventListener('message', onMessage);
    socket.addEventListener('close', onClosed);
    socket.addEventListener('error', onClosed);
    deadline.addEventListener('abort', onAbort, { once: true });
    socket.accept();
    if (deadline.aborted) {
      onAbort();
      return;
    }

    socket.send(JSON.stringify({
      setup: {
        model: `models/${GEMINI_4_LIVE_MODEL}`,
        generationConfig: {
          responseModalities: ['AUDIO'],
          maxOutputTokens,
          thinkingConfig: { thinkingLevel: 'low' },
        },
        outputAudioTranscription: {},
        systemInstruction: { parts: [{ text: CURATION_SYSTEM_PROMPT }] },
        tools: [{
          functionDeclarations: [{
            name: 'recommend_titles',
            description: 'Return ranked real title picks.',
            behavior: 'NON_BLOCKING',
            parameters: {
              type: 'OBJECT',
              properties: {
                candidates: {
                  type: 'ARRAY',
                  items: {
                    type: 'OBJECT',
                    properties: {
                      title: { type: 'STRING' },
                      year: { type: 'INTEGER' },
                      why: { type: 'STRING' },
                    },
                    required: ['title', 'year', 'why'],
                  },
                },
              },
              required: ['candidates'],
            },
          }],
        }],
      },
    }));
  });
}

function runParseCandidates(cleaned: string): CuratedPick[] {
  try {
    const parsed = JSON.parse(cleaned);
    if (Array.isArray(parsed)) return parsed.flatMap(item => { const r = Pick.safeParse(item); return r.success ? [r.data] : []; });
    if (parsed && typeof parsed === 'object' && 'candidates' in parsed) return FastPicksSchema.parse(parsed).candidates;
  } catch {}
  return cleaned
    .split(/\r?\n/)
    .map(line => line.trim().replace(/,$/, ''))
    .filter(line => line.startsWith('{') && line.endsWith('}'))
    .flatMap(line => {
      try {
        const res = Pick.safeParse(JSON.parse(line));
        return res.success ? [res.data] : [];
      } catch {
        return [];
      }
    });
}

/** Keep discovery useful during a capacity outage. Only names actually
 * returned by Tavily are considered; TMDB still supplies every displayed card. */
export function tavilyCandidatePicks(answer: string, findings: Array<{ title: string; text: string }>) {
  const picks: Array<{ title: string; year: number }> = [];
  const add = (title: string, year: number) => {
    title = title.replace(/^\s*(?:\d+[.)]\s*|[-*•]\s*)/, '').replace(/[*"#]/g, '').trim();
    if (title.length > 1 && title.length <= 100 && !picks.some(p => p.title.toLowerCase() === title.toLowerCase())) picks.push({ title, year });
  };
  for (const match of answer.matchAll(/["“]([^"“”\n]{2,100})["”]/g)) add(match[1].replace(/[,;]\s*$/, ''), 0);
  for (const raw of [answer, ...findings.map(f => f.title), ...findings.filter(f => !/(?:films directed|filmography)/i.test(f.text)).map(f => f.text)]) {
    const text = raw.replace(/\*\*/g, '');
    for (const match of text.matchAll(/([\p{L}\p{N}][\p{L}\p{N} .:'’!&–-]{1,99})\s*\(((?:18|19|20)\d{2})(?:\s+film)?\)/gu)) add(match[1], Number(match[2]));
    for (const line of text.split('\n')) {
      const match = /^\s*(?:[-*•]|\d+[.)])\s+(.+?)(?:\s+[-–—]\s+|$)/.exec(line);
      if (match && !/\(\d{4}\)/.test(match[1])) add(match[1], 0);
    }
  }
  for (const finding of findings) {
    const name = finding.title.replace(/\s*(?:\(\d{4}(?: film)?\))?\s*(?:[-|]\s*(?:Wikipedia|Rotten Tomatoes|Official Trailer).*)$/i, '').trim();
    if (name !== finding.title && !/\b(?:best|movies|shows|list|trailers)\b/i.test(name)) add(name, 0);
  }
  return picks.slice(0, 24);
}

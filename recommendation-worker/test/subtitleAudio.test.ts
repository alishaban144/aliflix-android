import { afterEach, expect, it, vi } from 'vitest';
import { boundedBytes, speechTimingWords, subtitleAudioTiming, validateSubtitleWav } from '../src/subtitleAudio';
import worker from '../src/index';

function wav(seconds = 4) {
  const bytes = new Uint8Array(44 + seconds * 32000), data = new DataView(bytes.buffer);
  const tag = (at: number, text: string) => bytes.set(new TextEncoder().encode(text), at);
  tag(0, 'RIFF'); tag(8, 'WAVE'); tag(12, 'fmt '); tag(36, 'data');
  data.setUint32(4, bytes.length - 8, true); data.setUint32(16, 16, true);
  data.setUint16(20, 1, true); data.setUint16(22, 1, true); data.setUint32(24, 16000, true);
  data.setUint32(28, 32000, true); data.setUint16(32, 2, true); data.setUint16(34, 16, true);
  data.setUint32(40, bytes.length - 44, true); return bytes;
}
afterEach(() => vi.restoreAllMocks());
it('accepts bounded PCM and rejects malformed, stereo and oversized samples', () => {
  expect(validateSubtitleWav(wav())).toBe(4);
  for (const bytes of [wav(3), wav(21), new Uint8Array(128044)]) expect(() => validateSubtitleWav(bytes)).toThrow();
  const stereo = wav(); stereo[22] = 2; expect(() => validateSubtitleWav(stereo)).toThrow();
});
it('bounds chunked bodies even without a content length', async () => {
  await expect(boundedBytes(new Response(new Uint8Array(10)).body, 5)).rejects.toThrow('too large');
});
it('rejects silence, hallucinations and out-of-range timestamps', () => {
  const words = [{ word: 'hello', start: 1, end: 2 }, { word: 'outside', start: 9, end: 10 }];
  expect(speechTimingWords({ words, segments: [{ start: 0, end: 4, no_speech_prob: .1, avg_logprob: -.2 }] }, 4).words).toEqual([{ text: 'hello', start: 1, end: 2 }]);
  expect(speechTimingWords({ words, segments: [{ start: 0, end: 4, no_speech_prob: .9, avg_logprob: -.2 }] }, 4).words).toEqual([]);
});
it('sends only bounded audio to the fixed transcription endpoint', async () => {
  vi.spyOn(caches.default, 'match').mockResolvedValue(undefined);
  vi.spyOn(caches.default, 'put').mockResolvedValue(undefined);
  const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    expect(input).toBe('https://api.groq.com/openai/v1/audio/transcriptions');
    expect((init?.body as FormData).get('model')).toBe('whisper-large-v3');
    return Response.json({ language: 'english', words: [{ word: 'hello', start: 1, end: 2 }], segments: [{ start: 0, end: 4, no_speech_prob: .1, avg_logprob: -.2 }] });
  });
  const response = await subtitleAudioTiming(new Request('https://test/audio', { method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav() }), { GROQ_API_KEY: 'test' } as any);
  expect(response.status).toBe(200); expect(fetchMock).toHaveBeenCalledTimes(1);
});
it('retains real boundary words that overlap a confident segment without accepting silence-only words', () => {
  const words = [{ word: 'first', start: .8, end: 1.2 }, { word: 'last', start: 2.7, end: 3.2 },
    { word: 'silence', start: 3.4, end: 3.8 }];
  const segments = [{ start: 1.0, end: 3.0, no_speech_prob: .1, avg_logprob: -.2 }];
  expect(speechTimingWords({ words, segments }, 4).words).toEqual([
    { text: 'first', start: .8, end: 1.2 }, { text: 'last', start: 2.7, end: 3.2 }]);
});
it('forwards a valid ISO-639-1 language hint and isolates cache keys by language', async () => {
  const matchSpy = vi.spyOn(caches.default, 'match').mockResolvedValue(undefined);
  vi.spyOn(caches.default, 'put').mockResolvedValue(undefined);
  const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
    const lang = (init?.body as FormData).get('language');
    expect(lang).toBe('ar');
    return Response.json({
      language: 'arabic',
      words: [{ word: 'مرحبا', start: 0.4, end: 0.9 }, { word: 'بكم', start: 0.95, end: 1.4 }],
      segments: [{ start: 0.3, end: 1.5, no_speech_prob: 0.15, avg_logprob: -1.1 }],
    });
  });
  const response = await subtitleAudioTiming(
    new Request('https://test/v3/subtitles/audio-timing?language=AR', {
      method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav(),
    }),
    { GROQ_API_KEY: 'test' } as any,
  );
  expect(response.status).toBe(200);
  const json = await response.json() as { language: string; words: Array<{ text: string }> };
  expect(json.language).toBe('arabic');
  expect(json.words.map(w => w.text)).toEqual(['مرحبا', 'بكم']);
  expect((matchSpy.mock.calls[0][0] as Request).url).toContain('/v3/ar/');
  expect(fetchMock).toHaveBeenCalledTimes(1);
});

it('ignores invalid language hints cleanly and rate limits before processing audio', async () => {
  const matchSpy = vi.spyOn(caches.default, 'match').mockResolvedValue(undefined);
  vi.spyOn(caches.default, 'put').mockResolvedValue(undefined);
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
    expect((init?.body as FormData).get('language')).toBeNull();
    return Response.json({ language: 'de', words: [{ word: 'Hallo', start: 1, end: 1.4 }], segments: [{ start: 0.8, end: 1.6, no_speech_prob: 0.1, avg_logprob: -0.3 }] });
  });
  const ok = await subtitleAudioTiming(
    new Request('https://test/v3/subtitles/audio-timing?language=invalid-lang', { method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav() }),
    { GROQ_API_KEY: 'test' } as any,
  );
  expect(ok.status).toBe(200);
  expect((matchSpy.mock.calls[0][0] as Request).url).toContain('/v3/auto/');
  fetchSpy.mockClear();
  const response = await worker.fetch(new Request('https://test/v3/subtitles/audio-timing', { method: 'POST' }), { RECOMMENDATION_RATE_LIMITER: { limit: async () => ({ success: false }) } } as any);
  expect(response.status).toBe(429); expect(fetchSpy).not.toHaveBeenCalled();
});

it('falls back from Groq whisper-large-v3 429 to whisper-large-v3-turbo', async () => {
  vi.spyOn(caches.default, 'match').mockResolvedValue(undefined);
  vi.spyOn(caches.default, 'put').mockResolvedValue(undefined);
  const models: string[] = [];
  const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (_input, init) => {
    const model = String((init?.body as FormData).get('model'));
    models.push(model);
    if (model === 'whisper-large-v3') {
      return new Response('rate limited', { status: 429 });
    }
    return Response.json({
      language: 'english',
      words: [{ word: 'Fallback', start: 0.5, end: 1.0 }, { word: 'worked', start: 1.0, end: 1.5 }],
      segments: [{ start: 0.4, end: 1.6, no_speech_prob: 0.1, avg_logprob: -0.2 }],
    });
  });
  const response = await subtitleAudioTiming(
    new Request('https://test/v3/subtitles/audio-timing?language=en', {
      method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav(),
    }),
    { GROQ_API_KEY: 'test' } as any,
  );
  expect(response.status).toBe(200);
  expect(models).toEqual(['whisper-large-v3', 'whisper-large-v3-turbo']);
  const json = await response.json() as { language: string; words: Array<{ text: string }> };
  expect(json.words.map(w => w.text)).toEqual(['Fallback', 'worked']);
  expect(fetchSpy).toHaveBeenCalledTimes(2);
});

it('falls back to Workers AI @cf/openai/whisper-large-v3-turbo when both Groq models fail', async () => {
  vi.spyOn(caches.default, 'match').mockResolvedValue(undefined);
  vi.spyOn(caches.default, 'put').mockResolvedValue(undefined);
  vi.spyOn(globalThis, 'fetch').mockImplementation(async () => new Response('quota exhausted', { status: 429 }));
  const aiRun = vi.fn(async (model: string, input: Record<string, unknown>) => {
    expect(model).toBe('@cf/openai/whisper-large-v3-turbo');
    expect(typeof input.audio).toBe('string');
    expect(input.language).toBe('en');
    return {
      transcription_info: { language: 'english' },
      segments: [
        { start: 0.5, end: 2.5, text: 'Our American friends', no_speech_prob: 0.05, avg_logprob: -0.3 },
        { start: 2.6, end: 3.6, text: 'hallucination', no_speech_prob: 0.9, avg_logprob: -0.3 },
      ],
    };
  });
  const response = await subtitleAudioTiming(
    new Request('https://test/v3/subtitles/audio-timing?language=en', {
      method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav(),
    }),
    { GROQ_API_KEY: 'test', AI: { run: aiRun } } as any,
  );
  expect(response.status).toBe(200);
  expect(aiRun).toHaveBeenCalledTimes(1);
  const json = await response.json() as { language: string; words: Array<{ text: string; start: number; end: number }> };
  expect(json.language).toBe('english');
  expect(json.words.map(w => w.text)).toEqual(['Our', 'American', 'friends']);
  expect(json.words[0].start).toBeCloseTo(0.5, 3);
  expect(json.words[2].end).toBeCloseTo(2.5, 3);
});

it('handles >65KB Groq JSON, falls back on malformed JSON, and never caches empty words', async () => {
  vi.spyOn(caches.default, 'match').mockResolvedValue(undefined);
  const putSpy = vi.spyOn(caches.default, 'put').mockResolvedValue(undefined);
  const bigPadding = 'x'.repeat(80_000);
  const fetchSpy = vi.spyOn(globalThis, 'fetch')
    .mockResolvedValueOnce(new Response('not-valid-json{{{', { status: 200 }))
    .mockResolvedValueOnce(new Response(JSON.stringify({
      language: 'english',
      padding: bigPadding,
      words: [{ word: 'Recovered', start: 0.5, end: 1.0 }],
      segments: [{ start: 0.4, end: 1.2, no_speech_prob: 0.1, avg_logprob: -0.2 }],
    }), { status: 200, headers: { 'Content-Type': 'application/json' } }));

  const ok = await subtitleAudioTiming(
    new Request('https://test/v3/subtitles/audio-timing?language=en', {
      method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav(),
    }),
    { GROQ_API_KEY: 'test' } as any,
  );
  expect(ok.status).toBe(200);
  const okJson = await ok.json() as { words: Array<{ text: string }> };
  expect(okJson.words.map(w => w.text)).toEqual(['Recovered']);
  expect(fetchSpy).toHaveBeenCalledTimes(2);

  putSpy.mockClear();
  vi.spyOn(globalThis, 'fetch').mockResolvedValue(Response.json({
    language: 'english',
    words: [],
    segments: [{ start: 0, end: 4, no_speech_prob: 0.95, avg_logprob: -0.2 }],
  }));
  const empty = await subtitleAudioTiming(
    new Request('https://test/v3/subtitles/audio-timing?language=en', {
      method: 'POST', headers: { 'Content-Type': 'audio/wav' }, body: wav(),
    }),
    { GROQ_API_KEY: 'test' } as any,
  );
  expect(empty.status).toBe(200);
  expect(empty.headers.get('Cache-Control')).toBe('no-store');
  expect(putSpy).not.toHaveBeenCalled();
});

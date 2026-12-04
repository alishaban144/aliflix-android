import { afterEach, describe, expect, it, vi } from 'vitest';
import { assessRecommendationPremise, recommendDescribeTitles } from '../src/ai';

describe('Exclusive Gemini 4 Live routing over legacy Groq inputs', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('ignores GROQ_API_KEY and routes legacy groq model configs through Gemini 4 Live', async () => {
    let usedKey: string | null = null;
    const providerFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      usedKey = new Headers(init?.headers).get('x-goog-api-key');
      expect(String(input)).toContain('BidiGenerateContent');
      const pair = new WebSocketPair();
      pair[1].accept();
      pair[1].addEventListener('message', event => {
        const msg = JSON.parse(String(event.data));
        if (msg.setup) pair[1].send(JSON.stringify({ setupComplete: {} }));
        if (msg.clientContent) {
          pair[1].send(JSON.stringify({
            serverContent: {
              modelTurn: {
                parts: [{
                  text: JSON.stringify({
                    recommendations: [
                      { title: 'Arrival', releaseYear: 2016, rating: 9 },
                      { title: 'Arrival', releaseYear: 2016, rating: 9 },
                    ],
                  }),
                }],
              },
              turnComplete: true,
            },
          }));
        }
      });
      return new Response(null, { status: 101, webSocket: pair[0] });
    });
    vi.stubGlobal('fetch', providerFetch);

    const results = await recommendDescribeTitles(
      {
        GEMINI_API_KEY: 'gemini-test-key',
        GROQ_API_KEY: 'secret-test-key',
        AI_GENERATION_MODEL: 'groq-gpt-oss-120b',
      } as any,
      'first contact through language',
      'movie',
      {},
      [],
      12,
    );

    expect(usedKey).toBe('gemini-test-key');
    expect(results.map(r => r.title)).toEqual(['Arrival']);
  });

  it('fails clearly before fetch when Gemini credentials are missing even if Groq config is supplied', async () => {
    const providerFetch = vi.fn();
    vi.stubGlobal('fetch', providerFetch);

    await expect(recommendDescribeTitles(
      { AI_GENERATION_MODEL: 'groq-gpt-oss-120b' } as any,
      'a precise premise',
      'movie',
      {},
    )).rejects.toMatchObject({ code: 'GEMINI_UNAVAILABLE', retryable: true });
    expect(providerFetch).not.toHaveBeenCalled();
  });

  it('bounds an overlong assessment reason on Gemini 4 Live', async () => {
    const providerFetch = vi.fn(async () => {
      const pair = new WebSocketPair();
      pair[1].accept();
      pair[1].addEventListener('message', event => {
        const msg = JSON.parse(String(event.data));
        if (msg.setup) pair[1].send(JSON.stringify({ setupComplete: {} }));
        if (msg.clientContent) {
          pair[1].send(JSON.stringify({
            serverContent: {
              modelTurn: {
                parts: [{
                  text: JSON.stringify({
                    assessments: [{
                      index: 37,
                      relevanceScore: 0.96,
                      matchedGroupIndexes: [0, 1],
                      reason: `Extraterrestrials abduct the central character ${'with concrete supporting plot evidence '.repeat(6)}`,
                    }],
                  }),
                }],
              },
              turnComplete: true,
            },
          }));
        }
      });
      return new Response(null, { status: 101, webSocket: pair[0] });
    });
    vi.stubGlobal('fetch', providerFetch);

    const assessments = await assessRecommendationPremise(
      { GEMINI_API_KEY: 'gemini-test-key', GROQ_API_KEY: 'secret-test-key', AI_GENERATION_MODEL: 'groq-gpt-oss-120b' } as any,
      'movies about alien abduction',
      'movie',
      [{ label: 'alien', synonyms: ['alien'], weight: 1 }],
      [{
        index: 37,
        title: 'Fire in the Sky',
        releaseYear: 1993,
        overview: 'A logger disappears after an encounter.',
        genres: ['Science Fiction'],
        keywords: ['alien'],
        aiReason: 'A logger is abducted by extraterrestrials.',
        aiConfidence: 0.97,
      }],
    );

    expect(assessments).toHaveLength(1);
    expect(assessments[0].index).toBe(37);
    expect(assessments[0].reason.length).toBeLessThanOrEqual(180);
  });
});

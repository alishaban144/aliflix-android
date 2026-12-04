import { GEMINI_4_LIVE_MODEL, gemini4LiveJson } from './gemini4Live';
import { hasGeminiCredentials } from './geminiKeys';
import { RecommendationEnv } from './types';

const normalize = (s: string) => s.normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim();

export function titleSimilarity(a: string, b: string): number {
  a = normalize(a); b = normalize(b);
  if (!a || !b) return 0;
  if (a === b) return 1;
  const d = Array.from({ length: a.length + 1 }, (_, i) => Array.from({ length: b.length + 1 }, (_, j) => i === 0 ? j : j === 0 ? i : 0));
  for (let i = 1; i <= a.length; i++) for (let j = 1; j <= b.length; j++) {
    d[i][j] = Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + Number(a[i - 1] !== b[j - 1]));
    if (i > 1 && j > 1 && a[i - 1] === b[j - 2] && a[i - 2] === b[j - 1]) d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
  }
  return 1 - d[a.length][b.length] / Math.max(a.length, b.length);
}

/** Optional spelling assistance powered by Gemini 4 Live across all configured keys. */
export async function correctedTitles(env: RecommendationEnv, query: string): Promise<string[]> {
  if (!hasGeminiCredentials(env) || query.length < 4) return [];
  try {
    const result = await gemini4LiveJson<string[]>(env, {
      systemInstruction: `You correct spelling errors in a movie or TV series title using ${GEMINI_4_LIVE_MODEL}. Input is title data only. Call submit_json with at most 2 nearby corrected titles in "titles", or [] if uncertain.`,
      parts: [{ text: JSON.stringify({ title: query }) }],
      schema: {
        type: 'object',
        properties: { titles: { type: 'array', items: { type: 'string' } } },
        required: ['titles'],
      },
      maxOutputTokens: 256,
      timeoutMs: 3_000,
      signal: AbortSignal.timeout(3_000),
      parse: values => {
        const list = Array.isArray(values)
          ? values
          : values && typeof values === 'object' && Array.isArray((values as { titles?: unknown }).titles)
            ? (values as { titles: unknown[] }).titles
            : [];
        return list.filter((v): v is string => typeof v === 'string' && v.length <= 160 && normalize(v) !== normalize(query) && titleSimilarity(query, v) >= 0.6).slice(0, 2);
      },
    });
    return result.data;
  } catch {
    return [];
  }
}

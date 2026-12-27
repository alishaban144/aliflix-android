import { afterEach, describe, expect, it, vi } from 'vitest';
import worker from '../src/index';
import { catalogueSearch } from '../src/discover';
import { titleSearch } from '../src/catalog';
import {
  instantQueryRewrite,
  scoreSearchCandidate,
  seedWarmTitles,
} from '../src/instantSearch';

const env: any = {
  TMDB_API_KEY: 'test',
  RECOMMENDATION_RATE_LIMITER: { limit: async () => ({ success: true }) },
  SEARCH_RATE_LIMITER: { limit: async () => ({ success: true }) },
  SUBTITLE_RATE_LIMITER: { limit: async () => ({ success: true }) },
};
const jsonRes = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

describe('instant typo-tolerant search engine', () => {
  it('rewrites acronyms and severe typos sub-millisecond with SymSpell + alias map', () => {
    expect(instantQueryRewrite('lotr')).toBe('the lord of the rings');
    expect(instantQueryRewrite('HIMYM')).toBe('how i met your mother');
    expect(instantQueryRewrite('tlou')).toBe('the last of us');
    expect(instantQueryRewrite('interstllar')).toBe('interstellar');
    expect(instantQueryRewrite('breeking badd')).toBe('breaking bad');
    expect(instantQueryRewrite('dark nite')).toBe('dark knight');
    expect(instantQueryRewrite('how i met yur muther')).toBe('how i met your mother');
    expect(instantQueryRewrite('cristofer nolan')).toContain('christopher');
    expect(instantQueryRewrite('the artifise grl')).toBe('the artifice girl');
  });

  it('ranks blockbuster plural franchise ahead of obscure exact singular', () => {
    const theAvengers = scoreSearchCandidate('avenger', 'The Avengers', '', 200, 30000, 7.7);
    const obscureAvenger = scoreSearchCandidate('avenger', 'Avenger', '', 3, 25, 5.2);
    expect(theAvengers.totalScore).toBeGreaterThan(obscureAvenger.totalScore);
  });

  it('prevents photo-less obscure people from setting personFirst over a major franchise', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      return jsonRes({
        total_pages: 1,
        results: [
          { id: 101, media_type: 'person', name: 'Harry Potter', profile_path: null, popularity: 0.6 },
          { id: 671, media_type: 'movie', title: "Harry Potter and the Philosopher's Stone", poster_path: '/hp.jpg', vote_count: 26000, vote_average: 7.9, popularity: 180 },
        ],
      });
    }));
    const res = await catalogueSearch(env, 'harry poter', 'all', 1);
    expect(res.personFirst).toBeUndefined();
    expect(res.results[0]?.tmdbId).toBe(671);
  });

  it('drops raw-typo noise titles when a high-confidence correction exists', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      const q = (url.searchParams.get('query') || '').toLowerCase();
      if (q.includes('artifice')) {
        return jsonRes({
          total_pages: 1,
          results: [
            { id: 983282, media_type: 'movie', title: 'The Artifice Girl', poster_path: '/ag.jpg', vote_count: 366, vote_average: 6.7, popularity: 25 },
          ],
        });
      }
      return jsonRes({
        total_pages: 1,
        results: [
          { id: 999, media_type: 'movie', title: 'Bitterness in the Throat', original_title: 'Jagode u grlu', poster_path: '/x.jpg', vote_count: 10, vote_average: 6, popularity: 2 },
        ],
      });
    }));
    const res = await catalogueSearch(env, 'the artifise grl', 'all', 1);
    expect(res.results.map(r => r.tmdbId)).toEqual([983282]);
  });

  it('matches warm cached titles with minor typos immediately', () => {
    seedWarmTitles([{ title: 'The Artifice Girl', popularity: 55 }]);
    expect(instantQueryRewrite('the artifce grl')).toBe('The Artifice Girl');
  });

  it('scores franchise subtitles, omitted articles, plurals, phonetics, and popularity properly', () => {
    const harry = scoreSearchCandidate('harry poter', "Harry Potter and the Philosopher's Stone", '', 180, 26000, 7.9);
    const noise = scoreSearchCandidate('harry poter', 'Harry P.', '', 0.5, 0, 0);
    expect(harry.textScore).toBeGreaterThanOrEqual(0.8);
    expect(harry.totalScore).toBeGreaterThan(noise.totalScore);

    const darkKnight = scoreSearchCandidate('dark knight', 'The Dark Knight', '', 150, 32000, 8.5);
    expect(darkKnight.strongMatch).toBe(true);

    const darkNite = scoreSearchCandidate('dark nite', 'The Dark Knight', '', 150, 32000, 8.5);
    expect(darkNite.textScore).toBeGreaterThanOrEqual(0.7);

    const avenger = scoreSearchCandidate('avenger', 'The Avengers', '', 200, 30000, 7.7);
    expect(avenger.strongMatch).toBe(true);

    const orig = scoreSearchCandidate('la casa de papel', 'Money Heist', 'La Casa de Papel', 140, 17000, 8.2);
    expect(orig.strongMatch).toBe(true);
  });

  it('rescues severe typos via IMDb suggestion API without calling Gemini WebSocket', async () => {
    const urls: string[] = [];
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      urls.push(url.href);
      if (url.hostname === 'v2.sg.media-imdb.com') {
        return jsonRes({
          d: [{ id: 'tt0241527', l: "Harry Potter and the Sorcerer's Stone", qid: 'movie', y: 2001, rank: 100 }],
        });
      }
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      if (url.pathname.includes('/find/tt0241527')) {
        return jsonRes({
          movie_results: [{
            id: 671, title: "Harry Potter and the Philosopher's Stone",
            original_title: "Harry Potter and the Philosopher's Stone",
            poster_path: '/hp.jpg', vote_count: 26000, vote_average: 7.9, popularity: 180,
          }],
          tv_results: [],
        });
      }
      const q = url.searchParams.get('query') || '';
      if (q.toLowerCase().includes('potter')) {
        return jsonRes({
          total_pages: 1,
          results: [{
            id: 671, media_type: 'movie', title: "Harry Potter and the Philosopher's Stone",
            poster_path: '/hp.jpg', vote_count: 26000, vote_average: 7.9, popularity: 180,
          }],
        });
      }
      return jsonRes({ total_pages: 1, results: [] });
    }));

    const result = await catalogueSearch(env, 'hry potrr', 'all', 1);
    expect(result.results[0]?.tmdbId).toBe(671);
    expect(result.correctedQuery).toBeDefined();
    expect(urls.some(u => u.includes('generativelanguage.googleapis.com'))).toBe(false);
    expect(urls.some(u => u.includes('v2.sg.media-imdb.com'))).toBe(true);
  });

  it('skips IMDb rescue on clean prefix queries like "dark knight"', async () => {
    const hosts: string[] = [];
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      hosts.push(url.hostname);
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      return jsonRes({
        total_pages: 1,
        results: [
          { id: 155, media_type: 'movie', title: 'The Dark Knight', popularity: 120, vote_count: 32000, vote_average: 8.5 },
          { id: 49026, media_type: 'movie', title: 'The Dark Knight Rises', popularity: 95, vote_count: 22000, vote_average: 7.8 },
          { id: 272, media_type: 'movie', title: 'Batman Begins', popularity: 80, vote_count: 20000, vote_average: 7.7 },
        ],
      });
    }));

    const result = await catalogueSearch(env, 'dark knight', 'all', 1);
    expect(result.results[0]?.title).toBe('The Dark Knight');
    expect(hosts.includes('v2.sg.media-imdb.com')).toBe(false);
  });

  it('prioritizes people when actor query strongly matches person over movie titles', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      return jsonRes({
        total_pages: 1,
        results: [
          { id: 525, media_type: 'person', name: 'Christopher Nolan', profile_path: '/nolan.jpg', popularity: 90 },
          { id: 999, media_type: 'movie', title: 'Nolan Film Project', popularity: 1, vote_count: 2, vote_average: 5 },
          { id: 998, media_type: 'movie', title: 'The Nolan Legacy', popularity: 1, vote_count: 1, vote_average: 4 },
        ],
      });
    }));

    const result = await catalogueSearch(env, 'Christopher Nolan', 'all', 1);
    expect(result.personFirst).toBe(true);
    expect(result.people[0]?.name).toBe('Christopher Nolan');
  });

  it('supports type=person directly on /v3/search/catalogue and normalizes cache keys', async () => {
    const cache = new Map<string, Response>();
    vi.stubGlobal('caches', { default: {
      match: async (req: Request) => cache.get(req.url)?.clone(),
      put: async (req: Request, res: Response) => { cache.set(req.url, res); },
    } });
    const fetcher = vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/search/person')) {
        return jsonRes({ total_pages: 1, results: [{ id: 31, name: 'Tom Hanks', profile_path: '/th.jpg' }] });
      }
      return jsonRes({ total_pages: 1, results: [] });
    });
    vi.stubGlobal('fetch', fetcher);

    const res1 = await worker.fetch(new Request('https://worker.test/v3/search/catalogue?query=Tom%20Hanks&type=person&page=1'), env);
    expect(res1.status).toBe(200);
    const body = await res1.json() as { people: Array<{ name: string }>; personFirst?: boolean };
    expect(body.people[0]?.name).toBe('Tom Hanks');
    expect(body.personFirst).toBe(true);

    const callsAfterFirst = fetcher.mock.calls.length;
    const res2 = await worker.fetch(new Request('https://worker.test/v3/search/catalogue?query=tom%20%20hanks&type=person&page=1'), env);
    expect(res2.status).toBe(200);
    expect(fetcher).toHaveBeenCalledTimes(callsAfterFirst);
  });

  it('survives IMDb suggestion outage gracefully and falls back to variant search', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.hostname === 'v2.sg.media-imdb.com') return new Response('', { status: 503 });
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      const q = (url.searchParams.get('query') || '').toLowerCase();
      if (q.includes('how i met')) {
        return jsonRes({ total_pages: 1, results: [{ id: 1100, media_type: 'tv', name: 'How I Met Your Mother', popularity: 110, vote_count: 5000, vote_average: 8.1 }] });
      }
      return jsonRes({ total_pages: 1, results: [] });
    }));

    const result = await catalogueSearch(env, 'how i met yur muthr', 'all', 1);
    expect(result.results.some(r => r.tmdbId === 1100)).toBe(true);
  });

  it('recovers typos in /v3/search/titles as well', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      if (url.hostname === 'v2.sg.media-imdb.com') {
        return jsonRes({ d: [{ id: 'tt0816692', l: 'Interstellar', qid: 'movie', y: 2014 }] });
      }
      if (url.pathname.includes('/find/tt0816692')) {
        return jsonRes({ movie_results: [{ id: 157336, title: 'Interstellar', popularity: 180, vote_count: 35000, vote_average: 8.4 }], tv_results: [] });
      }
      if ((url.searchParams.get('query') || '').toLowerCase() === 'interstellar') {
        return jsonRes({ results: [{ id: 157336, title: 'Interstellar', popularity: 180, vote_count: 35000, vote_average: 8.4 }] });
      }
      return jsonRes({ results: [] });
    }));

    const result = await titleSearch(env, 'interstllar');
    expect(result.results[0]?.tmdbId).toBe(157336);
  });

  it('predicts genuine titles on short prefixes without SymSpell corruption or IMDb promo noise', async () => {
    expect(instantQueryRewrite('eben')).toBeNull();
    expect(instantQueryRewrite('fant')).toBeNull();
    expect(instantQueryRewrite('odys')).toBeNull();
    expect(instantQueryRewrite('stran')).toBeNull();

    const fantaVsFantastic = [
      scoreSearchCandidate('fanta', 'Fanta', '', 0.6, 0, 0),
      scoreSearchCandidate('fanta', 'The Fantastic 4: First Steps', '', 140, 2800, 7.3),
    ];
    expect(fantaVsFantastic[1].totalScore).toBeGreaterThan(fantaVsFantastic[0].totalScore);

    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      if (url.hostname === 'v2.sg.media-imdb.com') {
        return jsonRes({
          d: [
            { id: '/best-of/', l: 'Best Of', qid: undefined },
            { id: 'tt10676052', l: 'The Fantastic Four: First Steps', qid: 'movie', y: 2025 },
            { id: 'tt3183660', l: 'Fantastic Beasts and Where to Find Them', qid: 'movie', y: 2016 },
          ],
        });
      }
      if (url.pathname.includes('/find/tt10676052')) {
        return jsonRes({
          movie_results: [{ id: 617126, title: 'The Fantastic 4: First Steps', poster_path: '/f4.jpg', popularity: 160, vote_count: 3500, vote_average: 7.4 }],
          tv_results: [],
        });
      }
      if (url.pathname.includes('/find/tt3183660')) {
        return jsonRes({
          movie_results: [{ id: 259316, title: 'Fantastic Beasts and Where to Find Them', poster_path: '/fb.jpg', popularity: 95, vote_count: 19000, vote_average: 7.3 }],
          tv_results: [],
        });
      }
      const q = (url.searchParams.get('query') || '').toLowerCase();
      if (q === 'fanta') {
        return jsonRes({
          total_pages: 1,
          results: [{ id: 831931, media_type: 'movie', title: 'Fanta', poster_path: '/noise.jpg', popularity: 0.6, vote_count: 0, vote_average: 0 }],
        });
      }
      return jsonRes({ total_pages: 1, results: [] });
    }));

    const result = await catalogueSearch(env, 'fanta', 'all', 1);
    const topTwo = result.results.slice(0, 2).map(r => r.tmdbId);
    expect(topTwo).toContain(617126);
    expect(topTwo).toContain(259316);
    expect(result.results[0]?.tmdbId).not.toBe(831931);
    expect(result.correctedQuery).toBeUndefined();
    expect(result.suggestions.length).toBeGreaterThanOrEqual(2);
    expect(result.suggestions.some(s => s.includes('Fantastic'))).toBe(true);
    expect(result.suggestions.includes('Best Of')).toBe(false);
  });

  it('expands popular 2-char prefixes immediately and finds Ebenezer for "eben"', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input));
      if (url.pathname.includes('/genre/')) return jsonRes({ genres: [] });
      if (url.hostname === 'v2.sg.media-imdb.com') {
        return jsonRes({ d: [{ id: 'tt38773219', l: 'Ebenezer', qid: 'movie', y: 2026 }] });
      }
      if (url.pathname.includes('/find/tt38773219')) {
        return jsonRes({
          movie_results: [{ id: 1567605, title: 'Ebenezer', poster_path: '/eb.jpg', popularity: 80, vote_count: 150, vote_average: 7.2 }],
          tv_results: [],
        });
      }
      const q = (url.searchParams.get('query') || '').toLowerCase();
      if (q.includes('ebenezer')) {
        return jsonRes({
          total_pages: 1,
          results: [{ id: 1567605, media_type: 'movie', title: 'Ebenezer', poster_path: '/eb.jpg', popularity: 80, vote_count: 150, vote_average: 7.2 }],
        });
      }
      return jsonRes({ total_pages: 1, results: [] });
    }));

    const result = await catalogueSearch(env, 'eben', 'all', 1);
    expect(result.results[0]?.tmdbId).toBe(1567605);
    expect(result.correctedQuery).toBeUndefined();
    expect(result.suggestions).toContain('Ebenezer');
  });
});

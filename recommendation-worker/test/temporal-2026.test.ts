import { env, runInDurableObject } from 'cloudflare:test';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AskResearch } from '../src/askResearch';
import { discoveryConstraints, extractExactYearConstraint } from '../src/discoveryConstraints';
import { RecommendationFiltersSchema } from '../src/schemas';
import { TalkSession } from '../src/talk';
import {
  cachedTalkDiscovery,
  simpleTalkDiscoveryGenres,
  talkRecommendationPolicy,
  talkRecommendationQuery,
} from '../src/talkIntent';
import { duplexSystemInstruction, DuplexOfferSchema } from '../src/talkDuplex';
import { conversationLiveInstructions } from '../src/talkConversation';
import { TalkContextSchema } from '../src/talkEvidence';
import type { RecommendationEnv, RecommendationResult } from '../src/types';

afterEach(() => vi.restoreAllMocks());

describe('2026 temporal grounding and exact-year discovery', () => {
  const now = new Date('2026-12-23T19:00:00Z');

  it('extracts exact single years for this year, last year, from 2026, and 2026 movies', () => {
    expect(extractExactYearConstraint('movies from this year', 2026)).toBe(2026);
    expect(extractExactYearConstraint('show me movies from 2026', 2026)).toBe(2026);
    expect(extractExactYearConstraint('display again movies from 2026', 2026)).toBe(2026);
    expect(extractExactYearConstraint('2026 horror movies', 2026)).toBe(2026);
    expect(extractExactYearConstraint('movies released in 2026', 2026)).toBe(2026);
    expect(extractExactYearConstraint('movies from last year', 2026)).toBe(2025);
    expect(extractExactYearConstraint('Only films from 2020 onward', 2026)).toBeUndefined();
    expect(extractExactYearConstraint('like Blade Runner 2049, less bleak', 2026)).toBeUndefined();
    expect(extractExactYearConstraint('2019-2024', 2026)).toBeUndefined();
  });

  it('enforces exact year bounds in talkRecommendationPolicy and discoveryConstraints', () => {
    const thisYear = talkRecommendationPolicy('movies from this year', now);
    expect(thisYear.filters).toEqual({ minimumYear: 2026, maximumYear: 2026 });
    expect(thisYear.query).toContain('2026');

    const explicit2026 = talkRecommendationPolicy('display again movies from 2026', now);
    expect(explicit2026.filters).toEqual({ minimumYear: 2026, maximumYear: 2026 });

    const lastYear = talkRecommendationPolicy('movies from last year', now);
    expect(lastYear.filters).toEqual({ minimumYear: 2025, maximumYear: 2025 });

    expect(discoveryConstraints(RecommendationFiltersSchema.parse({}), 'movies from this year', 2026)).toMatchObject({
      minimumYear: 2026,
      maximumYear: 2026,
    });
    expect(discoveryConstraints(RecommendationFiltersSchema.parse({}), 'display again movies from 2026', 2026)).toMatchObject({
      minimumYear: 2026,
      maximumYear: 2026,
    });
    expect(discoveryConstraints(RecommendationFiltersSchema.parse({}), 'Only films from 2020 onward', 2026)).toMatchObject({
      minimumYear: 2020,
    });
    expect(discoveryConstraints(RecommendationFiltersSchema.parse({}), 'Only films from 2020 onward', 2026).maximumYear).toBeUndefined();
  });

  it('routes pure year and year+genre queries to direct TMDB catalogue discovery', () => {
    expect(simpleTalkDiscoveryGenres('movies from this year', now)).toEqual([]);
    expect(simpleTalkDiscoveryGenres('movies from 2026', now)).toEqual([]);
    expect(simpleTalkDiscoveryGenres('display again movies from 2026', now)).toEqual([]);
    expect(simpleTalkDiscoveryGenres('2026 horror movies', now)).toEqual(['Horror']);
  });

  it('replaces stale prior year constraints when user asks for an explicit year', () => {
    expect(talkRecommendationQuery('display again movies from 2026', '2026 movies', 'movies from 2023', now)).toBe('display again movies from 2026');
    expect(talkRecommendationQuery('movies from this year', 'recent movies', 'classic sci-fi from 1999', now)).toBe('movies from this year');
  });

  it('prevents cachedTalkDiscovery from returning 2023/2024 or unreleased titles for this year', () => {
    const pick = (id: number, date: string): RecommendationResult => ({
      tmdbId: id,
      mediaType: 'movie',
      title: `Film ${id}`,
      releaseDate: date,
      genres: ['Drama'],
      originCountries: ['US'],
      finalScore: 80,
      matchLevel: 'Strong',
      matchReasons: [],
      retrievalSources: ['https://example.org/r'],
    });
    const collection = {
      publishedAt: now.getTime() - 60_000,
      results: [
        pick(1, '2023-05-01'),
        pick(2, '2024-08-01'),
        pick(3, '2026-03-01'),
        pick(4, '2026-12-30'), // unreleased relative to Dec 23
      ],
    };
    // Only 1 valid released 2026 title exists (< 3), so cache refuses to serve sparse stale data.
    expect(cachedTalkDiscovery('movies from this year', collection, 'movie', new Set(), [], now, 5)).toEqual([]);
    const rich = {
      ...collection,
      results: [...collection.results, pick(5, '2026-06-01'), pick(6, '2026-09-01')],
    };
    expect(cachedTalkDiscovery('movies from this year', rich, 'movie', new Set(), [], now, 5).map(v => v.tmdbId)).toEqual([6, 5, 3]);
  });

  it('instructs Duplex and Live to enforce currentYear and never substitute 2023/2024', () => {
    const offer = DuplexOfferSchema.parse({
      offer: 'v=0\r\n' + 'a'.repeat(80),
      userSnapshot: { clientDate: '2026-12-23' },
    });
    const duplexPrompt = duplexSystemInstruction(offer);
    expect(duplexPrompt).toContain('current year: 2026');
    expect(duplexPrompt).toContain('google_search');
    expect(duplexPrompt).toContain('NEVER substitute older 2023 or 2024 titles');

    const liveCtx = TalkContextSchema.parse({ companionVersion: 24, clientDate: '2026-12-23' });
    const livePrompt = conversationLiveInstructions(liveCtx);
    expect(livePrompt).toContain('movies released in 2026');
    expect(livePrompt).toContain('NEVER substitute older 2023/2024 titles');
  });

  it('streams ONLY released 2026 movies with TMDB ratings through TalkSession.researchStream and ignores stale exclusions on display-again', async () => {
    const discoverUrls: string[] = [];
    const seenPayloads: Array<{ filters?: { minimumYear?: number; maximumYear?: number; excludedTitles?: string[] }; query?: string }> = [];
    const tmdbMovies = [
      { id: 1170608, title: 'Dune: Part Three', release_date: '2026-12-16', vote_average: 7.5, vote_count: 1400, poster_path: '/dune3.jpg', genre_ids: [878], original_language: 'en', origin_country: ['US'], overview: 'Arrakis epilogue.' },
      { id: 687163, title: 'Project Hail Mary', release_date: '2026-03-20', vote_average: 8.6, vote_count: 3200, poster_path: '/phm.jpg', genre_ids: [878], original_language: 'en', origin_country: ['US'], overview: 'Solo astronaut mission.' },
      { id: 791523, title: 'Wildwood', release_date: '2026-10-23', vote_average: 8.3, vote_count: 600, poster_path: '/wild.jpg', genre_ids: [16], original_language: 'en', origin_country: ['US'], overview: 'Stop-motion fantasy.' },
      { id: 693134, title: 'Dune: Part Two', release_date: '2024-02-27', vote_average: 8.2, vote_count: 6500, poster_path: '/dune2.jpg', genre_ids: [878], original_language: 'en', origin_country: ['US'], overview: 'Old 2024 hit.' },
      { id: 999999, title: 'Future 2027 Film', release_date: '2027-01-15', vote_average: 9.0, vote_count: 900, poster_path: '/f.jpg', genre_ids: [18], original_language: 'en', origin_country: ['US'], overview: 'Unreleased.' },
    ];
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input);
      if (url.includes('/genre/movie/list')) {
        return Response.json({ genres: [{ id: 878, name: 'Science Fiction' }, { id: 16, name: 'Animation' }, { id: 18, name: 'Drama' }] });
      }
      if (url.includes('/discover/movie')) {
        discoverUrls.push(url);
        const parsed = new URL(url);
        const gte = parsed.searchParams.get('primary_release_date.gte') || '0000-01-01';
        const lte = parsed.searchParams.get('primary_release_date.lte') || '9999-12-31';
        return Response.json({
          results: tmdbMovies.filter(m => m.release_date >= gte && m.release_date <= lte),
        });
      }
      return new Response(null, { status: 404 });
    });

    const readNdjson = async (stream: ReadableStream<Uint8Array>) => {
      const text = await new Response(stream).text();
      return text.trim().split('\n').filter(Boolean).map(line => JSON.parse(line));
    };

    const doStub = env.TALK_SESSIONS.getByName('temporal-2026-e2e-' + crypto.randomUUID());
    await runInDurableObject(doStub, async (_, state) => {
      const sessionId = crypto.randomUUID();
      state.storage.sql.exec('CREATE TABLE IF NOT EXISTS memory (key TEXT PRIMARY KEY,value TEXT NOT NULL,expires INTEGER NOT NULL)');
      state.storage.sql.exec(
        'INSERT OR REPLACE INTO memory VALUES (?,?,?)',
        'live:' + sessionId,
        JSON.stringify({
          context: TalkContextSchema.parse({ companionVersion: 24, textMode: true, clientDate: '2026-12-23' }),
          expires: Date.now() + 600_000,
          calls: 0,
          searches: 0,
          grants: [],
          selection: [{ tmdbId: 693134, mediaType: 'movie', title: 'Dune: Part Two', year: '2024' }],
          recommendationQuery: 'movies from 2024',
        }),
        Date.now() + 600_000,
      );

      let askInstance: AskResearch;
      const testEnv = {
        ...env,
        TMDB_API_KEY: 'test-tmdb-key',
        ASK_RESEARCH: {
          getByName: () => ({
            daily: async () => ({ publishedAt: Date.now(), results: [] }),
            catalogueDaily: async () => [undefined, undefined],
            cancel: async () => undefined,
            tmdbFallback: (...args: Parameters<AskResearch['tmdbFallback']>) => askInstance.tmdbFallback(...args),
            recommendStream: async (_sid: string, payload: { filters?: { minimumYear?: number; maximumYear?: number; excludedTitles?: string[] }; query?: string }) => {
              seenPayloads.push(payload);
              const results = await askInstance.tmdbFallback('movie', payload.query || '', payload.filters || {}, [], payload.filters?.excludedTitles || [], 6);
              return new ReadableStream({
                start(c) {
                  c.enqueue(new TextEncoder().encode(JSON.stringify({ type: 'results', inProgress: false, cached: false, results }) + '\n'));
                  c.close();
                },
              });
            },
          }),
        },
      } as unknown as RecommendationEnv;
      askInstance = new AskResearch(state, testEnv);

      const service = new TalkSession(state, testEnv);
      const turn1Packets = await readNdjson(await service.researchStream(
        sessionId,
        crypto.randomUUID(),
        { query: 'movies from this year', mediaType: 'movie' },
        'movies from this year',
      ));
      const turn1Final = turn1Packets.find(p => p.type === 'final')?.payload;
      expect(turn1Final?.results?.length).toBeGreaterThanOrEqual(3);
      for (const item of turn1Final.results) {
        expect(item.year).toBe('2026');
        expect(item.tmdbRating).toBeGreaterThan(0);
      }

      const firstTitles = turn1Final.results.map((r: { title: string }) => r.title);
      const turn2Packets = await readNdjson(await service.researchStream(
        sessionId,
        crypto.randomUUID(),
        { query: 'display again movies from 2026', mediaType: 'movie', excludeTitles: firstTitles },
        'display again movies from 2026',
      ));
      const turn2Final = turn2Packets.find(p => p.type === 'final')?.payload;
      expect(turn2Final?.results?.length).toBe(turn1Final.results.length);
      expect(seenPayloads[0]?.filters?.minimumYear).toBe(2026);
      expect(seenPayloads[0]?.filters?.maximumYear).toBe(2026);
      expect(seenPayloads[1]?.filters?.minimumYear).toBe(2026);
      expect(seenPayloads[1]?.filters?.maximumYear).toBe(2026);
      expect(seenPayloads[1]?.filters?.excludedTitles).toEqual([]);
      expect(discoverUrls.length).toBeGreaterThanOrEqual(2);
      for (const url of discoverUrls) {
        const parsed = new URL(url);
        expect(parsed.searchParams.get('primary_release_date.gte')).toBe('2026-01-01');
        expect(parsed.searchParams.get('primary_release_date.lte')?.startsWith('2026-')).toBe(true);
      }
    });
  });
});

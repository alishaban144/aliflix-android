import {
  buildPredictiveSuggestions,
  fallbackVariants,
  fetchImdbSuggestions,
  instantQueryRewrite,
  lastTokenMatchesFullWord,
  normalizeSearch,
  pickCorrectedQuery,
  scoreSearchCandidate,
  seedWarmTitles,
  type ImdbSuggestion,
} from './instantSearch';
import { predictPrefixMatches } from './popularCatalogIndex';
import { summary } from './catalog';
import { TmdbClient, TmdbPage } from './tmdb';
import { MediaType, RecommendationEnv, ServiceError, TmdbListItem } from './types';

// Verified against TMDB keyword pages, 2026-09-13. Keep canonical IDs here,
// never infer them from a model. Sources: https://www.themoviedb.org/keyword/{id}-{slug}/movie
export const KEYWORDS = {
  psychologicalThriller: 12565, timeTravel: 4379, quantumMechanics: 8056,
  comingOfAge: 10683, unlikelyFriendship: 167982, maleFriendship: 3230,
  murder: 9826, gore: 10292, serialKiller: 10714, zombie: 12377, darkComedy: 10123, suicide: 236, tragedy: 10614,
  dystopia: 4565, revenge: 9748, heist: 10051, survival: 10349, martialArts: 779,
} as const;
export const DISCOVER_CATEGORIES = ['trending', 'new', 'top-rated', 'mind-bending', 'feel-good', 'dark', 'fast-paced'] as const;
export type DiscoverCategory = typeof DISCOVER_CATEGORIES[number];
type Recipe = { movie: number[]; tv: number[]; exclude: number[]; keywords: number[]; withoutKeywords?: number[] };
export const MOODS: Record<string, Recipe> = {
  'mind-bending': { movie: [878, 9648, 53], tv: [10765, 9648], exclude: [99, 10764, 10767, 10763],
    keywords: [KEYWORDS.psychologicalThriller, KEYWORDS.timeTravel, KEYWORDS.quantumMechanics] },
  'feel-good': { movie: [35, 10751, 10749, 12, 10402], tv: [35, 10751], exclude: [27, 53, 10752, 10768, 80, 99, 10764],
    keywords: [KEYWORDS.comingOfAge, KEYWORDS.unlikelyFriendship, KEYWORDS.maleFriendship],
    withoutKeywords: [KEYWORDS.psychologicalThriller, KEYWORDS.dystopia, KEYWORDS.revenge, KEYWORDS.murder, KEYWORDS.gore, KEYWORDS.serialKiller, KEYWORDS.zombie, KEYWORDS.darkComedy, KEYWORDS.suicide, KEYWORDS.tragedy] },
  dark: { movie: [53, 80, 9648, 27, 18], tv: [80, 9648, 18, 10765], exclude: [10751, 10762, 99, 10764],
    keywords: [KEYWORDS.psychologicalThriller, KEYWORDS.dystopia, KEYWORDS.revenge] },
  'fast-paced': { movie: [28, 12, 53, 80], tv: [10759, 80], exclude: [99, 10764, 10767],
    keywords: [KEYWORDS.heist, KEYWORDS.survival, KEYWORDS.martialArts] },
};

export function discoveryParams(category: DiscoverCategory, type: MediaType, page: number, today: string, relaxed = false) {
  const recipe = MOODS[category];
  const params: Record<string, string | number | boolean | undefined> = {
    page, language: 'en-US', include_adult: false, include_video: false,
    sort_by: category === 'top-rated' ? 'vote_average.desc' : 'popularity.desc',
    'vote_count.gte': category === 'top-rated' ? (type === 'movie' ? 500 : 200) : (relaxed ? 30 : 80),
    'vote_average.gte': category === 'top-rated' ? 7 : (relaxed ? 6 : 6.5),
    [type === 'movie' ? 'primary_release_date.lte' : 'first_air_date.lte']: today,
    ...(type === 'tv' ? { with_status: '0|3|4', without_genres: '99,10764,10767,10763' } : {}),
  };
  if (category === 'new') {
    const since = new Date(today); since.setUTCDate(since.getUTCDate() - 120);
    params['primary_release_date.gte'] = since.toISOString().slice(0, 10);
    params['vote_count.gte'] = 20;
    params['vote_average.gte'] = 5.5;
    params.sort_by = 'primary_release_date.desc';
  }
  if (recipe) {
    // OR within the allowed genre/concept sets; AND between filters. Relax only
    // confidence thresholds, never remove the mood's concepts or exclusions.
    params.with_genres = recipe[type].join('|');
    params.with_keywords = recipe.keywords.join('|');
    params.without_genres = recipe.exclude.join(',');
    params.without_keywords = recipe.withoutKeywords?.join(',');
  }
  return params;
}

export function validDiscoveryItem(item: TmdbListItem & { adult?: boolean }, type: MediaType, category: DiscoverCategory, today: string): boolean {
  const date = type === 'movie' ? item.release_date : item.first_air_date;
  const votes = item.vote_count || 0;
  const minVotes = category === 'top-rated' ? (type === 'movie' ? 500 : 200) : category === 'new' || category === 'trending' ? 20 : 30;
  const recipe = MOODS[category];
  return !item.adult && item.id > 0 && Boolean((item.title || item.name)?.trim()) && Boolean(item.poster_path && item.backdrop_path)
    && Boolean(date && /^\d{4}-\d{2}-\d{2}$/.test(date) && Number.isFinite(Date.parse(date)) && date <= today)
    && votes >= minVotes && (item.vote_average || 0) >= (category === 'new' || category === 'trending' ? 5.5 : 6)
    && (category !== 'feel-good' || !/\b(suicide|suicidal|serial killer|sadistic|torture|tortured|trafficking|zombies?|bloodthirsty|sexual assault|brutal murder|massacre)\b/i.test(item.overview || ''))
    && (!recipe || (item.genre_ids || []).some(id => recipe[type].includes(id)))
    && (!recipe || !(item.genre_ids || []).some(id => recipe.exclude.includes(id)));
}

export function confidenceScore(item: TmdbListItem, category: DiscoverCategory): number {
  const votes = item.vote_count || 0;
  const weighted = ((item.vote_average || 0) * votes + 6.5 * 250) / (votes + 250);
  return weighted + (category === 'top-rated' ? 0 : Math.log1p(item.popularity || 0) * 0.22);
}

export async function discoverCategory(env: RecommendationEnv, category: DiscoverCategory, filter: 'all' | MediaType, page: number, today = new Date().toISOString().slice(0, 10)) {
  const tmdb = new TmdbClient(env, 24);
  const types: MediaType[] = filter === 'all' ? ['movie', 'tv'] : [filter];
  const batches = await Promise.allSettled(types.map(async type => {
    const fetchPage = (): Promise<TmdbPage> => category === 'trending' ? tmdb.trending(type, page)
      : category === 'new' && type === 'tv' ? tmdb.onTheAirTv(page)
      : tmdb.discover(type, discoveryParams(category, type, page, today));
    const genreRequest = tmdb.genres(type).catch(() => ({ genres: [] }));
    const first = await fetchPage();
    let rows = first.results.filter(item => validDiscoveryItem(item, type, category, today));
    let totalPages = first.total_pages;
    if (MOODS[category] && rows.length < 8) {
      const relaxed = await tmdb.discover(type, discoveryParams(category, type, page, today, true)).catch(() => undefined);
      if (relaxed) {
        rows = [...rows, ...relaxed.results.filter(item => validDiscoveryItem(item, type, category, today))];
        totalPages = Math.max(totalPages, relaxed.total_pages);
      }
    }
    const map = new Map((await genreRequest).genres.map(genre => [genre.id, genre.name]));
    return { rows: rows.map(item => ({ item, type, media: summary(item, type, map) })), totalPages };
  }));
  const available = batches.flatMap(batch => batch.status === 'fulfilled' ? [batch.value] : []);
  if (!available.length && batches[0]?.status === 'rejected') throw batches[0].reason;
  const seen = new Set<string>();
  const results = available.flatMap(batch => batch.rows).sort((a, b) => confidenceScore(b.item, category) - confidenceScore(a.item, category) || a.item.id - b.item.id)
    .filter(row => { const key = `${row.type}:${row.item.id}`; if (seen.has(key)) return false; seen.add(key); return true; }).map(row => row.media);
  return { category, mediaType: filter, page, hasMore: page < Math.min(500, Math.max(...available.map(b => b.totalPages))), results };
}

type SearchRow = TmdbListItem & { media_type?: MediaType | 'person'; profile_path?: string; adult?: boolean };
export type CatalogueSearchFilter = 'all' | MediaType | 'person';

// Recover from an endpoint failure only after normal credential failover. Do
// not fan out on rate limits, authentication errors or legitimate zero hits.
async function searchPage(tmdb: TmdbClient, query: string, filter: CatalogueSearchFilter, page: number) {
  try {
    if (filter === 'person') {
      const persons = await tmdb.searchPerson(query, page);
      return {
        results: persons.results.map(row => ({ ...row, media_type: 'person' }) as SearchRow),
        total_pages: persons.total_pages,
      };
    }
    return await (filter === 'all' ? tmdb.searchMulti(query, page) : tmdb.searchTitle(filter, query, page));
  } catch (error) {
    if (!(error instanceof ServiceError) || !error.retryable || error.code !== 'TMDB_UNAVAILABLE') throw error;
    if (filter === 'person') throw error;
    if (filter !== 'all') {
      const multi = await tmdb.searchMulti(query, page);
      return { ...multi, results: multi.results.filter(row => row.media_type === filter) };
    }
    const kinds = ['movie', 'tv', 'person'] as const;
    const pages = await Promise.allSettled(kinds.map(async kind => {
      const data = kind === 'person' ? await tmdb.searchPerson(query, page) : await tmdb.searchTitle(kind, query, page);
      return { total: data.total_pages, rows: data.results.map(row => ({ ...row, media_type: kind }) as SearchRow) };
    }));
    const available = pages.flatMap(batch => batch.status === 'fulfilled' ? [batch.value] : []);
    const results = available.flatMap(batch => batch.rows);
    if (!results.length && available.length < kinds.length) throw error;
    results.sort((a, b) =>
      scoreSearchCandidate(query, b.title || b.name || '', b.original_title || b.original_name || '', b.popularity, b.vote_count, b.vote_average).totalScore -
      scoreSearchCandidate(query, a.title || a.name || '', a.original_title || a.original_name || '', a.popularity, a.vote_count, a.vote_average).totalScore,
    );
    return { results, total_pages: Math.max(...available.map(batch => batch.total)) };
  }
}

export async function catalogueSearch(env: RecommendationEnv, query: string, filter: CatalogueSearchFilter, page: number) {
  query = query.trim().slice(0, 160);
  if (!query) return { results: [], people: [], suggestions: [], page, hasMore: false };
  const tmdb = new TmdbClient(env, 24);
  const types: MediaType[] = filter === 'all' ? ['movie', 'tv'] : filter === 'person' ? [] : [filter];
  const instantRewrite = page === 1 ? instantQueryRewrite(query) : null;
  const prefixHints = page === 1 ? predictPrefixMatches(query, filter, 6) : [];
  const strippedQuery = normalizeSearch(query).replace(/^(?:the|an|a)\s+/, '');
  const topPrefixTerm = page === 1 && !instantRewrite && prefixHints.length > 0 &&
    normalizeSearch(prefixHints[0].searchTerm).replace(/^(?:the|an|a)\s+/, '') !== strippedQuery
    ? prefixHints[0].searchTerm
    : null;

  // Fire genres, raw search, sub-1ms SymSpell/alias rewrite, and top popular prefix expansion in parallel at t = 0 ms.
  const [genreEntries, rawOutcome, rewriteOutcome, prefixOutcome] = await Promise.all([
    Promise.all(types.map(async type => {
      const { genres } = await tmdb.genres(type).catch(() => ({ genres: [] }));
      return [type, new Map(genres.map(g => [g.id, g.name]))] as const;
    })),
    searchPage(tmdb, query, filter, page).then(value => ({ ok: true as const, value }), error => ({ ok: false as const, error })),
    instantRewrite ? searchPage(tmdb, instantRewrite, filter, 1).catch(() => null) : Promise.resolve(null),
    topPrefixTerm ? searchPage(tmdb, topPrefixTerm, filter, 1).catch(() => null) : Promise.resolve(null),
  ]);

  if (!rawOutcome.ok && !rewriteOutcome && !prefixOutcome) throw rawOutcome.error;
  const response = rawOutcome.ok ? rawOutcome.value : (rewriteOutcome ?? prefixOutcome)!;
  const rows: SearchRow[] = [];
  const seen = new Set<string>();
  const addRow = (item: SearchRow) => {
    const kind = filter === 'all' ? (item.media_type || 'movie') : filter;
    const key = `${kind}:${item.id}`;
    if (!item.id || seen.has(key)) return;
    seen.add(key);
    rows.push({ ...item, media_type: item.media_type || (filter === 'all' ? undefined : filter) });
  };
  if (rawOutcome.ok) for (const item of rawOutcome.value.results as SearchRow[]) addRow(item);
  if (rewriteOutcome) for (const item of rewriteOutcome.results as SearchRow[]) addRow(item);
  if (prefixOutcome) for (const item of prefixOutcome.results as SearchRow[]) addRow(item);

  let effectiveQuery = query;
  let correctedLabel: string | undefined;
  if (instantRewrite && rewriteOutcome && rewriteOutcome.results.length > 0) {
    effectiveQuery = instantRewrite;
    correctedLabel = pickCorrectedQuery(query, instantRewrite);
  }

  const bestScoreFor = (q: string) => rows.reduce((best, item) => {
    const s = scoreSearchCandidate(q, item.title || item.name || '', item.original_title || item.original_name || '', item.popularity, item.vote_count, item.vote_average).textScore;
    return Math.max(best, s);
  }, 0);

  let bestTextScore = Math.max(bestScoreFor(query), effectiveQuery !== query ? bestScoreFor(effectiveQuery) : 0);

  // High-authority complete-word gate: clean full queries ("dark knight", "breaking bad") skip IMDb;
  // partial prefixes ("fant", "fanta", "dun", "eben", "ody", "bre", "strang") and typos always trigger
  // IMDb predictive suggestions + direct IMDb->TMDB find resolution so genuine titles appear instantly.
  const highAuthorityFullWordHits = rawOutcome.ok
    ? (rawOutcome.value.results as SearchRow[]).filter(item => {
      if (item.adult || (filter !== 'person' && item.media_type === 'person')) return false;
      const t = item.title || item.name || '';
      const ot = item.original_title || item.original_name || '';
      const s = scoreSearchCandidate(query, t, ot, item.popularity, item.vote_count, item.vote_average).textScore;
      const highAuthority = (item.vote_count || 0) >= 500 || (item.popularity || 0) >= 35;
      return s >= 0.85 && highAuthority && lastTokenMatchesFullWord(query, t, ot);
    }).length
    : 0;

  let imdbHits: ImdbSuggestion[] = [];
  if (page === 1 && query.length >= 2 && (bestTextScore < 0.72 || rows.length < 3 || highAuthorityFullWordHits < 2)) {
    const suggestions = await fetchImdbSuggestions(query, 900);
    const matchingSuggestions = suggestions.filter(s => {
      if (filter === 'person') return s.kind === 'person';
      if (filter === 'movie') return s.kind === 'movie' || s.kind === 'other';
      if (filter === 'tv') return s.kind === 'tv' || s.kind === 'other';
      return true;
    });
    imdbHits = matchingSuggestions;
    const topLabels = [...new Set(matchingSuggestions.map(s => s.label))]
      .filter(label => normalizeSearch(label) !== normalizeSearch(query) && normalizeSearch(label) !== normalizeSearch(effectiveQuery))
      .slice(0, 2);
    const topImdbIds = matchingSuggestions
      .filter(s => s.id.startsWith('tt') && filter !== 'person')
      .map(s => s.id)
      .slice(0, 4);

    const queries = topLabels.length > 0 ? topLabels : (query.length >= 3 ? fallbackVariants(query) : []);
    const rescueTasks: Array<Promise<SearchRow[]>> = [
      ...queries.map(variant =>
        searchPage(tmdb, variant, filter, 1)
          .then(res => res.results as SearchRow[])
          .catch(() => [] as SearchRow[]),
      ),
      ...topImdbIds.map(imdbId =>
        tmdb.findByImdbId(imdbId)
          .then(found => [
            ...found.movie_results.map(m => ({ ...m, media_type: 'movie' as const })),
            ...found.tv_results.map(t => ({ ...t, media_type: 'tv' as const })),
          ] as SearchRow[])
          .catch(() => [] as SearchRow[]),
      ),
    ];

    const batches = await Promise.all(rescueTasks);
    let rescuedAny = false;
    for (const batch of batches) {
      for (const item of batch) {
        if (filter !== 'all' && filter !== 'person' && item.media_type && item.media_type !== filter) continue;
        const sizeBefore = rows.length;
        addRow(item);
        if (rows.length > sizeBefore) rescuedAny = true;
      }
    }

    if (rescuedAny && topLabels[0]) {
      const candidateScore = bestScoreFor(topLabels[0]);
      if (candidateScore >= 0.75 && bestScoreFor(query) < 0.78) {
        effectiveQuery = topLabels[0];
        correctedLabel = pickCorrectedQuery(query, topLabels[0]);
      }
    }
    bestTextScore = Math.max(bestScoreFor(query), effectiveQuery !== query ? bestScoreFor(effectiveQuery) : 0);
  }

  // Also promote top prefix match when query was a pure prefix with weak raw hits.
  const boostedQueries = [
    ...(effectiveQuery !== query ? [effectiveQuery] : []),
    ...prefixHints.slice(0, 2).map(h => h.title),
  ];

  const scoreItem = (item: SearchRow) => {
    const rawS = scoreSearchCandidate(query, item.title || item.name || '', item.original_title || item.original_name || '', item.popularity, item.vote_count, item.vote_average);
    let best = rawS;
    for (const bq of boostedQueries) {
      const corrS = scoreSearchCandidate(bq, item.title || item.name || '', item.original_title || item.original_name || '', item.popularity, item.vote_count, item.vote_average);
      // Only let prefix/correction boost items that actually relate to the raw query prefix/tokens.
      const related = rawS.textScore >= 0.45 ||
        (bq === effectiveQuery);
      if (related && corrS.totalScore > best.totalScore) best = corrS;
    }
    return best;
  };

  // Filter out pure noise when rescue variants contributed unrelated items,
  // and drop raw-typo junk when a high-confidence spelling correction exists.
  const dropTypoJunk = effectiveQuery !== query && bestScoreFor(effectiveQuery) >= 0.85;
  const rankedTitles = rows
    .filter(item => !item.adult && (filter === 'all' ? (item.media_type === 'movie' || item.media_type === 'tv') : filter !== 'person'))
    .map(item => ({
      item,
      score: scoreItem(item),
      corrScore: dropTypoJunk
        ? scoreSearchCandidate(effectiveQuery, item.title || item.name || '', item.original_title || item.original_name || '', item.popularity, item.vote_count, item.vote_average)
        : null,
    }))
    .filter(({ score, corrScore }, _idx, all) => {
      if (corrScore && corrScore.textScore < 0.40 && corrScore.totalScore < 500) return false;
      return all.length <= 20 || score.textScore >= 0.30 || score.totalScore >= 320;
    })
    .sort((a, b) => b.score.totalScore - a.score.totalScore || a.item.id - b.item.id);

  const rankedPeople = rows
    .filter(item => !item.adult && (item.media_type === 'person' || filter === 'person'))
    .map(item => ({ item, score: scoreItem(item) }))
    .sort((a, b) => {
      const aHasPhoto = a.item.profile_path ? 1 : 0;
      const bHasPhoto = b.item.profile_path ? 1 : 0;
      if (aHasPhoto !== bHasPhoto && Math.abs(b.score.textScore - a.score.textScore) < 0.12) {
        return bHasPhoto - aHasPhoto;
      }
      return b.score.totalScore - a.score.totalScore || a.item.id - b.item.id;
    });

  const topTitle = rankedTitles[0];
  const topPerson = rankedPeople[0];
  const topTitleScore = topTitle?.score.textScore ?? 0;
  const topPersonScore = topPerson?.score.textScore ?? 0;
  const topTitleVotes = topTitle?.item.vote_count ?? 0;
  const topTitlePop = topTitle?.item.popularity ?? 0;
  const topPersonPop = topPerson?.item.popularity ?? 0;
  const personFirst = rankedPeople.length > 0 && (
    filter === 'person' ||
    (topPersonScore >= 0.88 &&
      topPersonScore > topTitleScore + 0.08 &&
      Boolean(topPerson?.item.profile_path) &&
      (topTitleVotes < 200 || topPersonPop >= Math.max(8, topTitlePop * 0.5)))
  );

  // Warm isolate-level LRU with fresh popular results for instant future prefix/typo matching.
  seedWarmTitles(rankedTitles.slice(0, 12).map(({ item }) => ({
    title: item.title || item.name,
    originalTitle: item.original_title || item.original_name,
    popularity: item.popularity,
  })));

  const suggestions = page === 1
    ? buildPredictiveSuggestions(
      query,
      rankedTitles.map(({ item }) => item.title || item.name || '').filter(Boolean),
      prefixHints,
      imdbHits,
      6,
    )
    : [];

  const maps = new Map(genreEntries);
  return {
    page,
    hasMore: page < Math.min(500, response.total_pages),
    ...(correctedLabel ? { correctedQuery: correctedLabel } : {}),
    ...(personFirst ? { personFirst: true } : {}),
    suggestions,
    results: rankedTitles.map(({ item }) => {
      const type = filter === 'all' ? item.media_type as MediaType : filter as MediaType;
      return summary(item, type, maps.get(type) ?? new Map());
    }),
    people: rankedPeople.map(({ item }) => ({
      tmdbId: item.id,
      name: item.name,
      profilePath: item.profile_path,
    })),
  };
}

export function discoverArguments(url: URL, allowPerson = false) {
  const filter = url.searchParams.get('type') || 'all';
  const page = Number(url.searchParams.get('page') || '1');
  const allowed = allowPerson ? ['all', 'movie', 'tv', 'person'] : ['all', 'movie', 'tv'];
  if (!allowed.includes(filter) || !Number.isInteger(page) || page < 1 || page > 500)
    throw new ServiceError('INVALID_REQUEST', 'Invalid catalogue filter or page', 400, false);
  return { filter: filter as CatalogueSearchFilter, page };
}

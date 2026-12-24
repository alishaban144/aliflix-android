import { configuredGeminiSlots, hasGeminiCredentials } from './geminiKeys';
import { AskResearch, askRoute } from './askResearch';
import { agentRoute } from './talkAgent';
export { TalkAgent } from './talkAgent';
export { AskResearch };
import { talkRoute } from './talk';
export { TalkSession } from './talk';
import { watchPartyRoute } from './watchParty';
import { sharedSceneRoute } from './sharedScene';
export { WatchParty } from './watchParty';
import { browse, categories } from './browse';
import { catalogueSearch, discoverArguments, discoverCategory, DISCOVER_CATEGORIES, DiscoverCategory } from './discover';
import { ZodError } from 'zod';
import { processFilterDiscoveryPage, processRecommendation, supportsDirectFilterPagination } from './engine';
import { aiProviderName, selectedAiModel } from './ai';
import { ParsedRecommendationRequest, RecommendationRequestSchema } from './schemas';
import { ContinuationReservation, createCursor, parseCursor, RecommendationSession, requestFingerprint } from './session';
import { RecommendationEnv, RecommendationResponse, RecommendationResult, ServiceError } from './types';
import { companySearch, editorialPicks, personCredits, titleDetails, titleSearch, tvNetworkFeed } from './catalog';
import { cachedCatalogue, DISCOVER_CACHE, HOME_EDGE_CACHE, METADATA_CACHE, SEARCH_CACHE } from './catalogueCache';
import { lookupOmdb, omdbCacheKey, parseOmdbLookup } from './omdb';
export { CatalogueHome } from './catalogueCache';
import { downloadSubdlSubtitle } from './subdl';
import { searchMergedSubtitles } from './subtitlesMerge';
import { downloadWyzieSubtitle, isWyzieSubtitleToken } from './wyzie';
import { TmdbClient, tmdbCredentials } from './tmdb';
import { subtitleAudioTiming } from './subtitleAudio';

export { RecommendationSession };

const JSON_HEADERS = { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' };
const json = (body: unknown, status = 200): Response => new Response(JSON.stringify(body), { status, headers: JSON_HEADERS });
// A continuation normally needs one fresh engine pass. If that pass does not
// fill the requested page, one bounded retry explores the next deterministic
// TMDB lanes instead of stopping after an undersized batch. This spends no
// extra provider request when the first pass already fills the page.
const MAX_CONTINUATION_ATTEMPTS_PER_CLICK = 2;

interface ContinuationSessionApi {
  reserveContinuation(fingerprint: string): Promise<ContinuationReservation>;
  completeContinuation(
    fingerprint: string,
    pass: number,
    results: RecommendationResult[],
  ): Promise<{ added: number; count: number; exhausted: boolean }>;
  releaseContinuation(fingerprint: string, pass: number): Promise<void>;
}

function boundedExcludedTitles(
  explicitTitles: string[],
  previouslyShownTitles: string[],
  limit = 100,
): string[] {
  const explicit = [...new Set(explicitTitles)].slice(0, limit);
  const explicitSet = new Set(explicit);
  const history = [...new Set(previouslyShownTitles)].filter(title => !explicitSet.has(title));
  const remaining = limit - explicit.length;
  if (remaining <= 0 || history.length <= remaining) return [...explicit, ...history.slice(0, remaining)];
  const earlyCount = Math.ceil(remaining / 2);
  const recentCount = remaining - earlyCount;
  return [
    ...explicit,
    ...history.slice(0, earlyCount),
    ...history.slice(-recentCount),
  ];
}

function continuationRequest(
  parsed: ParsedRecommendationRequest,
  reservation: ContinuationReservation,
): ParsedRecommendationRequest {
  return {
    ...parsed,
    cursor: undefined,
    filters: {
      ...parsed.filters,
      excludedTmdbIds: [...new Set([
        ...parsed.filters.excludedTmdbIds,
        ...reservation.excludedTmdbIds,
      ])].slice(0, 1_000),
      excludedTitles: boundedExcludedTitles(
        parsed.filters.excludedTitles,
        reservation.excludedTitles,
      ),
    },
  };
}

export async function expandGeneratedContinuation(
  env: RecommendationEnv,
  parsed: ParsedRecommendationRequest,
  fingerprint: string,
  offset: number,
  stub: ContinuationSessionApi,
  runRecommendation: typeof processRecommendation = processRecommendation,
): Promise<void> {
  const target = parsed.pageSize;
  let availableAfterExpansion = 0;
  for (let attempt = 0; attempt < MAX_CONTINUATION_ATTEMPTS_PER_CLICK; attempt++) {
    const reservation = await stub.reserveContinuation(fingerprint);
    if (!reservation.canExpand || reservation.pass === null) break;
    let expanded: RecommendationResult[];
    try {
      expanded = await runRecommendation(
        env,
        continuationRequest(parsed, reservation),
        {},
        { continuationPass: reservation.pass },
      );
    } catch (error) {
      await stub.releaseContinuation(fingerprint, reservation.pass);
      if (availableAfterExpansion > 0) {
        console.warn(JSON.stringify({
          event: 'generated_continuation_retry_skipped',
          requestId: parsed.requestId,
          mode: parsed.mode,
          provider: aiProviderName(selectedAiModel(env)),
          model: selectedAiModel(env),
          pass: reservation.pass,
          available: availableAfterExpansion,
        }));
        break;
      }
      throw error;
    }
    const completed = await stub.completeContinuation(fingerprint, reservation.pass, expanded);
    availableAfterExpansion = Math.max(0, completed.count - offset);
    console.log(JSON.stringify({
      event: 'generated_continuation_completed',
      requestId: parsed.requestId,
      mode: parsed.mode,
      provider: aiProviderName(selectedAiModel(env)),
      model: selectedAiModel(env),
      pass: reservation.pass,
      added: completed.added,
      available: availableAfterExpansion,
      target,
      total: completed.count,
      exhausted: completed.exhausted,
    }));
    if (completed.exhausted || availableAfterExpansion >= Math.min(20, target)) break;
  }
}

async function enforceRateLimit(request: Request, env: RecommendationEnv, scope = 'general'): Promise<void> {
  const key = scope + ':' + (request.headers.get('cf-connecting-ip') || 'unknown');
  const limiter = scope === 'interactive-search' || scope === 'title-search'
    ? (env.SEARCH_RATE_LIMITER ?? env.RECOMMENDATION_RATE_LIMITER)
    : scope === 'subtitles'
      ? (env.SUBTITLE_RATE_LIMITER ?? env.RECOMMENDATION_RATE_LIMITER)
      : env.RECOMMENDATION_RATE_LIMITER;
  const limit = await limiter.limit({ key });
  if (!limit.success) throw new ServiceError('RATE_LIMITED', 'Too many requests', 429, true);
}

function errorResponse(error: unknown): Response {
  if (error instanceof ServiceError) {
    // Log only sanitized error codes; never bodies, cursors, or secrets.
    console.warn(JSON.stringify({
      event: 'recommendation_request_failed',
      code: error.code,
      status: error.status,
      retryable: error.retryable,
    }));
    return json({ error: { code: error.code, message: error.message, retryable: error.retryable } }, error.status);
  }
  if (error instanceof ZodError) return json({ error: { code: 'INVALID_REQUEST', message: 'The recommendation request is invalid', retryable: false, issues: error.issues } }, 400);
  if (error instanceof SyntaxError) return json({ error: { code: 'INVALID_JSON', message: 'The request body is not valid JSON', retryable: false } }, 400);
  console.error('Unhandled recommendation error', error);
  return json({ error: { code: 'INTERNAL_ERROR', message: 'An unexpected error occurred', retryable: true } }, 500);
}

async function routeRecommendation(request: Request, env: RecommendationEnv): Promise<Response> {
  const contentLength = Number(request.headers.get('content-length') || 0);
  if (contentLength > 131_072) return json({ error: { code: 'PAYLOAD_TOO_LARGE', message: 'Payload exceeds 128 KiB', retryable: false } }, 413);
  const raw = await request.text();
  if (raw.length > 131_072) return json({ error: { code: 'PAYLOAD_TOO_LARGE', message: 'Payload exceeds 128 KiB', retryable: false } }, 413);
  let rawJson: unknown;
  try {
    rawJson = JSON.parse(raw);
  } catch {
    throw new ServiceError('INVALID_JSON', 'The request body is not valid JSON', 400, false);
  }
  const parsed = RecommendationRequestSchema.parse(rawJson);
  const fingerprintInput = {
    requestId: parsed.requestId,
    mode: parsed.mode,
    aiModel: parsed.aiModel || parsed.geminiModel,
    query: parsed.query,
    mediaType: parsed.mediaType,
    anchor: parsed.anchor,
    anchors: parsed.anchors,
    previousQuery: parsed.previousQuery,
    refinementQuery: parsed.refinementQuery,
    filters: parsed.filters,
    pageSize: parsed.pageSize,
  };
  const fingerprint = await requestFingerprint(fingerprintInput);
  const sessionId = parsed.requestId;
  let offset = 0;
  if (parsed.cursor) {
    const cursor = await parseCursor(env.CURSOR_SIGNING_SECRET, parsed.cursor);
    if (cursor.sessionId !== sessionId || cursor.requestId !== parsed.requestId || cursor.fingerprint !== fingerprint) {
      throw new ServiceError('INVALID_CURSOR', 'The cursor does not match this request', 400, false);
    }
    offset = cursor.offset;
  }

  if (supportsDirectFilterPagination(parsed)) {
    const page = await processFilterDiscoveryPage(env, parsed, offset);
    const nextCursor = page.nextOffset === null ? null : await createCursor(env.CURSOR_SIGNING_SECRET, {
      v: 1, sessionId, requestId: parsed.requestId, fingerprint, offset: page.nextOffset,
    });
    const response: RecommendationResponse = {
      requestId: parsed.requestId,
      results: page.results,
      totalResults: page.totalResults,
      nextCursor,
      hasMore: nextCursor !== null,
    };
    return json(response);
  }

  const stub = env.RECOMMENDATION_SESSIONS.getByName(sessionId);
  if (!parsed.cursor) {
    const status = await stub.getStatus(fingerprint);
    if (!status.exists) {
      await stub.store(
        fingerprint,
        await processRecommendation(env, parsed),
        parsed.mode !== 'filters',
      );
    }
  } else if (parsed.mode !== 'filters') {
    await expandGeneratedContinuation(env, parsed, fingerprint, offset, stub);
  }
  const page = await stub.getPage(fingerprint, offset, parsed.pageSize);
  const nextCursor = page.nextOffset === null ? null : await createCursor(env.CURSOR_SIGNING_SECRET, {
    v: 1, sessionId, requestId: parsed.requestId, fingerprint, offset: page.nextOffset,
  });
  const response: RecommendationResponse = {
    requestId: parsed.requestId,
    results: page.results,
    totalResults: page.totalCount,
    nextCursor,
    hasMore: nextCursor !== null,
  };
  return json(response);
}

export default {
  async fetch(request: Request, env: RecommendationEnv, ctx?: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const agent = await agentRoute(request, env);
    if(agent)return agent;
    const ask = await askRoute(request, env, ctx);
    if (ask) return ask;
    const talk = await talkRoute(request, env);
    if (talk) return talk;
    const scene = sharedSceneRoute(request);
    if (scene) return scene;
    const party = await watchPartyRoute(request, env);
    if (party) return party;
    if (url.pathname === '/health' && request.method === 'GET') {
      const credentials = tmdbCredentials(env);
      return json({
        status: 'ok',
        service: 'aliflix-recommendations',
        cloudflareAiConfigured: Boolean(env.AI?.run),
        geminiConfigured: hasGeminiCredentials(env),
        geminiModel: selectedAiModel(env),
        geminiKeySlots: configuredGeminiSlots(env).length,
        groqConfigured: Boolean(env.GROQ_API_KEY),
        tmdbConfigured: credentials.length > 0,
        tmdbApiKeysConfigured: credentials.filter(credential => credential.kind === 'key').length,
        tmdbDistinctCredentialsConfigured: credentials.length,
        subdlConfigured: Boolean(env.SUBDL_API_KEY),
        wyzieConfigured: Boolean(env.WYZIE_API_KEY?.trim()),
      });
    }
    if (url.pathname === '/v1/metadata/omdb') {
      if (request.method !== 'POST') return new Response(null, { status: 405, headers: { allow: 'POST' } });
      try {
        if (Number(request.headers.get('content-length')) > 4096) {
          throw new ServiceError('PAYLOAD_TOO_LARGE', 'OMDb lookup is too large', 413, false);
        }
        const lookup = await parseOmdbLookup(request);
        return await cachedCatalogue(omdbCacheKey(url.origin, lookup), METADATA_CACHE, ctx, async () => {
          await enforceRateLimit(request, env);
          return lookupOmdb(env, lookup);
        });
      } catch (error) { return errorResponse(error); }
    }
    if (url.pathname === '/v3/subtitles/audio-timing' && request.method === 'POST') {
      try {
        await enforceRateLimit(request, env, 'subtitles');
        return await subtitleAudioTiming(request, env);
      } catch (error) { return errorResponse(error); }
    }
    if (url.pathname === '/v3/subtitles' && request.method === 'GET') {
      try {
        await enforceRateLimit(request, env, 'subtitles');
        return json(await searchMergedSubtitles(env, url));
      } catch (error) { return errorResponse(error); }
    }
    const subtitleDownloadMatch = /^\/v3\/subtitles\/download\/([A-Za-z0-9_-]+)$/.exec(url.pathname);
    if (subtitleDownloadMatch && request.method === 'GET') {
      try {
        await enforceRateLimit(request, env, 'subtitles');
        const token = subtitleDownloadMatch[1];
        if (isWyzieSubtitleToken(token)) return await downloadWyzieSubtitle(env, token);
        return await downloadSubdlSubtitle(env, token);
      } catch (error) { return errorResponse(error); }
    }
    if (url.pathname === '/v3/categories') {
      if (request.method !== 'GET') return new Response(null, { status: 405 });
      try {
        return await cachedCatalogue(new URL(url.pathname, url.origin), METADATA_CACHE, ctx, async () => {
          await enforceRateLimit(request, env);
          return categories(env);
        });
      }
      catch (error) { return errorResponse(error); }
    }
    if (url.pathname === '/v3/discover' || url.pathname === '/v3/search/catalogue') {
      if (request.method !== 'GET') return json({ error: { code: 'METHOD_NOT_ALLOWED', message: 'Method not allowed', retryable: false } }, 405);
      try {
        const isDiscover = url.pathname === '/v3/discover';
        const { filter, page } = discoverArguments(url, !isDiscover);
        const category = (url.searchParams.get('category') || 'trending') as DiscoverCategory;
        if (isDiscover && !DISCOVER_CATEGORIES.includes(category) && !/^(genre|keyword):(movie|tv):\d+(?::[a-z0-9-]+)?$/.test(category))
          throw new ServiceError('INVALID_REQUEST', 'Unknown Discover category', 400, false);
        const cacheUrl = new URL(url.origin + url.pathname);
        cacheUrl.searchParams.set('v', '5'); cacheUrl.searchParams.set('type', filter); cacheUrl.searchParams.set('page', String(page));
        const query = (url.searchParams.get('query') || '').trim().slice(0, 160);
        const cacheQuery = query.toLowerCase().replace(/\s+/g, ' ').trim();
        cacheUrl.searchParams.set(isDiscover ? 'category' : 'query', isDiscover ? category : cacheQuery);
        const excluded = (url.searchParams.get('exclude') || '').split(',').map(value => Number(value)).filter(value => Number.isInteger(value) && value > 0).slice(0, 500);
        if (excluded.length) cacheUrl.searchParams.set('exclude', excluded.join(','));
        return await cachedCatalogue(cacheUrl, isDiscover ? DISCOVER_CACHE : SEARCH_CACHE, ctx, async () => {
          await enforceRateLimit(request, env, isDiscover ? 'general' : 'interactive-search');
          if (!isDiscover) return catalogueSearch(env, query, filter, page);
          return /^(genre|keyword):/.test(category)
            ? browse(env, category, page, excluded)
            : discoverCategory(env, category, filter as 'all' | 'movie' | 'tv', page);
        });
      } catch (error) { return errorResponse(error); }
    }
    const watchMatch = /^\/v3\/titles\/(movie|tv)\/([1-9]\d{0,8})\/watch$/.exec(url.pathname);
    if (watchMatch) {
      const region = url.searchParams.get('region') || '';
      if (request.method !== 'GET') return new Response(null, { status: 405, headers: { allow: 'GET' } });
      if (!/^[A-Z]{2}$/.test(region)) return json({ error: { code: 'INVALID_REQUEST', retryable: false } }, 400);
      const type = watchMatch[1] === 'movie' ? 'movie' : 'tv';
      const id = Number(watchMatch[2]);
      const key = new URL(url.pathname, url.origin);
      key.searchParams.set('region', region);
      try {
        return await cachedCatalogue(key, METADATA_CACHE, ctx, async () => {
          await enforceRateLimit(request, env);
          const tmdb = new TmdbClient(env, 3, request.signal);
          return { url: await tmdb.titleWatchLink(type, id, region) };
        });
      } catch (error) { return errorResponse(error); }
    }
    const titleMatch = /^\/v3\/titles\/(movie|tv)\/(\d+)$/.exec(url.pathname);
    const seasonMatch = /^\/v3\/tv\/([1-9]\d{0,8})\/seasons(?:\/(\d{1,4}))?$/.exec(url.pathname);
    if (seasonMatch) {
      if (request.method !== 'GET') return json({ error: { code: 'METHOD_NOT_ALLOWED', message: 'Method not allowed', retryable: false } }, 405);
      try {
        return await cachedCatalogue(new URL(url.pathname, url.origin), METADATA_CACHE, ctx, async () => {
          await enforceRateLimit(request, env);
          const tmdb = new TmdbClient(env, 3);
          return seasonMatch[2] === undefined ? tmdb.seasons(Number(seasonMatch[1]))
            : tmdb.episodes(Number(seasonMatch[1]), Number(seasonMatch[2]));
        });
      } catch (error) { return errorResponse(error); }
    }
    const personMatch = /^\/v3\/people\/(\d+)\/credits$/.exec(url.pathname);
    const isEditorialPicks = url.pathname === '/v3/editorial-picks';
    const isHomeFeed = url.pathname === '/v3/home';
    const isTitleSearch = url.pathname === '/v3/search/titles';
    const isCompanySearch = url.pathname === '/v3/search/companies';
    const isTvNetworkFeed = url.pathname === '/v3/tv-networks';
    if (titleMatch || personMatch || isEditorialPicks || isHomeFeed || isTitleSearch || isCompanySearch || isTvNetworkFeed) {
      if (request.method !== 'GET') return json({ error: { code: 'METHOD_NOT_ALLOWED', message: 'Method not allowed', retryable: false } }, 405);
      try {
        const key = new URL(url.pathname, url.origin);
        const query = (url.searchParams.get('query') || '').trim().slice(0, 160);
        const requestedRegion = (url.searchParams.get('region') || 'US').trim().toUpperCase();
        const region = /^[A-Z]{2}$/.test(requestedRegion) ? requestedRegion : 'US';
        if (isTitleSearch || isCompanySearch) key.searchParams.set('query', query.toLowerCase().replace(/\s+/g, ' ').trim());
        if (isTvNetworkFeed) key.searchParams.set('region', region);
        const policy = isHomeFeed ? HOME_EDGE_CACHE : isTitleSearch || isCompanySearch ? SEARCH_CACHE : METADATA_CACHE;
        return await cachedCatalogue(key, policy, ctx, async () => {
          if (isHomeFeed) {
            try {
              return (await env.CATALOGUE_HOME.getByName('shared-v1').get()).feed;
            } catch {
              throw new ServiceError('TMDB_UNAVAILABLE', 'Home catalogue is temporarily unavailable', 503, true);
            }
          }
          await enforceRateLimit(request, env, isTitleSearch || isCompanySearch ? 'title-search' : 'general');
          if (titleMatch) return titleDetails(env, titleMatch[1] as 'movie' | 'tv', Number(titleMatch[2]));
          if (personMatch) return personCredits(env, Number(personMatch[1]));
          if (isTitleSearch) return titleSearch(env, query);
          if (isCompanySearch) return companySearch(env, query);
          if (isTvNetworkFeed) return tvNetworkFeed(env, region);
          return editorialPicks(env);
        });
      } catch (error) { return errorResponse(error); }
    }
    if (url.pathname !== '/v3/recommendations') return json({ error: { code: 'NOT_FOUND', message: 'Not found', retryable: false } }, 404);
    if (request.method !== 'POST') return json({ error: { code: 'METHOD_NOT_ALLOWED', message: 'Method not allowed', retryable: false } }, 405);
    if (!request.headers.get('content-type')?.toLowerCase().includes('application/json')) return json({ error: { code: 'UNSUPPORTED_MEDIA_TYPE', message: 'Expected application/json', retryable: false } }, 415);
    try {
      await enforceRateLimit(request, env);
      return await routeRecommendation(request, env);
    } catch (error) { return errorResponse(error); }
  },
  async scheduled(_event: ScheduledController, env: RecommendationEnv, ctx: ExecutionContext) {
    ctx.waitUntil((async()=>{const service=env.ASK_RESEARCH.getByName('shared-v1');if(await service.needsRefresh())await service.refreshDaily();})().catch(error => {
      console.warn('ask_daily_retained', error instanceof Error ? error.name : 'error');
      throw error;
    }));
  },
} satisfies ExportedHandler<RecommendationEnv>;

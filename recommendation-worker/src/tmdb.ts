import { MediaType, RecommendationEnv, ServiceError, TmdbGenre, TmdbKeyword, TmdbListItem } from './types';

const BASE_URL = 'https://api.themoviedb.org/3';

export interface TmdbPage<T = TmdbListItem> { page: number; results: T[]; total_pages: number; total_results: number }

export interface TmdbReviewItem {
  id: string;
  author: string;
  author_details?: {
    name?: string;
    username?: string;
    avatar_path?: string | null;
    rating?: number | null;
  };
  content: string;
  created_at?: string;
  updated_at?: string;
  url?: string;
}

export interface TmdbCompany {
  id: number;
  name: string;
  logo_path?: string | null;
  origin_country?: string;
}

export interface TmdbNetwork {
  id: number;
  name: string;
  logo_path?: string | null;
  origin_country?: string;
}

export interface TmdbWatchProvider {
  provider_id: number;
  provider_name: string;
  logo_path?: string | null;
  display_priority?: number;
  display_priorities?: Record<string, number>;
}

export interface TmdbDetails extends TmdbListItem {
  genres?: TmdbGenre[]; runtime?: number | null; episode_run_time?: number[]; keywords?: { keywords?: TmdbKeyword[]; results?: TmdbKeyword[] };
  credits?: { cast?: Array<{ id: number; name: string; profile_path?: string | null; character?: string | null; roles?: Array<{ character?: string | null }> }>; crew?: Array<{ id: number; name: string; job?: string; profile_path?: string | null }> };
  aggregate_credits?: { cast?: Array<{ id: number; name: string; profile_path?: string | null; character?: string | null; roles?: Array<{ character?: string | null }> }> };
  status?: string; created_by?: Array<{ id: number; name: string; profile_path?: string | null }>;
  imdb_id?: string | null;
  external_ids?: { imdb_id?: string | null; tvdb_id?: number | null };
  videos?: { results?: Array<{ key: string; site: string; type: string; official: boolean; iso_639_1?: string }> };
  reviews?: { results?: TmdbReviewItem[] };
  recommendations?: TmdbPage;
  similar?: TmdbPage;
  belongs_to_collection?: { id: number; name: string; poster_path?: string | null; backdrop_path?: string | null } | null;
  release_dates?: { results?: Array<{ iso_3166_1: string; release_dates?: Array<{ certification?: string }> }> };
  content_ratings?: { results?: Array<{ iso_3166_1: string; rating?: string }> };
  networks?: TmdbNetwork[];
  production_companies?: TmdbCompany[];
}

export interface TmdbExternalIds {
  imdb_id?: string | null;
  tvdb_id?: number | null;
}

export interface TmdbCombinedCredits {
  cast?: Array<TmdbListItem & { media_type?: MediaType; character?: string }>;
  crew?: Array<TmdbListItem & { media_type?: MediaType; job?: string; department?: string }>;
}

export interface TmdbPerson {
  id: number;
  name: string;
  profile_path?: string | null;
  known_for_department?: string;
}

export type TmdbTrendingItem = TmdbListItem & { media_type?: MediaType | 'person' };

interface TmdbCredential { kind: 'key' | 'token'; value: string }

// Warm isolates serve many independent requests. Share only credential health
// within a binding set and best-effort edge POP cache, never responses or user queries.
interface TmdbHealth { blockedUntil: number; reason: 'auth' | 'rate' | 'transient' }
const healthByBindings = new WeakMap<object, Map<string, TmdbHealth>>();
const credentialDigestCache = new Map<string, string>();

async function tmdbHealthRequest(credential: TmdbCredential): Promise<Request> {
  let hex = credentialDigestCache.get(credential.value);
  if (!hex) {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(credential.value));
    hex = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
    if (credentialDigestCache.size >= 32) credentialDigestCache.clear();
    credentialDigestCache.set(credential.value, hex);
  }
  return new Request(`https://aliflix-provider-health.invalid/tmdb/${hex}`);
}

async function readEdgeHealth(credential: TmdbCredential, now: number): Promise<TmdbHealth | undefined> {
  try {
    const req = await tmdbHealthRequest(credential);
    const cached = await caches.default.match(req);
    const entry = cached && await cached.json<TmdbHealth>();
    return entry && entry.blockedUntil > now ? entry : undefined;
  } catch {
    return undefined;
  }
}

async function writeEdgeHealth(credential: TmdbCredential, reason: TmdbHealth['reason'], blockedUntil: number, now: number): Promise<void> {
  if (reason !== 'auth' && reason !== 'rate') return;
  try {
    const req = await tmdbHealthRequest(credential);
    const ttl = Math.max(1, Math.ceil((blockedUntil - now) / 1000));
    await caches.default.put(req, Response.json({ reason, blockedUntil }, { headers: { 'cache-control': `max-age=${ttl}` } }));
  } catch {}
}

function readTokenAudience(token: string): string | undefined {
  try {
    const payload = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
    const audience = (JSON.parse(atob(payload)) as { aud?: unknown }).aud;
    return typeof audience === 'string' && /^[a-f0-9]{32}$/i.test(audience) ? audience.toLowerCase() : undefined;
  } catch {
    return undefined;
  }
}

export function tmdbCredentials(env: Pick<RecommendationEnv, 'TMDB_API_KEY' | 'TMDB_READ_ACCESS_TOKEN'>): TmdbCredential[] {
  const keys = Object.entries(env)
    .filter(([name, value]) => /^TMDB_API_KEY(?:S|\d+|_[A-Z0-9]+(?:_[A-Z0-9]+)*)?$/.test(name) && typeof value === 'string')
    .sort(([a], [b]) => a.localeCompare(b))
    .flatMap(([, value]) => (value as string).split(/[\s,]+/).filter(Boolean));
  const identity = (key: string) => /^[a-f0-9]{32}$/i.test(key) ? key.toLowerCase() : key;
  const distinct = new Map(keys.map(value => [identity(value), { kind: 'key' as const, value }]));
  const credentials: TmdbCredential[] = [...distinct.values()];
  const tokens = Object.entries(env)
    .filter(([name, value]) => /^TMDB_READ_ACCESS_TOKEN(?:S|\d+|_[A-Z0-9]+(?:_[A-Z0-9]+)*)?$/.test(name) && typeof value === 'string')
    .flatMap(([, value]) => (value as string).split(/[\s,]+/).filter(Boolean));
  const audiences = new Set(distinct.keys());
  for (const value of new Set(tokens)) {
    const audience = readTokenAudience(value);
    if (audience && audiences.has(audience)) continue;
    if (audience) audiences.add(audience);
    credentials.push({ kind: 'token', value });
  }
  return credentials;
}

export class TmdbClient {
  private used = 0;
  private readonly credentials: TmdbCredential[];
  private readonly health: Map<string, TmdbHealth>;
  private edgeLoaded?: Promise<void>;
  // Filters use the conservative default. Generated Describe/Similar requests
  // explicitly raise this to 40 while capping their AI calls so even the
  // provider-retry path stays below Cloudflare Free's 50-subrequest ceiling.
  constructor(env: RecommendationEnv, private readonly budget = 38, private readonly deadline?: AbortSignal) {
    const credentials = tmdbCredentials(env);
    this.health = healthByBindings.get(env) ?? new Map<string, TmdbHealth>();
    healthByBindings.set(env, this.health);
    const start = Math.floor(Math.random() * credentials.length);
    this.credentials = [...credentials.slice(start), ...credentials.slice(0, start)];
  }
  get callsUsed(): number { return this.used; }
  get callsRemaining(): number { return this.budget - this.used; }
  private defer(credential: TmdbCredential, reason: TmdbHealth['reason'], until: number, now = Date.now()) {
    const prior = this.health.get(credential.value);
    if (!prior || prior.blockedUntil < until) this.health.set(credential.value, { reason, blockedUntil: until });
    return writeEdgeHealth(credential, reason, until, now);
  }
  // A client belongs to one Worker request. Load edge hints once even when
  // movie, TV, people and genre calls start together. Never share I/O promises
  // between requests. Newer local failures take precedence over old edge data.
  private async loadEdgeHealth() {
    const now = Date.now();
    await Promise.all(this.credentials.map(async credential => {
      if ((this.health.get(credential.value)?.blockedUntil ?? 0) > now) return;
      const edge = await readEdgeHealth(credential, now);
      if (edge && (this.health.get(credential.value)?.blockedUntil ?? 0) < edge.blockedUntil)
        this.health.set(credential.value, edge);
    }));
  }
  collection(id:number):Promise<{parts:TmdbListItem[]}> {return this.request(`/collection/${id}`,{language:'en-US'},3600);}

  async seasons(id: number) {
    const result = await this.request<{ seasons?: Array<{ season_number: number; name: string; episode_count: number }> }>(`/tv/${id}`, { language: 'en-US' }, 3600);
    return { tmdbId: id, seasons: (result.seasons || []).filter(s => s.season_number >= 0).map(s => ({
      number: s.season_number, title: s.name, episodeCount: s.episode_count,
    })) };
  }

  async episodes(id: number, season: number) {
    const result = await this.request<{ episodes?: Array<{ episode_number: number; season_number: number; name: string; overview: string; still_path: string | null; runtime: number | null;air_date?:string }> }>(`/tv/${id}/season/${season}`, { language: 'en-US' }, 3600);
    return { tmdbId: id, seasonNumber: season, episodes: (result.episodes || [])
      .filter(e => e.season_number === season && e.episode_number > 0).map(e => ({
        number: e.episode_number, seasonNumber: season, title: e.name, overview: e.overview,
        stillPath: e.still_path, runtime: e.runtime,airDate:e.air_date,
      })) };
  }

  private async request<T>(path: string, params: Record<string, string | number | boolean | undefined> = {}, cacheTtl?: number): Promise<T> {
    if (!this.credentials.length) {
      throw new ServiceError('TMDB_AUTH_FAILED', 'TMDB is not configured', 503, true);
    }
    const url = new URL(`${BASE_URL}${path}`);
    for (const [key, value] of Object.entries(params)) if (value !== undefined) url.searchParams.set(key, String(value));
    url.searchParams.sort();
    const attempted = new Set<TmdbCredential>();
    let lastFailure: ServiceError | undefined;
    this.deadline?.throwIfAborted();
    if (this.credentials.length > 1) await (this.edgeLoaded ??= this.loadEdgeHealth());
    for (let attempt = 0; attempt < Math.max(3, this.credentials.length); attempt++) {
      this.deadline?.throwIfAborted();
      if (this.callsRemaining <= 0 && (attempt === 0 || this.used >= this.budget + this.credentials.length - 1)) break;
      const now = Date.now();
      // No await between checking the shared budget and reserving this call.
      const usable = this.credentials.filter(candidate => (this.health.get(candidate.value)?.blockedUntil ?? 0) <= now);
      // Transport failures are a preference, never a reason to block every route.
      if (!usable.length) usable.push(...this.credentials.filter(c => this.health.get(c.value)?.reason === 'transient'));
      const credential = usable.find(candidate => !attempted.has(candidate)) ?? usable[0];
      if (!credential) break;
      attempted.add(credential);
      const target = new URL(url);
      const headers: Record<string, string> = { accept: 'application/json' };
      authenticate(credential, target, headers);
      this.used++;
      const timeout = AbortSignal.timeout(path.startsWith('/search/') && usable.length > 1 && attempt === 0 ? 1_600 : 2_800);
      const signal = this.deadline ? AbortSignal.any([this.deadline, timeout]) : timeout;
      try {
        const response = await fetch(target, { headers, signal,
          ...(cacheTtl ? { cf: { cacheTtlByStatus: { '200-299': cacheTtl, '300-599': -1 }, cacheEverything: true } } : {}) });
        if (response.ok) {
          const body = await response.json() as { results?: unknown; success?: boolean; status_code?: number };
          if (body?.success === false && [3, 7, 10, 14, 35].includes(body.status_code ?? 0)) {
            await this.defer(credential, 'auth', Date.now() + 300_000);
            lastFailure = new ServiceError('TMDB_AUTH_FAILED', 'TMDB rejected a configured credential', 503, false);
            continue;
          }
          if (body?.success === false || !body || (path.startsWith('/search/') && !Array.isArray(body.results))) {
            throw new Error('Invalid TMDB response');
          }
          return body as T;
        }
        await response.body?.cancel().catch(() => undefined);
        if (response.status === 401 || response.status === 403) {
          await this.defer(credential, 'auth', Date.now() + 300_000);
          lastFailure = new ServiceError('TMDB_AUTH_FAILED', 'TMDB rejected a configured credential', 503, false);
          continue;
        }
        if (response.status === 404) throw new ServiceError('TMDB_NOT_FOUND', 'TMDB resource was not found', 404, false);
        if (response.status !== 429 && response.status !== 408 && response.status < 500) {
          throw new ServiceError('TMDB_UNAVAILABLE', `TMDB request failed (${response.status})`, 502, false);
        }
        if (response.status === 429) {
          const header = response.headers.get('retry-after');
          const retryNow = Date.now();
          const retryAt = header && /^\d+$/.test(header) ? retryNow + Number(header) * 1000 : Date.parse(header ?? '');
          await this.defer(credential, 'rate', Math.max(retryNow + 1_000, retryAt || retryNow + 10_000), retryNow);
          lastFailure = new ServiceError('TMDB_RATE_LIMITED', 'TMDB asked this request to back off', 503, true);
          continue;
        }
        await this.defer(credential, 'transient', Date.now() + 5_000);
        lastFailure = new ServiceError('TMDB_UNAVAILABLE', `TMDB request failed (${response.status}) for ${path}`, 503, true);
      } catch (error) {
        this.deadline?.throwIfAborted();
        if (error instanceof ServiceError) throw error;
        await this.defer(credential, 'transient', Date.now() + 5_000);
        lastFailure = new ServiceError('TMDB_UNAVAILABLE', `TMDB request timed out or failed for ${path}`, 503, true);
      }
    }
    if (lastFailure) throw lastFailure;
    if ([...this.health.values()].some(entry => entry.reason === 'rate' && entry.blockedUntil > Date.now()))
      throw new ServiceError('TMDB_RATE_LIMITED', 'TMDB asked this request to back off', 503, true);
    throw new ServiceError('TMDB_UNAVAILABLE', 'TMDB credentials or request budget unavailable', 503, true);
  }

  searchMulti(query: string, page = 1): Promise<TmdbPage<TmdbTrendingItem & { profile_path?: string; adult?: boolean }>> {
    return this.request('/search/multi', { query, page, include_adult: false, language: 'en-US' }, 300);
  }
  trending(type: MediaType, page = 1): Promise<TmdbPage> {
    return this.request(`/trending/${type}/week`, { page, language: 'en-US' }, 900);
  }
  searchTitle(type: MediaType, query: string, page = 1): Promise<TmdbPage> { return this.request(`/search/${type}`, { query, page, include_adult: false }, 3600); }
  searchKeyword(query: string): Promise<TmdbPage<TmdbKeyword>> { return this.request('/search/keyword', { query, page: 1 }, 3600); }
  searchPerson(query: string, page = 1): Promise<TmdbPage<TmdbPerson>> { return this.request('/search/person', { query, page, include_adult: false }, 3600); }
  searchCompany(query: string): Promise<TmdbPage<TmdbCompany>> { return this.request('/search/company', { query, page: 1 }, 3600); }
  discover(type: MediaType, params: Record<string, string | number | boolean | undefined>): Promise<TmdbPage> {
    return this.request(`/discover/${type}`, { include_adult: false, ...params }, 1800);
  }
  /** Identity/hard-filter verification needs structured metadata, not complete
   * casts, reviews and neighbouring catalogues for every candidate. */
  researchDetails(type: MediaType, id: number): Promise<TmdbDetails> {
    return this.request(`/${type}/${id}`, { language:'en-US', ...(type==='tv'?{append_to_response:'external_ids'}:{}) }, 3600);
  }
  researchPosters(type:MediaType,id:number):Promise<{posters:Array<{file_path:string;iso_639_1?:string|null;vote_average?:number}>}> {
    return this.request(`/${type}/${id}/images`,{include_image_language:'en,null'}, 3600);
  }
  researchAnchor(type: MediaType, id: number): Promise<TmdbDetails> {
    return this.request(`/${type}/${id}`, {language:'en-US',append_to_response:type==='tv'?'keywords,recommendations':'keywords,credits,recommendations'}, 3600);
  }
  details(type: MediaType, id: number): Promise<TmdbDetails> {
    return this.request(`/${type}/${id}`, {
      append_to_response: type === 'tv'
        ? 'keywords,aggregate_credits,external_ids,reviews,videos,content_ratings,recommendations,similar'
        : 'keywords,credits,external_ids,reviews,videos,release_dates,recommendations,similar',
    });
  }
  storyIdentity(type:MediaType,id:number):Promise<TmdbDetails>{
    return this.request(`/${type}/${id}`,{language:'en-US',append_to_response:type==='movie'?'credits':'external_ids'},3600);
  }
  async episodeCast(id:number,season:number,episode:number){
    const result=await this.request<{cast?:Array<{name:string;character?:string}>;guest_stars?:Array<{name:string;character?:string}>}>(`/tv/${id}/season/${season}/episode/${episode}/credits`,{language:'en-US'},3600);
    return [...(result.cast||[]),...(result.guest_stars||[])];
  }
  externalIds(type: MediaType, id: number): Promise<TmdbExternalIds> {
    return this.request(`/${type}/${id}/external_ids`);
  }
  recommendations(type: MediaType, id: number, page = 1): Promise<TmdbPage> {
    return this.request(`/${type}/${id}/recommendations`, { page, language: 'en-US' });
  }
  similar(type: MediaType, id: number, page = 1): Promise<TmdbPage> {
    return this.request(`/${type}/${id}/similar`, { page, language: 'en-US' });
  }
  tvAttributionDetails(id: number): Promise<TmdbDetails> {
    return this.request(`/tv/${id}`, { language: 'en-US' });
  }
  watchProviders(type: MediaType, region: string): Promise<{ results: TmdbWatchProvider[] }> {
    return this.request(`/watch/providers/${type}`, { language: 'en-US', watch_region: region });
  }

  async titleWatchLink(type: MediaType, id: number, region: string): Promise<string | null> {
    const offers = await this.request<{ results?: Record<string, {
      link?: string;
      flatrate?: TmdbWatchProvider[];
      free?: TmdbWatchProvider[];
      ads?: TmdbWatchProvider[];
      rent?: TmdbWatchProvider[];
      buy?: TmdbWatchProvider[];
    }> }>(`/${type}/${id}/watch/providers`, {}, 3600);
    const market = offers.results?.[region];
    if (!market?.link || ![market.flatrate, market.free, market.ads, market.rent, market.buy]
      .some(list => list?.some(provider => provider.provider_id > 0))) return null;
    try {
      const link = new URL(market.link);
      if (link.origin !== 'https://www.themoviedb.org' || link.username || link.password ||
          !new RegExp(`^/${type}/${id}(?:-[^/]+)?/watch/?$`).test(link.pathname)) return null;
      link.search = '';
      link.searchParams.set('locale', region);
      link.hash = '';
      return link.href;
    } catch {
      return null;
    }
  }
  personCombinedCredits(id: number): Promise<TmdbCombinedCredits> {
    return this.request(`/person/${id}/combined_credits`, { language: 'en-US' });
  }
  person(id: number): Promise<TmdbPerson> {
    return this.request(`/person/${id}`, { language: 'en-US' });
  }
  findByImdbId(imdbId: string): Promise<{ movie_results: TmdbListItem[]; tv_results: TmdbListItem[]; person_results: TmdbPerson[] }> {
    return this.request(`/find/${encodeURIComponent(imdbId)}`, { external_source: 'imdb_id', language: 'en-US' }, 3600);
  }
  genres(type: MediaType): Promise<{ genres: TmdbGenre[] }> { return this.request(`/genre/${type}/list`, {}, 86400); }
  trendingAll(page: number): Promise<TmdbPage<TmdbTrendingItem>> {
    return this.request('/trending/all/week', { page, language: 'en-US' });
  }
  nowPlayingMovies(page: number): Promise<TmdbPage> {
    return this.request('/movie/now_playing', { page, language: 'en-US' });
  }
  onTheAirTv(page: number): Promise<TmdbPage> {
    return this.request('/tv/on_the_air', { page, language: 'en-US' });
  }
  popular(type: MediaType, page: number): Promise<TmdbPage> {
    return this.request(`/${type}/popular`, { page, language: 'en-US' });
  }
}

export function applyTmdbAuthentication(env: Pick<RecommendationEnv, 'TMDB_API_KEY' | 'TMDB_READ_ACCESS_TOKEN'>, url: URL, headers: HeadersInit): void {
  const health = healthByBindings.get(env);
  const now = Date.now();
  const credentials = tmdbCredentials(env);
  const credential = credentials.find(c => (health?.get(c.value)?.blockedUntil ?? 0) <= now) ?? credentials[0];
  if (credential) authenticate(credential, url, headers as Record<string, string>);
}

function authenticate(credential: TmdbCredential, url: URL, headers: Record<string, string>) {
  if (credential.kind === 'key') url.searchParams.set('api_key', credential.value);
  else headers.authorization = `Bearer ${credential.value}`;
}

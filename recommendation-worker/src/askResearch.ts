import { gemini4LiveRecommendationPicks, liveRecommendationPicks } from './fastRecommendations';
import { groqFastPicks } from './groq';
import { candidateEvidence } from "./askEvidence";
import { DurableObject } from "cloudflare:workers";
import { z } from "zod";
import {
  RecommendationRequestSchema,
  RecommendationFiltersSchema,
} from "./schemas";
import { TmdbClient, TmdbDetails } from "./tmdb";
import { mergeFilters, passesHardFilters, normalize } from "./ranking";
import { toCandidate, mergeDetails } from "./engine";
import { boundedJson } from "./talkProviders";
import { verifyIdentity } from "./watchParty";
import type {
  RecommendationEnv,
  RecommendationResult,
  MediaType,
} from "./types";
import { ServiceError } from "./types";
import { createCursor, parseCursor } from './session';
import { discoveryConstraints, normalizeSpokenRuntime } from './discoveryConstraints';
import { discoveryParams, validDiscoveryItem } from './discover';
import { simpleTalkDiscoveryGenres } from './talkIntent';

const DAY = 86_400_000;
const Taste = z
  .object({
    id: z.number().int().positive(),
    type: z.enum(["movie", "tv"]),
    kind: z.enum(["favorite", "saved", "watched", "dislike"]),
  })
  .strict();
export const AskRequestSchema = RecommendationRequestSchema.and(
  z.object({ library: z.array(Taste).max(80).default([]), candidateHints:z.array(z.object({title:z.string().trim().min(1).max(180),year:z.number().int().min(1870).max(2200)})).max(8).optional(), voiceFast:z.boolean().optional() }),
);
/** Explicit quotas keep negative feedback from crowding every Favorite out of
 * the bounded taste snapshot. Saved intent and playback remain separate roles. */
export function researchTaste(items:Array<z.infer<typeof Taste>>){
 const rejected=new Set(items.filter(v=>v.kind==='dislike').map(v=>v.type+':'+v.id));
 const priority=['favorite','saved','dislike','watched'] as const;
 const unique=new Map<string,z.infer<typeof Taste>>();
 for(const kind of priority)for(const item of items.filter(v=>v.kind===kind)){
  const key=item.type+':'+item.id;if(rejected.has(key)&&kind!=='dislike')continue;
  if(!unique.has(key))unique.set(key,item);
 }
 const all=[...unique.values()];const selected=priority.flatMap((kind,i)=>all.filter(v=>v.kind===kind).slice(0,[4,2,1,1][i]));
 const keys=new Set(selected.map(v=>v.type+':'+v.id));
 return [...selected,...all.filter(v=>!keys.has(v.type+':'+v.id))].slice(0,8);
}
export const WebResearchSchema = z
  .object({
    query: z.string().trim().min(3).max(600),
    recent: z.boolean().default(false),
  })
  .strict();
type AskRequest = z.infer<typeof AskRequestSchema>;
// Equivalent legacy provider aliases share research. The actual Hydrogen
// pipeline has its own result identity so older cached results cannot win.
export const researchCacheIdentity=(request:AskRequest)=>({...request,requestId:undefined,cursor:undefined,aiModel:undefined,geminiModel:undefined,voiceFast:undefined});
export const ASK_RESULT_CACHE_PREFIX = 'stable-results-v17:';
const usesGemini4Live=(request:AskRequest)=>!request.candidateHints?.length;
export function catalogueDiscoveryPlan(query: string) {
  const runtime = /\b(?:under|less than|at most|max(?:imum)?|no longer than)\s+\d{1,3}\s*(?:minutes?|mins?|hours?|hrs?|h)\b/gi;
  const mood = /\b(feel[- ]good|uplifting|mind[- ]bending|hidden gems?)\b/i;
  const language = /\b(Korean|Japanese|French|Spanish|German|Hindi|Tamil|Telugu|Malayalam|Kannada)\b/i;
  const languages: Record<string, string> = { korean: 'ko', japanese: 'ja', french: 'fr', spanish: 'es', german: 'de',
    hindi: 'hi', tamil: 'ta', telugu: 'te', malayalam: 'ml', kannada: 'kn' };
  const moodWord = mood.exec(query)?.[1].toLowerCase();
  const languageName = language.exec(query)?.[1].toLowerCase();
  const plainQuery = normalizeSpokenRuntime(query).replace(/\b(?:make|pick)\s+(?:me|us)\b|\b(?:a )?list of\b/gi, ' ');
  const genres = simpleTalkDiscoveryGenres(plainQuery.replace(runtime, ' ').replace(mood, ' ').replace(language, ' '));
  if (genres === null) return null;
  const category = moodWord?.startsWith('mind') ? 'mind-bending' : moodWord && !moodWord.startsWith('hidden') ? 'feel-good' : undefined;
  return { genres, category, hiddenGems: moodWord?.startsWith('hidden') === true, language: languageName ? languages[languageName] : undefined } as const;
}
const generationIdentity=(request:AskRequest)=>({
  ...researchCacheIdentity(request),
  generationModel:'gemini-4-live',
});

export type WebFinding = {
  title: string;
  url: string;
  text: string;
  published?: string;
  attribution: string;
};
type ResearchMedia = RecommendationResult & {
  imdbId?: string;
  productionCompanyIds?: number[];
  collectionId?: number;
};
type RelatedPick={id:number;title:string;year:number;genreIds?:number[];sharedCreator?:boolean;why?:string};
type ResearchAnchor={tmdbId:number;mediaType:MediaType;title?:string;originalTitle?:string;year:string;genres?:string[];genreIds?:number[];countries?:string[];language?:string;creators?:string[];creatorIds?:number[];keywords?:string[];related?:RelatedPick[]};
type Research = {
  answer?: string;
  evidence: WebFinding[];
  cached: boolean;
  credits: number;
  retrievedAt: number;
};
type Usage = {
  elapsedMs: number;
  firstResultsMs?:number;
  tavilyCredits: number;
  researchCached: boolean;
  gptCalls: number;
  geminiCalls?: number;
  generationModel?: string;
  generationProject?: string;
  pipeline?: string;
  clefCalls: number;
  generated: number;
  reusedCandidates?: number;
  verified: number;
  accepted: number;
  neurons: number | null;
  meteredNeurons?: number;
  neuronEstimate?: number;
  aiUsage?: Array<{
    model: string;
    usage: {
      inputTokens: number;
      outputTokens: number;
      totalTokens: number;
      neurons?: number;
    };
  }>;
};
type ResearchResult={results:RecommendationResult[];metrics:Usage;cached?:boolean;inProgress?:boolean;incomplete?:boolean;nextCursor?:string|null;hasMore?:boolean;totalResults?:number;researchBrief?:{answer?:string;excerpts:Array<{title:string;url:string;text:string}>}};
const clean = (v: unknown, max = 1200) =>
  typeof v === "string"
    ? v
        .replace(/<[^>]*>/g, " ")
        .replace(/\s+/g, " ")
        .trim()
        .slice(0, max)
    : "";
export function safeResearchUrl(raw: string): string | undefined {
  try {
    const u = new URL(raw);
    if (
      u.protocol !== "https:" ||
      u.username ||
      u.password ||
      u.port ||
      !u.hostname.includes(".") ||
      /^(?:localhost|127\.|10\.|192\.168\.|169\.254\.|\[)/.test(u.hostname) ||
      /(?:^|\.)(?:themoviedb\.org|imdb\.com|fandom\.com|reddit\.com)$/.test(
        u.hostname,
      )
    )
      return;
    u.hash = "";
    return u.toString();
  } catch {
    return;
  }
}
const digest = async (v: unknown) =>
  Array.from(
    new Uint8Array(
      await crypto.subtle.digest(
        "SHA-256",
        new TextEncoder().encode(JSON.stringify(v)),
      ),
    ),
  )
    .map((v) => v.toString(16).padStart(2, "0"))
    .join("");

/** A provider still reporting yesterday's quota shortly after midnight gets
 * one delayed recovery probe, rather than being latched unavailable all day. */
export function researchQuotaRetryAt(now:number):number {
 const midnight=Date.parse(new Date(now).toISOString().slice(0,10));
 return now-midnight<900000?now+900000:midnight+86400000+60000;
}
export function researchBudgetState(counts:{aiDay:number;aiMonth:number;searchDay:number;searchMonth:number;neurons:number},now=Date.now()) {
 const day=Date.parse(new Date(now).toISOString().slice(0,10))+DAY+60000;
 const date=new Date(now);const month=Date.UTC(date.getUTCFullYear(),date.getUTCMonth()+1,1)+60000;
 const remaining={aiDay:Math.max(0,96-counts.aiDay),aiMonth:Math.max(0,2400-counts.aiMonth),searchDay:Math.max(0,40-counts.searchDay),searchMonth:Math.max(0,800-counts.searchMonth),neurons:Math.max(0,9000-counts.neurons)};
 const retryAt=Math.max(remaining.aiDay===0||remaining.searchDay===0||remaining.neurons===0?day:0,remaining.aiMonth===0||remaining.searchMonth===0?month:0);
 return {remaining,limited:retryAt>now,retryAt};
}
export function planFilters(raw: unknown) {
  const value =
    raw && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
  return RecommendationFiltersSchema.parse(
    Object.fromEntries(
      Object.entries(value).filter(
        ([key, v]) =>
          v !== null &&
          v !== "" &&
          !(
            v === 0 &&
            [
              "minimumYear",
              "maximumYear",
              "minimumRuntimeMinutes",
              "maximumRuntimeMinutes",
            ].includes(key)
          ),
      ),
    ),
  );
}
/** Preserve explicit catalogue constraints independently of model phrasing. */
export function researchFilters(
  type: MediaType,
  request: z.infer<typeof RecommendationFiltersSchema>,
  planned: z.infer<typeof RecommendationFiltersSchema>,
  query: string,
) {
  const filters = discoveryConstraints(mergeFilters(request, planned), query);
  const scienceFiction=/\b(?:science[- ]fiction|sci[- ]?fi)\b|خيال\s+علمي/i.exec(query);
  const excludesScienceFiction=scienceFiction&&/\b(?:no|not|without|avoid|exclude|excluding)\s+(?:any\s+)?$/i.test(query.slice(0,scienceFiction.index));
  const declared=scienceFiction&&!excludesScienceFiction?"Science Fiction":undefined;
  if(excludesScienceFiction)filters.excludedGenres=[...filters.excludedGenres,"Science Fiction"];
  const canonical = (genre: string) => {
    if (type !== "tv") return genre;
    const key = normalize(genre);
    return [
      "science fiction",
      "sci fi",
      "fantasy",
      "science fiction fantasy",
      "sci fi fantasy",
    ].includes(key)
      ? "Sci-Fi & Fantasy"
      : ["action", "adventure", "action adventure"].includes(key)
        ? "Action & Adventure"
        : ["war", "politics", "war politics"].includes(key)
          ? "War & Politics"
          : genre;
  };
  filters.includedGenres = [
    ...new Set(
      [...filters.includedGenres, ...(declared ? [declared] : [])].map(
        canonical,
      ),
    ),
  ];
  filters.excludedGenres = [...new Set(filters.excludedGenres.map(canonical))];
  if (
    filters.includedGenres.some((v) =>
      filters.excludedGenres.some((e) => normalize(v) === normalize(e)),
    )
  )
    throw new ServiceError(
      "CONTRADICTORY_FILTERS",
      "Conflicting genre filters",
      400,
      false,
    );
  return filters;
}
export function researchFailure(error: unknown) {
  const message = error instanceof Error ? error.message : "";
  const match = /ASK_SERVICE:([A-Z_]+):(\d{3})/.exec(message);
  return error instanceof ServiceError
    ? { code: error.code, status: error.status }
    : match
      ? { code: match[1], status: Number(match[2]) }
      : undefined;
}
const wireFailure = (error: unknown) => {
  const failure = researchFailure(error);
  return new Error(
    `ASK_SERVICE:${failure?.code || "RESEARCH_UNAVAILABLE"}:${failure?.status || 503}`,
  );
};
function remaining(signal: AbortSignal) {
  signal.throwIfAborted();
}
function boundedInference<T>(
  work: Promise<T>,
  signal: AbortSignal,
  ms: number,
): Promise<T> {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new ServiceError("AI_TIMEOUT", "Research timed out", 503, true));
    }, ms);
    const aborted = () => {
      cleanup();
      reject(
        new ServiceError("RESEARCH_CANCELLED", "Research cancelled", 499, true),
      );
    };
    const cleanup = () => {
      clearTimeout(timer);
      signal.removeEventListener("abort", aborted);
    };
    if (signal.aborted) {
      aborted();
      return;
    }
    signal.addEventListener("abort", aborted, { once: true });
    work.then(
      (value) => {
        cleanup();
        resolve(value);
      },
      (error) => {
        cleanup();
        reject(error);
      },
    );
  });
}
async function lanes<T, R>(
  items: T[],
  count: number,
  fn: (item: T, index: number) => Promise<R>,
): Promise<R[]> {
  const out: R[] = new Array(items.length);
  let next = 0;
  await Promise.all(
    Array.from({ length: Math.min(count, items.length) }, async () => {
      while (next < items.length) {
        const i = next++;
        out[i] = await fn(items[i], i);
      }
    }),
  );
  return out;
}
export function clefProbability(value: unknown): number {
  if (typeof value === "number" && Number.isFinite(value))
    return Math.max(0, Math.min(1, value));
  if (value && typeof value === "object") {
    const v = value as Record<string, unknown>;
    for (const key of ["noul", "probability", "value", "yes", "true"])
      if (typeof v[key] === "number") return clefProbability(v[key]);
  }
  throw new ServiceError(
    "CLEF_UNAVAILABLE",
    "Relevance evaluation unavailable",
    503,
    true,
  );
}
export function clefVerdict(value: unknown): number {
  if (!value || typeof value !== "object")
    throw new ServiceError(
      "CLEF_UNAVAILABLE",
      "Relevance evaluation unavailable",
      503,
      true,
    );
  const v = value as {
    type?: string;
    choice?: string;
    probabilities?: Record<string, number>;
  };
  if (
    v.type !== "choice" ||
    !["strong", "relevant", "weak", "unsupported"].includes(v.choice || "")
  )
    throw new ServiceError(
      "CLEF_UNAVAILABLE",
      "Relevance evaluation unavailable",
      503,
      true,
    );
  if (v.choice !== "strong" && v.choice !== "relevant") return 0;
  const probabilities = v.probabilities;
  if (
    !probabilities ||
    !Number.isFinite(probabilities.strong) ||
    !Number.isFinite(probabilities.relevant)
  )
    throw new ServiceError(
      "CLEF_UNAVAILABLE",
      "Relevance evaluation unavailable",
      503,
      true,
    );
  // This is only an internal ordering signal, never a verified match percentage.
  return (
    clefProbability(probabilities.strong) +
    0.6 * clefProbability(probabilities.relevant)
  );
}
const PickSchema = z.object({
  title: z.string().min(1).max(180),
  year: z.number().int().min(1870).max(2200),
  evidence: z.array(z.number().int().min(0).max(15)).max(4).default([]),
  reason: z.string().max(140).default(""),
});
export const PicksSchema = z.object({ candidates: z.array(z.unknown()).max(64).transform(items=>items.flatMap(item=>{
  const valid=PickSchema.safeParse(item);return valid.success?[valid.data]:[];
})) });
/** One global coordinator owns free-tier reservations and atomic editorial publication.
 * Identity shards isolate TMDB fan-out; every persisted row is bounded and expires. */
export async function editorialSeedCandidates(tmdb:TmdbClient,type:MediaType,minimumYear:number,maximumYear:number) {
  const pages=await lanes([1,2,3],2,page=>tmdb.discover(type,{
    page,sort_by:"popularity.desc",...(type==="tv"?{"first_air_date.gte":`${minimumYear}-01-01`,"first_air_date.lte":`${maximumYear}-12-31`}:{"primary_release_date.gte":`${minimumYear}-01-01`,"primary_release_date.lte":`${maximumYear}-12-31`})
  }));
  const seen=new Set<number>();
  return pages.flatMap(p=>p.results).flatMap(item=>{
    const title=(type==="tv"?item.name:item.title)?.trim();
    const year=Number((type==="tv"?item.first_air_date:item.release_date)?.slice(0,4));
    if(!title||!item.id||seen.has(item.id)||!Number.isInteger(year)||year<minimumYear||year>maximumYear)return [];
    seen.add(item.id);return [{title,year,id:item.id,evidence:[] as number[],reason:""}];
  }).slice(0,60);
}

export function catalogueSuggestions(items:Array<import('./types').TmdbListItem & {adult?:boolean}>,type:MediaType,genres:Map<number,string>,today=new Date().toISOString().slice(0,10)):RecommendationResult[] {
 const seen=new Set<number>();const minimum=Number(today.slice(0,4))-3;
 return items.flatMap(item=>{
  const date=(type==='movie'?item.release_date:item.first_air_date)||'';
  if(item.adult||!item.poster_path||!/^\d{4}-\d{2}-\d{2}$/.test(date)||date>today||Number(date.slice(0,4))<minimum||(item.vote_count||0)<20||(item.vote_average||0)<6||seen.has(item.id))return [];
  const c=toCandidate(item,type,genres);if(!c)return [];seen.add(item.id);
  return [{tmdbId:c.tmdbId,mediaType:type,title:c.title,originalTitle:c.originalTitle,posterPath:c.posterPath,backdropPath:c.backdropPath,releaseDate:c.releaseDate,genres:c.genres,originalLanguage:c.originalLanguage,originCountries:c.originCountries,tmdbRating:c.tmdbRating,tmdbVoteCount:c.tmdbVoteCount,matchLevel:'Relevant' as const,finalScore:0,matchReasons:[],retrievalSources:[`https://www.themoviedb.org/${type}/${c.tmdbId}`]}];
 }).slice(0,24);
}

export class AskResearch extends DurableObject<RecommendationEnv> {
  private flights = new Map<string, Promise<unknown>>();
  private controllers = new Map<string, AbortController>();
  private webControllers = new Map<string, AbortController>();
  private webWaiters = new Map<string, number>();
  private recommendationControllers = new Map<string, AbortController>();
  private recommendationWaiters = new Map<string, number>();
  private progressListeners=new Map<string,Set<(value:ResearchResult)=>void>>();
  private latestProgress=new Map<string,ResearchResult>();
  private cleanupScheduled = false;
  constructor(ctx: DurableObjectState, env: RecommendationEnv) {
    super(ctx, env);
    ctx.storage.sql.exec(
      "CREATE TABLE IF NOT EXISTS ask_cache (key TEXT PRIMARY KEY, value TEXT NOT NULL, expires INTEGER NOT NULL)",
    );
  }
  private read<T>(key: string): T | undefined {
    const row = this.ctx.storage.sql
      .exec<{
        value: string;
      }>(
        "SELECT value FROM ask_cache WHERE key=? AND expires>?",
        key,
        Date.now(),
      )
      .toArray()[0];
    return row ? JSON.parse(row.value) : undefined;
  }
  private put(key: string, value: unknown, ttl: number) {
    this.ctx.storage.sql.exec(
      "INSERT OR REPLACE INTO ask_cache VALUES (?,?,?)",
      key,
      JSON.stringify(value),
      Date.now() + ttl,
    );
    this.ctx.storage.sql.exec(
      "DELETE FROM ask_cache WHERE expires<?",
      Date.now(),
    );
    this.ctx.storage.sql.exec(
      "DELETE FROM ask_cache WHERE key NOT LIKE 'quota:%' AND key NOT LIKE 'daily:%' AND key NOT IN (SELECT key FROM ask_cache ORDER BY expires DESC LIMIT 512)",
    );
    if (!this.cleanupScheduled) {
      this.cleanupScheduled = true;
      this.ctx.waitUntil(this.ctx.storage.setAlarm(Date.now() + DAY));
    }
  }
  async alarm() {
    this.ctx.storage.sql.exec(
      "DELETE FROM ask_cache WHERE expires<=?",
      Date.now(),
    );
    const refreshAt=this.read<number>('daily:refreshAt');
    if(refreshAt && refreshAt<=Date.now()) {
      this.ctx.storage.sql.exec("DELETE FROM ask_cache WHERE key='daily:refreshAt'");
      await this.recoverQuotaCircuit();
      const blocked=this.read<boolean>('quota:provider-blocked:'+new Date().toISOString().slice(0,10))||this.researchBudget().limited;
      const key='daily:bootstrap:'+new Date().toISOString().slice(0,10);
      const attempts=this.read<number>(key)||0;
      if(blocked)this.put('daily:refreshAt',this.quotaRetryAt(),2*DAY);
      else if(attempts<3) {
        this.put(key,attempts+1,2*DAY);
        try { await this.refreshDaily(); }
        catch(error) {
          const quota=['AI_QUOTA','RESEARCH_QUOTA'].includes(researchFailure(error)?.code||'');
          if(quota || attempts<2)this.put('daily:refreshAt',quota?this.quotaRetryAt():Date.now()+300000,2*DAY);
          console.warn(JSON.stringify({event:'ask_bootstrap_retained',code:researchFailure(error)?.code||'RESEARCH_UNAVAILABLE'}));
        }
      }
    }
    const next = this.ctx.storage.sql
      .exec<{ at: number | null }>("SELECT MIN(expires) AS at FROM ask_cache")
      .one().at;
    const pending=this.read<number>('daily:refreshAt');
    if (next || pending)
      await this.ctx.storage.setAlarm(Math.max(Date.now()+1000,Math.min(next||Infinity,pending||Infinity)));
    else this.cleanupScheduled = false;
  }
  private researchBudget() {
    const date=new Date().toISOString(),day=date.slice(0,10),month=date.slice(0,7);
    return researchBudgetState({aiDay:this.read<number>('quota:ai:'+day)||0,aiMonth:this.read<number>('quota:ai:'+month)||0,searchDay:this.read<number>('quota:search:'+day)||0,searchMonth:this.read<number>('quota:search:'+month)||0,neurons:this.read<number>('quota:neurons:'+day)||0});
  }
  private reserve(kind: "search" | "ai", count = 1) {
    const now = new Date(),
      month = now.toISOString().slice(0, 7),
      day = now.toISOString().slice(0, 10);
    const limits = kind === "search" ? [40, 800] : [96, 2400];
    const keys = [`quota:${kind}:${day}`, `quota:${kind}:${month}`];
    const values = keys.map((k) => this.read<number>(k) || 0);
    if (values.some((n, i) => n + count > limits[i]))
      throw new ServiceError(
        "RESEARCH_QUOTA",
        "Research limit reached",
        429,
        true,
      );
    keys.forEach((k, i) => this.put(k, values[i] + count, 40 * DAY));
  }
  private async single<T>(key: string, fn: () => Promise<T>): Promise<T> {
    const existing = this.flights.get(key);
    if (existing) return existing as Promise<T>;
    if (this.flights.size >= 4)
      throw new ServiceError("RESEARCH_BUSY", "Research is busy", 429, true);
    const task = fn();
    this.flights.set(key, task);
    try {
      return await task;
    } finally {
      this.flights.delete(key);
    }
  }
  async reserveExternalSearch() {
    this.reserve("search");
  }
  /** A quota rejection is a circuit breaker, not proof of a full-day outage.
   * One tiny same-model probe per hour can reopen it. Only its availability
   * flag is removed; all real daily/monthly/neuron counters remain intact. */
  private async recoverQuotaCircuit() {
    return this.single('quota-recovery',async()=>{
      const day=new Date().toISOString().slice(0,10),key='quota:provider-blocked:'+day;
      if(this.read<boolean>(key)){
        this.ctx.storage.sql.exec('DELETE FROM ask_cache WHERE key IN (?,?)',key,key+':retryAt');
      }
    });
  }
  async cancel(owner: string, id: string) {
    this.controllers.get(owner + ":" + id)?.abort();
  }
  async web(
    input: z.infer<typeof WebResearchSchema>,
    signal?: AbortSignal,
    reusable = false,
  ): Promise<Research> {
    const key = "web-v2:" + (await digest({ ...input, reusable })),
      cached = this.read<Research>(key);
    if (cached) return { ...cached, cached: true, credits: 0 };
    const shared = this.webControllers.get(key) || new AbortController();
    this.webControllers.set(key, shared);
    this.webWaiters.set(key, (this.webWaiters.get(key) || 0) + 1);
    try {
      return await boundedInference(
        this.single(key, async () => {
          if (!this.env.TAVILY_API_KEY)
            throw new ServiceError(
              "SEARCH_UNAVAILABLE",
              "Web research unavailable",
              503,
              true,
            );
          remaining(shared.signal);
          this.reserve("search");
          const response = await fetch("https://api.tavily.com/search", {
            method: "POST",
            headers: {
              Authorization: "Bearer " + this.env.TAVILY_API_KEY,
              "content-type": "application/json",
            },
            signal: AbortSignal.any([
              shared.signal,
              AbortSignal.timeout(10000),
            ]),
            body: JSON.stringify({
              query: input.query,
              search_depth: "basic",
              auto_parameters: false,
              max_results: reusable ? 20 : 8,
              ...(reusable
                ? {
                    include_domains: ["en.wikipedia.org", "www.tvmaze.com"],
                    include_domains_mode: "restrict",
                  }
                : {}),
              include_raw_content: false,
              include_answer: "basic",
              include_usage: true,
              ...(input.recent ? { time_range: "year", include_published_date: true } : {}),
            }),
          });
          if (!response.ok)
            throw new ServiceError(
              response.status === 429 ? "RESEARCH_QUOTA" : "SEARCH_UNAVAILABLE",
              "Web research unavailable",
              response.status === 429 ? 429 : 503,
              true,
            );
          const body = (await boundedJson(response, 128000)) as {
            answer?:string;
            results?: Array<Record<string, unknown>>;
            usage?: { credits?: number };
          };
          const evidence = (body.results || [])
            .flatMap((r) => {
              const url = safeResearchUrl(String(r.url || "")),
                text = clean(r.content, 1600),
                title = clean(r.title, 180);
              return url && text && title
                ? [
                    {
                      url,
                      title,
                      text,
                      published: clean(r.published_date, 40) || undefined,
                      attribution:
                        "Source excerpt via Tavily; original publisher retains rights. Factual research only.",
                    },
                  ]
                : [];
            })
            .slice(0, reusable ? 20 : 8);
          if (!evidence.length)
            throw new ServiceError(
              "NO_RESEARCH",
              "No reliable research found",
              422,
              true,
            );
          const result = {
            evidence,
            answer:clean(body.answer,6000),
            cached: false,
            credits: body.usage?.credits ?? 1,
            retrievedAt: Date.now(),
          };
          this.put(
            key,
            result,
            input.recent ? 3_600_000 : reusable ? 7 * DAY : DAY,
          );
          return result;
        }),
        signal || AbortSignal.timeout(12000),
        12000,
      );
    } finally {
      const count = (this.webWaiters.get(key) || 1) - 1;
      if (count <= 0) {
        shared.abort();
        this.webWaiters.delete(key);
        if (this.webControllers.get(key) === shared)
          this.webControllers.delete(key);
      } else this.webWaiters.set(key, count);
    }
  }
  async research(
    owner: string,
    id: string,
    input: z.infer<typeof WebResearchSchema>,
  ) {
    const controller = new AbortController();
    this.controllers.set(owner + ":" + id, controller);
    try {
      return await this.web(input, controller.signal);
    } catch (error) {
      throw wireFailure(error);
    } finally {
      this.controllers.delete(owner + ":" + id);
    }
  }
  private async genreMap(type: MediaType, deadline: number): Promise<Map<number, string>> {
    const key = `genres-v1:${type}`;
    const cached = this.read<Array<[number, string]>>(key);
    if (cached?.length) return new Map(cached);
    const tmdb = new TmdbClient(this.env, 2, AbortSignal.timeout(Math.max(1, Math.min(3500, deadline - Date.now()))));
    const list = await tmdb.genres(type).catch(() => ({ genres: [] }));
    const entries: Array<[number, string]> = list.genres.map((g) => [g.id, g.name]);
    if (entries.length) this.put(key, entries, 7 * DAY);
    return new Map(entries);
  }
  async identity(
    type: MediaType,
    title: string,
    year: number,
    id?: number,
    deadline = Date.now() + 7000,
    fastMode = false,
  ): Promise<ResearchMedia | null> {
    const key = "identity-v4:" + (await digest([type, title, year, id])),
      cached = this.read<ResearchMedia>(key);
    if (cached) return cached;
    const fastKey = fastMode && !id ? "identity-fast-v1:" + (await digest([type, title, year])) : undefined;
    const fastCached = fastKey ? this.read<ResearchMedia>(fastKey) : undefined;
    if (fastCached) return fastCached;
    const tmdb = new TmdbClient(
      this.env,
      5,
      AbortSignal.timeout(Math.max(1, Math.min(7000, deadline - Date.now()))),
    );
    let item;
    if (id) item = await tmdb.researchDetails(type, id);
    else {
      const page = await tmdb.searchTitle(type, title);
      item = page.results.filter(
        (v) =>
          [v.title, v.name, v.original_title, v.original_name].some(
            (t) => t && normalize(t) === normalize(title),
          ) &&
          (!year || Math.abs(Number((v.release_date || v.first_air_date || "").slice(0, 4))-year)<=1),
      ).sort((a,b)=>Number((b.release_date||b.first_air_date||'').slice(0,4)===String(year))-Number((a.release_date||a.first_air_date||'').slice(0,4)===String(year))||(b.vote_count||0)-(a.vote_count||0))[0];
    }
    if (!item) return null;
    if (fastMode && !id && item.poster_path) {
      const genres = await this.genreMap(type, deadline);
      const c = toCandidate(item, type, genres);
      if (c) {
        const fastValue: ResearchMedia = {
          tmdbId: c.tmdbId,
          mediaType: type,
          title: c.title,
          originalTitle: c.originalTitle,
          posterPath: c.posterPath,
          backdropPath: c.backdropPath,
          releaseDate: c.releaseDate,
          genres: c.genres,
          runtimeMinutes: c.runtimeMinutes,
          originalLanguage: c.originalLanguage,
          originCountries: c.originCountries,
          tmdbRating: c.tmdbRating,
          tmdbVoteCount: c.tmdbVoteCount,
          status: c.status,
          matchLevel: "Relevant",
          finalScore: 0,
          matchReasons: [],
          retrievalSources: [],
        };
        if (fastKey) this.put(fastKey, fastValue, 7 * DAY);
        return fastValue;
      }
    }
    const d = (id ? item : await tmdb.researchDetails(type, item.id)) as TmdbDetails,
      c = toCandidate(item, type, new Map());
    if (!c) return null;
    mergeDetails(c, d);
    if(!c.posterPath&&Date.now()+500<deadline) {
      const images=await tmdb.researchPosters(type,c.tmdbId).catch(()=>null);
      c.posterPath=images?.posters?.filter(p=>/^\/[A-Za-z0-9._-]+\.(?:jpg|png|webp)$/i.test(p.file_path))
        .sort((a,b)=>Number(b.iso_639_1==='en')-Number(a.iso_639_1==='en')||(b.vote_average||0)-(a.vote_average||0))[0]?.file_path;
    }
    // TMDB titles, IDs and structured facts validate identity. Its editorial prose
    // is deliberately excluded from all model inputs and research caches.
    const result: RecommendationResult = {
      tmdbId: c.tmdbId,
      mediaType: type,
      title: c.title,
      originalTitle: c.originalTitle,
      posterPath: c.posterPath,
      backdropPath: c.backdropPath,
      releaseDate: c.releaseDate,
      genres: c.genres,
      runtimeMinutes: c.runtimeMinutes,
      originalLanguage: c.originalLanguage,
      originCountries: c.originCountries,
      tmdbRating: c.tmdbRating,
      tmdbVoteCount: c.tmdbVoteCount,
      status: c.status,
      matchLevel: "Relevant",
      finalScore: 0,
      matchReasons: [],
      retrievalSources: [],
    };
    const value = {
      ...result,
      imdbId: d.imdb_id || d.external_ids?.imdb_id || undefined,
      productionCompanyIds: c.productionCompanyIds,
      collectionId: c.collectionId,
    };
    this.put(key, value, 7 * DAY);
    return value;
  }
  async anchorContext(type:MediaType,id:number) {
    const key=`anchor-context-v3:${type}:${id}`,cached=this.read<ResearchAnchor>(key);
    if(cached)return cached;
    const d=await new TmdbClient(this.env,3,AbortSignal.timeout(2500)).researchAnchor(type,id);
    const value={tmdbId:id,mediaType:type,title:d.title||d.name,originalTitle:d.original_title||d.original_name,
      year:(d.release_date||d.first_air_date||'').slice(0,4),genres:d.genres?.map(v=>v.name),
      countries:d.origin_country,language:d.original_language,
      creators:type==='tv'?d.created_by?.map(v=>v.name):d.credits?.crew?.filter(v=>v.job==='Director').map(v=>v.name),
      creatorIds:type==='tv'?d.created_by?.map(v=>v.id):d.credits?.crew?.filter(v=>v.job==='Director').map(v=>v.id),
      genreIds:d.genres?.map(v=>v.id),
      related:d.recommendations?.results?.slice(0,20).map(v=>({id:v.id,title:v.title||v.name||'',year:Number((v.release_date||v.first_air_date||'').slice(0,4)),genreIds:v.genre_ids})),
      keywords:(d.keywords?.keywords||d.keywords?.results)?.slice(0,12).map(v=>v.name)};
    this.put(key,value,7*DAY);return value;
  }
  /** Structured creative relationships run beside the single Tavily/Gemini
   * selection. They preserve close matches during a generation outage. */
  async relatedPicks(type:MediaType,id:number):Promise<RelatedPick[]> {
    const key=`similar-related-v3:${type}:${id}`,cached=this.read<RelatedPick[]>(key);if(cached)return cached;
    const anchor=await this.anchorContext(type,id),today=new Date().toISOString().slice(0,10);
    const tmdb=new TmdbClient(this.env,6,AbortSignal.timeout(6000));
    const creativeAnchors=[anchor];
    let edition=anchor.related?.find(v=>v.id!==id&&normalize(v.title)===normalize(anchor.title||''));
    // Older same-name TV editions with a shared informative genre are useful
    // creative context even when the community list omits the original.
    if(!edition&&type==='tv'&&anchor.title){
      const page=await tmdb.searchTitle(type,anchor.title).catch(()=>null);
      const other=page?.results.filter(v=>v.id!==id&&!v.adult&&(v.vote_count||0)>=10&&normalize(v.name||v.title||'')===normalize(anchor.title||'')&&Number(v.first_air_date?.slice(0,4))<=Number(anchor.year)&&v.genre_ids?.some(g=>g!==18&&anchor.genreIds?.includes(g)))
        .sort((a,b)=>(b.vote_count||0)-(a.vote_count||0))[0];
      if(other)edition={id:other.id,title:other.name||other.title||'',year:Number(other.first_air_date?.slice(0,4)),genreIds:other.genre_ids};
    }
    if(edition){const original=await this.anchorContext(type,edition.id).catch(()=>null);if(original)creativeAnchors.push(original);}
    const creators=[0,1].flatMap(index=>creativeAnchors.flatMap(a=>a.creatorIds?.[index]?[{id:a.creatorIds[index],name:a.creators?.[index]}]:[])).filter((v,i,a)=>a.findIndex(other=>other.id===v.id)===i).slice(0,2);
    const credits=(await Promise.all(creators.map(async(person)=>{
      const rows=await tmdb.personCombinedCredits(person.id).catch(()=>({crew:[]}));
      return (rows.crew||[]).filter(v=>v.media_type===type&&/^(?:Creator|Director|Writer|Screenplay|Novel|Story|Original Series Creator|Executive Producer)$/i.test(v.job||''))
        .map(v=>({...v,creator:person.name}));
    }))).flat().filter(v=>v.id!==id&&!v.adult&&(v.vote_count||0)>=10&&(v.release_date||v.first_air_date||'')<=today&&!!(v.release_date||v.first_air_date)&&(!anchor.genreIds?.length||v.genre_ids?.some(g=>anchor.genreIds!.includes(g))));
    const score=(v:typeof credits[number])=>(v.genre_ids||[]).filter(g=>g!==18&&anchor.genreIds?.includes(g)).length*100+(v.job==='Creator'?10:0)+Math.log10((v.vote_count||0)+1);
    const creative=credits.sort((a,b)=>score(b)-score(a)).slice(0,4).map(v=>({id:v.id,title:v.title||v.name||'',year:Number((v.release_date||v.first_air_date||'').slice(0,4)),sharedCreator:true,why:v.creator?'Creative connection: '+v.creator:undefined}));
    const related=[...creative,...(edition?[edition]:[]),...(anchor.related||[]).filter(v=>v.id!==id&&v.year>1870&&v.year<=Number(today.slice(0,4)))].filter(v=>v.title&&v.id>0).filter((v,i,a)=>a.findIndex(other=>other.id===v.id)===i).slice(0,16);
    this.put(key,related,related.length?7*DAY:30000);return related;
  }
  async resolveBatch(
    type: MediaType,
    items: Array<{ title: string; year: number; id?:number }>,
    deadline: number,
    fastMode = false,
  ): Promise<Array<ResearchMedia | null>> {
    if (items.length > 40) throw new Error("REQUEST_LIMIT");
    return lanes(items, 12, async (p) => {
      const shard = await digest([type, p.title, p.year]);
      return this.env.ASK_RESEARCH.getByName("identity:" + shard)
        .identity(type, p.title, p.year, p.id, deadline, fastMode)
        .catch(() => null);
    });
  }
  async tmdbFallback(
    type: MediaType,
    query: string,
    rawFilters: unknown,
    excludedIds: number[],
    excludedTitles: string[],
    limit: number,
  ): Promise<RecommendationResult[]> {
    const plan = catalogueDiscoveryPlan(query);
    if (!plan) return [];
    try {
      const deadline = Date.now() + 5_000;
      const filters = researchFilters(type, planFilters(rawFilters), RecommendationFiltersSchema.parse({}), query);
      if (plan.language && filters.originalLanguage && filters.originalLanguage !== plan.language) return [];
      filters.originalLanguage ??= plan.language;
      const tmdb = new TmdbClient(this.env, 32, AbortSignal.timeout(5_000));
      const genres = await this.genreMap(type, deadline);
      if (!genres.size) return [];
      const genreIdByName = new Map([...genres.entries()].map(([id, name]) => [normalize(name), id]));
      filters.includedGenres = [...new Set([...filters.includedGenres, ...plan.genres.map(genre =>
        type === 'tv' && genre === 'Science Fiction' ? 'Sci-Fi & Fantasy' : genre)])];
      const includeIds = filters.includedGenres.map((g) => genreIdByName.get(normalize(g))).filter((v): v is number => !!v);
      const excludeIds = filters.excludedGenres.map((g) => genreIdByName.get(normalize(g))).filter((v): v is number => !!v);
      const today = new Date().toISOString().slice(0, 10);
      const currentYear = Number(today.slice(0, 4));
      const maxDate = filters.maximumYear
        ? (`${filters.maximumYear}-12-31` < today ? `${filters.maximumYear}-12-31` : today)
        : today;
      const isCurrentYearNarrow = Boolean(
        (filters.minimumYear && filters.minimumYear >= currentYear) ||
        (filters.minimumYear && filters.maximumYear && filters.maximumYear - filters.minimumYear === 0 && filters.minimumYear >= currentYear - 1),
      );
      const moodParams = plan.category ? discoveryParams(plan.category, type, 1, today, true) : {};
      const params: Record<string, string | number | boolean | undefined> = {
        ...moodParams,
        page: 1,
        sort_by: filters.minimumTmdbRating && filters.minimumTmdbRating >= 7.5 ? "vote_average.desc" : "popularity.desc",
        "vote_count.gte": plan.hiddenGems ? 40 : isCurrentYearNarrow ? 15 : 80,
        "vote_count.lte": plan.hiddenGems ? 800 : undefined,
        "vote_average.gte": filters.minimumTmdbRating ?? (plan.hiddenGems ? 7 : isCurrentYearNarrow ? 5.5 : 6.4),
        ...(includeIds.length ? { with_genres: includeIds.join(",") } : {}),
        ...(excludeIds.length ? { without_genres: [moodParams.without_genres, ...excludeIds].filter(Boolean).join(",") } : {}),
        "with_runtime.gte": filters.minimumRuntimeMinutes,
        "with_runtime.lte": filters.maximumRuntimeMinutes,
        ...(filters.originalLanguage ? { with_original_language: filters.originalLanguage } : {}),
        ...(filters.originCountries.length ? { with_origin_country: filters.originCountries.join("|") } : {}),
        ...(type === "tv"
          ? {
              ...(filters.minimumYear ? { "first_air_date.gte": `${filters.minimumYear}-01-01` } : {}),
              "first_air_date.lte": maxDate,
            }
          : {
              ...(filters.minimumYear ? { "primary_release_date.gte": `${filters.minimumYear}-01-01` } : {}),
              "primary_release_date.lte": maxDate,
            }),
      };
      const pages = await Promise.allSettled([tmdb.discover(type, params), tmdb.discover(type, {...params, page: 2})]);
      let rawItems = pages.flatMap(page => page.status === 'fulfilled' ? page.value.results : []);
      if (isCurrentYearNarrow && rawItems.length < limit) {
        const relaxed = await tmdb.discover(type, { ...params, page: 1, "vote_count.gte": 5, "vote_average.gte": filters.minimumTmdbRating ?? 0 }).catch(() => ({ results: [] }));
        rawItems = [...rawItems, ...relaxed.results];
      }
      const titleKey = (v: string) => v.toLowerCase().replace(/[^\p{L}\p{N}]/gu, "");
      const blockedIds = new Set(excludedIds);
      const blockedTitles = new Set(excludedTitles.map(titleKey));
      const seen = new Set<number>();
      const candidates = rawItems.flatMap(item => {
        if (item.adult || !item.poster_path || blockedIds.has(item.id) || seen.has(item.id)) return [];
        if (plan.category && !validDiscoveryItem(item, type, plan.category, today)) return [];
        if (plan.hiddenGems && ((item.vote_count ?? 0) < 40 || (item.vote_count ?? 0) > 800 || (item.vote_average ?? 0) < 7)) return [];
        const c = toCandidate(item, type, genres);
        if (!c?.releaseDate || blockedTitles.has(titleKey(c.title))) return [];
        seen.add(item.id);
        return [c];
      });
      const needsDetails = Boolean(filters.minimumRuntimeMinutes || filters.maximumRuntimeMinutes || filters.seriesStatus ||
        filters.productionCompanyIds.length || type === 'movie' && filters.originCountries.length);
      const results: RecommendationResult[] = [];
      for (let at = 0; at < candidates.length && results.length < limit; at += 6) {
        if (Date.now() >= deadline || needsDetails && tmdb.callsRemaining <= 0) break;
        const batch = await Promise.all(candidates.slice(at, at + 6).map(async c => {
          if (needsDetails) {
            const detail = await tmdb.researchDetails(type, c.tmdbId).catch(() => null);
            if (!detail) return null;
            mergeDetails(c, detail);
          }
          if (!passesHardFilters(c, filters)) return null;
          return {
            tmdbId: c.tmdbId,
            mediaType: type,
            title: c.title,
            originalTitle: c.originalTitle,
            posterPath: c.posterPath,
            backdropPath: c.backdropPath,
            releaseDate: c.releaseDate,
            runtimeMinutes: c.runtimeMinutes,
            status: c.status,
            genres: c.genres,
            originalLanguage: c.originalLanguage,
            originCountries: c.originCountries,
            tmdbRating: c.tmdbRating,
            tmdbVoteCount: c.tmdbVoteCount,
            matchLevel: "Relevant" as const,
            finalScore: 0,
            matchReasons: [],
            retrievalSources: [`https://www.themoviedb.org/${type}/${c.tmdbId}`],
          };
        }));
        results.push(...batch.filter(row => row !== null));
      }
      return results.slice(0, Math.max(1, Math.min(24, limit)));
    } catch {
      return [];
    }
  }
  async evidenceBatch(
    items: Array<{ title: string; year: number; imdbId?: string }>,
    deadline: number,
  ): Promise<Array<{ title: string; finding: WebFinding }>> {
    if (items.length > 40) throw new Error("REQUEST_LIMIT");
    const key = "evidence-v4:" + (await digest(items)),
      cached = this.read<Array<{ title: string; finding: WebFinding }>>(key);
    if (cached) return cached;
    const facts = await candidateEvidence(
      items,
      AbortSignal.timeout(Math.max(1, Math.min(16000, deadline - Date.now()))),
    );
    const values = [...facts].map(([title, finding]) => ({ title, finding }));
    this.put(
      key,
      values,
      values.length >= Math.ceil(items.length * 0.8) ? 7 * DAY : 60000,
    );
    return values;
  }
  private async recommendationPage(owner:string,raw:unknown,onProgress?:(value:ResearchResult)=>void,signal?:AbortSignal):Promise<ResearchResult> {
    const request=AskRequestSchema.parse(raw);
    const fingerprint=await digest({...generationIdentity(request),library:undefined});
    const sessionId=await digest(usesGemini4Live(request)
      ? ['ask-page-4live',owner,request.requestId,fingerprint]
      : ['ask-page-v1',owner,request.requestId]);
    let seen:number[]=[],offset=0;
    if(request.cursor){
      const cursor=await parseCursor(this.env.CURSOR_SIGNING_SECRET,request.cursor);
      if(cursor.sessionId!==sessionId||cursor.requestId!==request.requestId||cursor.fingerprint!==fingerprint)
        throw new ServiceError('INVALID_CURSOR','Cursor does not match search',400,false);
      offset=cursor.offset;
      const state=this.read<{seen:number[]}>('page:'+sessionId+':'+offset);
      if(!state)throw new ServiceError('SESSION_EXPIRED','Search expired',410,false);
      seen=state.seen;
    }
    const pageKey='page-result:'+sessionId+':'+offset;
    const cached=this.read<ResearchResult>(pageKey);if(cached)return cached;
    // A retried cursor is the same immutable page, including its order.
    return this.single(pageKey,async()=>{
      const result=await this.recommendInternal(owner,{...request,cursor:undefined,
        filters:{...request.filters,excludedTmdbIds:[...new Set([...request.filters.excludedTmdbIds,...seen])] }},onProgress,signal);
      const results=result.results.filter(v=>!seen.includes(v.tmdbId));
      const all=[...new Set([...seen,...results.map(v=>v.tmdbId)])];
      const hasMore=results.length>0&&all.length<144;
      const nextOffset=offset+results.length;
      if(hasMore)this.put('page:'+sessionId+':'+nextOffset,{seen:all},30*60000);
      const nextCursor=hasMore?await createCursor(this.env.CURSOR_SIGNING_SECRET,{v:1,sessionId,requestId:request.requestId,fingerprint,offset:nextOffset}):null;
      const page={...result,results,totalResults:all.length,hasMore,nextCursor};
      if (results.length) this.put(pageKey,page,30*60000);
      return page;
    });
  }
  async recommend(owner:string,raw:unknown):Promise<ResearchResult>{return this.recommendationPage(owner,raw);}
  async recommendHydrogen(owner:string,raw:unknown,stream:boolean):Promise<ResearchResult|ReadableStream<Uint8Array>> {
    const request=AskRequestSchema.parse(raw);
    request.aiModel='gemini-4-live';
    delete request.candidateHints;
    return stream?this.recommendStream(owner,request):this.recommendationPage(owner,request);
  }
  async recommendStream(owner:string,raw:unknown):Promise<ReadableStream<Uint8Array>> {
    const request=AskRequestSchema.parse(raw),abort=new AbortController(),encoder=new TextEncoder();
    let controller:ReadableByteStreamController,pending:Uint8Array|undefined,done=false,closed=false,revision=0;
    const flush=()=>{if(closed)return;if(pending&&(controller.desiredSize??0)>0){const next=pending;pending=undefined;controller.enqueue(next);}if(done&&!pending&&!closed){closed=true;controller.close();}};
    const send=(value:Record<string,unknown>)=>{if(closed)return;pending=encoder.encode(JSON.stringify({requestId:request.requestId,revision:++revision,...value})+'\n');flush();};
    return new ReadableStream({
      type:'bytes',
      start:c=>{
        controller=c;
        send({type:'progress',inProgress:true});
        this.ctx.waitUntil(this.recommendationPage(owner,request,value=>send({type:'results',...value,inProgress:true}),abort.signal)
          .then(value=>send({type:'results',...value,inProgress:false}))
          .catch(error=>send({type:'error',inProgress:false,error:{code:researchFailure(error)?.code||'RESEARCH_UNAVAILABLE',message:'Research unavailable'}}))
          .finally(()=>{done=true;flush();}));
      },
      pull:()=>flush(),
      cancel:()=>{closed=true;pending=undefined;abort.abort();},
    },{highWaterMark:1});
  }
  private retainedResults(key:string):ResearchResult|undefined {
    const row=this.ctx.storage.sql.exec<{value:string;expires:number}>('SELECT value,expires FROM ask_cache WHERE key=?',key).toArray()[0];
    if(!row)return;
    const value=JSON.parse(row.value) as ResearchResult&{cachedAt?:number};
    const created=value.cachedAt??row.expires-(value.results?.length>=20?DAY:120000);
    if(value.results?.length&&Date.now()-created>=0&&Date.now()-created<DAY)return value;
  }
  private async recommendInternal(owner: string, raw: unknown,onProgress?:(value:ResearchResult)=>void,externalSignal?:AbortSignal):Promise<ResearchResult> {
    const request = AskRequestSchema.parse(raw),
      controller = new AbortController(),
      job = owner + ":" + request.requestId;
    const key = await digest(generationIdentity(request));
    const shared =
      this.recommendationControllers.get(key) || new AbortController();
    this.recommendationControllers.set(key, shared);
    this.recommendationWaiters.set(
      key,
      (this.recommendationWaiters.get(key) || 0) + 1,
    );
    this.controllers.set(job, controller);
    const progressKey=ASK_RESULT_CACHE_PREFIX+key;
    if(onProgress){const listeners=this.progressListeners.get(progressKey)||new Set();listeners.add(onProgress);this.progressListeners.set(progressKey,listeners);const latest=this.latestProgress.get(progressKey);if(latest)onProgress(latest);}
    try {
      if(externalSignal)remaining(externalSignal);
      return await boundedInference(
        this.build(
          request,
          AbortSignal.any([shared.signal, AbortSignal.timeout(40000)]),
          owner === "scheduled",
        ),
        externalSignal?AbortSignal.any([controller.signal,externalSignal]):controller.signal,
        41000,
      );
    } catch (error) {
      const partial=this.latestProgress.get(progressKey);
      if(partial?.results.length&&!controller.signal.aborted&&!externalSignal?.aborted){
        const retained={...partial,inProgress:false,incomplete:true,cachedAt:Date.now()};
        this.put(progressKey,retained,DAY);return retained;
      }
      console.warn(
        "ask_pipeline_failed",
        error instanceof Error
          ? error.name + ": " + error.message.slice(0, 180)
          : "unknown",
      );
      throw wireFailure(error);
    } finally {
      if(onProgress){this.progressListeners.get(progressKey)?.delete(onProgress);if(!this.progressListeners.get(progressKey)?.size)this.progressListeners.delete(progressKey);}
      this.controllers.delete(job);
      const count = (this.recommendationWaiters.get(key) || 1) - 1;
      if (count <= 0) {
        this.latestProgress.delete(progressKey);
        shared.abort();
        this.recommendationWaiters.delete(key);
        if (this.recommendationControllers.get(key) === shared)
          this.recommendationControllers.delete(key);
      } else this.recommendationWaiters.set(key, count);
    }
  }
  private async build(request: AskRequest, signal: AbortSignal, _editorial=false):Promise<ResearchResult> {
    const started=Date.now();
    const key=ASK_RESULT_CACHE_PREFIX+await digest(generationIdentity(request));
    const cached=this.read<ResearchResult>(key);
    if(cached?.results.length)return {...cached,cached:true};
    return this.single(key,async()=>{
      const usage:Usage={elapsedMs:0,tavilyCredits:0,researchCached:false,gptCalls:0,geminiCalls:0,clefCalls:0,generated:0,verified:0,accepted:0,neurons:0,pipeline:'tavily-gemini-tmdb'};
      const anchors=request.anchors||(request.anchor?[request.anchor]:[]);
      const anchorPromise=Promise.all(anchors.map(a=>this.env.ASK_RESEARCH.getByName(`anchor:${a.mediaType}:${a.tmdbId}`).anchorContext(a.mediaType,a.tmdbId).catch(()=>({...a,year:'',creators:[] as string[],originalTitle:a.title}))));
      const query=[request.previousQuery,request.query,request.refinementQuery].filter(Boolean).join('\n');
      const effectiveFilters=researchFilters(request.mediaType,request.filters,RecommendationFiltersSchema.parse({}),query);
      const excluded=new Set([...request.library.filter(v=>v.type===request.mediaType&&(v.kind==='dislike'||request.mode!=='similar'&&v.kind!=='saved')).map(v=>v.id),...anchors.filter(a=>a.mediaType===request.mediaType).map(a=>a.tmdbId)]);
      const cataloguePlan = catalogueDiscoveryPlan(query);
      const catalogue = request.mode === 'describe' && !anchors.length && !request.candidateHints?.length && cataloguePlan &&
        (cataloguePlan.category || cataloguePlan.hiddenGems || cataloguePlan.language || cataloguePlan.genres.length ||
          effectiveFilters.maximumRuntimeMinutes || effectiveFilters.minimumYear || effectiveFilters.maximumYear)
        ? this.tmdbFallback(request.mediaType, query, effectiveFilters, [...excluded], effectiveFilters.excludedTitles, request.pageSize)
        : undefined;
      if (catalogue) {
        const results = await boundedInference(catalogue, signal, 3600).catch(() => []);
        if (results.length) {
          const elapsedMs = Date.now() - started;
          const value: ResearchResult = { results, cached: false, metrics: {
            ...usage, pipeline: 'tmdb-catalogue', elapsedMs, firstResultsMs: elapsedMs, geminiCalls: 0,
            verified: results.length, accepted: results.length,
          } };
          this.put(key, value, 300_000);
          return value;
        }
      }
      const relatedPromise=request.mode==='similar'?Promise.all(anchors.map(async a=>{
        try{return await this.env.ASK_RESEARCH.getByName(`anchor:${a.mediaType}:${a.tmdbId}`).relatedPicks(a.mediaType,a.tmdbId);}catch{return [] as RelatedPick[];}
      })).then(rows=>rows.flat().sort((a,b)=>Number(!!b.sharedCreator)-Number(!!a.sharedCreator)).slice(0,16)):Promise.resolve([] as RelatedPick[]);
      const tastePromise=Promise.all(researchTaste(request.library).filter(v=>v.kind==='favorite').slice(0,4).map(v=>this.env.ASK_RESEARCH.getByName('taste:'+v.type+':'+v.id).identity(v.type,'',0,v.id,started+4000).catch(()=>null)));
      const today = new Date().toISOString().slice(0, 10);
      const currentYear = Number(today.slice(0, 4));
      const recentRequested=(effectiveFilters.minimumYear??0)>=currentYear-1||/\b(?:recent|latest|new|current|this year|2025|2026)\b|حديث|جديد|aktuell/i.test(query);
      const needsWebGrounding=recentRequested||request.mode==='similar'||Boolean(request.candidateHints?.length)||/\b(?:award|oscar|cannes|sundance|emmy|box office|true story|based on)\b/i.test(query);
      const tmdbYearSeedPromise=(recentRequested&&!request.candidateHints?.length)?(async()=>{
        try{
          const minY=effectiveFilters.minimumYear??(currentYear-1);
          const maxY=effectiveFilters.maximumYear??currentYear;
          const maxSeedDate=`${maxY}-12-31`<today?`${maxY}-12-31`:today;
          const tmdb=new TmdbClient(this.env,4,AbortSignal.any([signal,AbortSignal.timeout(1800)]));
          const genreMap=await this.genreMap(request.mediaType,Date.now()+1800);
          const genreIdByName=new Map([...genreMap.entries()].map(([id,name])=>[normalize(name),id]));
          const incIds=effectiveFilters.includedGenres.map(g=>genreIdByName.get(normalize(g))).filter((v):v is number=>!!v);
          const res=await tmdb.discover(request.mediaType,{
            page:1,sort_by:'popularity.desc','vote_count.gte':minY>=currentYear?10:40,
            ...(incIds.length?{with_genres:incIds.join(',')}:{}),
            ...(effectiveFilters.originalLanguage?{with_original_language:effectiveFilters.originalLanguage}:{}),
            ...(request.mediaType==='tv'?{'first_air_date.gte':`${minY}-01-01`,'first_air_date.lte':maxSeedDate}:{'primary_release_date.gte':`${minY}-01-01`,'primary_release_date.lte':maxSeedDate}),
          });
          return res.results.filter(v=>!v.adult&&v.poster_path).slice(0,24).map(v=>({
            title:v.title||v.name||'',
            year:Number((v.release_date||v.first_air_date||'').slice(0,4)),
          })).filter(v=>v.title&&v.year>=minY&&v.year<=maxY);
        }catch{return [] as Array<{title:string;year:number}>;}
      })():Promise.resolve([] as Array<{title:string;year:number}>);
      const boundedTaste=boundedInference(tastePromise,signal,300).catch(()=>[]);
      const boundedRelated=boundedInference(relatedPromise,signal,400).catch(()=>[] as RelatedPick[]);
      const canonicalAnchors=await boundedInference(anchorPromise,signal,450).catch(()=>anchors.map(a=>({...a,year:'',creators:[] as string[],originalTitle:a.title})));
      remaining(signal);
      let research:Research={evidence:[],cached:false,credits:0,retrievedAt:Date.now()};
      const webPromise=(needsWebGrounding&&this.env.TAVILY_API_KEY)?(async()=>{
        const searchQuery=[anchors.length?'Best '+(request.mediaType==='tv'?'TV series':'films')+' similar to '+canonicalAnchors.map(a=>'"'+a.title+'" '+a.year+(a.originalTitle!==a.title?' '+a.originalTitle:'')+' '+(a.creators||[]).join(' ')).join(' and '):query||'Excellent distinctive films and series',anchors.length?query:'',anchors.length?'same creator tone atmosphere strongest related recommendations with release years':request.mediaType==='tv'?'released TV series recommendations with release years':'released film recommendations titles and release years',!request.filters.minimumYear&&!request.filters.maximumYear?'best matches across decades, not upcoming releases':'',request.filters.includedGenres.join(' '),request.filters.minimumYear?'since '+request.filters.minimumYear:'',request.filters.maximumYear?'before '+request.filters.maximumYear:'',...request.filters.excludedTitles.slice(0,3).map(t=>'-"'+t+'"')].filter(Boolean).join(' ').slice(0,600);
        const searchSignal=AbortSignal.any([signal,AbortSignal.timeout(recentRequested?1600:800)]);
        try{return await this.web({query:searchQuery,recent:false},searchSignal);}
        catch(error){remaining(signal);console.warn(JSON.stringify({event:'ask_search_unavailable',code:researchFailure(error)?.code||'SEARCH_UNAVAILABLE'}));return research;}
      })():Promise.resolve(research);
      const [tasteRows,relatedRows,resolvedResearch,tmdbYearSeeds]=await Promise.all([boundedTaste,boundedRelated,webPromise,tmdbYearSeedPromise]);
      research=resolvedResearch;
      remaining(signal);
      const filmFindings=research.evidence.filter(e=>!/complaints|reportfraud|robocalls/i.test(e.url)&&/\b(?:films?|movies?|cinema|director|television|series|thriller|comedy|drama|sci.fi)\b|أفلام|فيلم|مسلسل|Filme/i.test(e.title+' '+e.text));
      if(!filmFindings.length)research.answer=undefined;
      research.evidence=filmFindings;
      usage.tavilyCredits=research.credits;usage.researchCached=research.cached;
      const favorites=tasteRows.flatMap(v=>v?[{title:v.title,year:v.releaseDate?.slice(0,4)}]:[]);
      usage.geminiCalls=1;
      const filters=effectiveFilters;
      const needsDetails=Boolean(filters.minimumRuntimeMinutes||filters.maximumRuntimeMinutes||filters.seriesStatus||filters.productionCompanyIds.length||(request.mediaType==='movie'&&filters.originCountries.length));
      const fastResolve=!needsDetails;
      // Similar is a comparison catalogue: watching/liking a strong match does
      // not make it dissimilar. Explicit dislikes and filters still exclude it.
      const matched=new Map<number,RecommendationResult>();
      const published:RecommendationResult[]=[];
      const reasons=new Map<number,string>();
      const snapshot=()=>published.slice(0,Math.min(24,request.pageSize));
      const lanes=Array.from({length:request.voiceFast?10:6},()=>Promise.resolve());
      const pending:Array<{pick:{title:string;year:number;id?:number;why?:string};index:number}>=[];
      let scheduled=false,batchNumber=0;
      const apply=(m:ResearchMedia|null,index:number)=>{
        if(!m||excluded.has(m.tmdbId))return;
        const c=toCandidate({id:m.tmdbId,...(request.mediaType==='tv'?{name:m.title,first_air_date:m.releaseDate}:{title:m.title,release_date:m.releaseDate})},request.mediaType,new Map());
        if(!c)return;Object.assign(c,m,{productionCompanyIds:m.productionCompanyIds||[]});
        if(!passesHardFilters(c,filters))return;
        remaining(signal);
        if(published.some(v=>v.tmdbId===m.tmdbId))return;
        const accepted={...m,finalScore:0,matchReasons:reasons.has(index)?[reasons.get(index)!]:[],retrievalSources:[...new Set([`https://www.themoviedb.org/${request.mediaType}/${m.tmdbId}`,...research.evidence.map(e=>e.url)])]};
        matched.set(index,accepted);published.push(accepted);
        usage.firstResultsMs??=Date.now()-started;
        const progress={results:snapshot(),metrics:{...usage,elapsedMs:Date.now()-started},inProgress:true};
        this.latestProgress.set(key,progress);this.progressListeners.get(key)?.forEach(listener=>listener(progress));
      };
      const flush=()=>{
        scheduled=false;
        if(request.voiceFast){
          while(pending.length){
            const item=pending.shift()!,lane=batchNumber++%lanes.length;
            lanes[lane]=lanes[lane].then(async()=>{
              remaining(signal);
              const shard=await digest([request.mediaType,item.pick.title,item.pick.year]);
              const row=await this.env.ASK_RESEARCH.getByName('identity:'+shard).identity(request.mediaType,item.pick.title,item.pick.year,item.pick.id,Math.min(started+38000,Date.now()+4500),fastResolve).catch(()=>null);
              apply(row,item.index);
            });
            void lanes[lane].catch(()=>{});
          }
          return;
        }
        while(pending.length){
          // The first ranked identities should not wait for a slow search in
          // the same batch. The remaining lookups still share resolver calls.
          const batch=pending.splice(0,batchNumber<3?1:4),lane=batchNumber++%lanes.length;
          lanes[lane]=lanes[lane].then(async()=>{
            remaining(signal);
            const shard=await digest(batch.map(v=>v.pick));
            const rows=await this.env.ASK_RESEARCH.getByName('fast-resolver:'+shard).resolveBatch(request.mediaType,batch.map(v=>v.pick),Math.min(started+38000,Date.now()+5000),fastResolve);
            rows.forEach((m,i)=>apply(m,batch[i].index));
          });
          void lanes[lane].catch(()=>{});
        }
      };
      const enqueue=(pick:{title:string;year:number;id?:number;why?:string},index:number)=>{
        if(pick.why)reasons.set(index,pick.why);
        pending.push({pick,index});if(!scheduled){scheduled=true;queueMicrotask(flush);}
      };
      let picks:Array<{title:string;year:number;why?:string}>=[];
      let streamedAny=false;
      try {
        if(request.candidateHints?.length){
          picks=request.candidateHints;
          usage.geminiCalls=0;
          usage.generationModel='gemini-4-live';
          usage.pipeline=research.evidence.length?'tavily-gemini-live-tmdb':'gemini-4-live-tmdb';
          picks.forEach(enqueue);
        } else {
          const input={query,mode:request.mode,mediaType:request.mediaType,anchors:canonicalAnchors,filters:effectiveFilters,
            currentDate:today,
            ...(tmdbYearSeeds.length?{catalogueCandidates:tmdbYearSeeds}:{}),
            favorites,count:Math.min(24,request.pageSize),searchAnswer:research.answer?.slice(0,900),
            sources:research.evidence.slice(0,4).map(e=>({title:e.title,text:e.text.slice(0,320)})),
            catalogueConnections:relatedRows.slice(0,8).map(({title,year,why})=>({title,year,why}))};
          usage.pipeline=research.evidence.length?'tavily-gemini-4-live-tmdb':'gemini-4-live-tmdb';
          if(request.voiceFast&&this.env.GROQ_API_KEY){
            const groqController=new AbortController();
            const geminiController=new AbortController();
            const groqSignal=AbortSignal.any([signal,groqController.signal,AbortSignal.timeout(7_500)]);
            const geminiSignal=AbortSignal.any([signal,geminiController.signal]);
            let groqTimer:number|null=null;
            const groqInput={
              query,mode:request.mode,mediaType:request.mediaType,anchors:canonicalAnchors,
              currentDate:today,
              ...(tmdbYearSeeds.length?{catalogueCandidates:tmdbYearSeeds}:{}),
              filters:effectiveFilters,favorites,count:input.count,
              searchAnswer:research.answer?.slice(0,700),
              sources:research.evidence.slice(0,4).map(e=>({title:e.title,text:e.text.slice(0,320)})),
              catalogueConnections:relatedRows.slice(0,8).map(({title,year,why})=>({title,year,why})),
            };
            const geminiTask=gemini4LiveRecommendationPicks(this.env,input,geminiSignal,(pick,index)=>{
              streamedAny=true;
              enqueue(pick,index);
            }).then(res=>({kind:'gemini' as const,res}));
            const groqTask=new Promise<{kind:'groq';picks:Array<{title:string;year:number;why:string}>}>((resolve,reject)=>{
              const startGroq=()=>{
                if(groqSignal.aborted){reject(groqSignal.reason??new Error('GROQ_ABORTED'));return;}
                groqFastPicks(this.env,groqInput,groqSignal)
                  .then(list=>list.length?resolve({kind:'groq',picks:list}):reject(new Error('GROQ_EMPTY')))
                  .catch(reject);
              };
              groqTimer=setTimeout(startGroq,350);
              groqSignal.addEventListener('abort',()=>{clearTimeout(groqTimer);reject(groqSignal.reason??new Error('GROQ_ABORTED'));},{once:true});
            });
            try {
              const winner=await Promise.any([geminiTask,groqTask]);
              if(winner.kind==='gemini'){
                groqController.abort();
                picks=winner.res.picks;
                usage.generationModel=winner.res.model;
                usage.generationProject=winner.res.keySlot;
                usage.geminiCalls=1;
                if(!streamedAny)picks.forEach(enqueue);
              } else {
                geminiController.abort();
                picks=winner.picks;
                usage.geminiCalls=0;
                usage.gptCalls=1;
                usage.generationModel='groq-gpt-oss-120b';
                usage.pipeline=research.evidence.length?'tavily-groq-tmdb':'groq-tmdb';
                picks.forEach(enqueue);
              }
            } finally {
              clearTimeout(groqTimer);
              groqController.abort();
              geminiController.abort();
            }
          } else {
            const generation=await gemini4LiveRecommendationPicks(this.env,input,signal,(pick,index)=>{
              streamedAny=true;
              enqueue(pick,index);
            });
            picks=generation.picks;
            usage.generationModel=generation.model;
            usage.generationProject=generation.keySlot;
            usage.geminiCalls=1;
            if(!streamedAny)picks.forEach(enqueue);
          }
          if (input.count>=6 && picks.length<input.count) {
            const titleKey = (title: string) => title.toLowerCase().replace(/[^\p{L}\p{N}]/gu,'');
            const seen = new Set(picks.map(pick=>titleKey(pick.title)));
            const add = (pick: {title:string;year:number;why?:string;id?:number}) => {
              const name=titleKey(pick.title);
              if (picks.length>=input.count||seen.has(name)) return;
              seen.add(name);
              enqueue(pick,picks.length);
              picks.push(pick);
            };
            if (request.mode==='similar') relatedRows.forEach(add);
            if (picks.length<input.count) {
              const alreadySelected=picks.map(({title,year})=>({title,year}));
              const remainingCount=input.count-picks.length;
              const focusPrompts=input.count>=12
                ? ['Strong overlooked titles across earlier decades','Strong distinct matches across countries and styles']
                : ['Additional distinct qualifying matches not yet listed'];
              const supplements=await Promise.all(focusPrompts.map(curationFocus=>gemini4LiveRecommendationPicks(this.env,
                {...input,count:Math.min(12,remainingCount+4),alreadySelected,curationFocus},
                AbortSignal.any([signal,AbortSignal.timeout(4500)]))
                .catch(()=>undefined)));
              for (const supplement of supplements) {
                if (!supplement) continue;
                usage.geminiCalls++;
                supplement.picks.forEach(add);
              }
            }
          }
        }
      }
      catch(error){
        remaining(signal);
        if (!request.candidateHints?.length && this.env.GROQ_API_KEY) {
          try {
            const groqInput = {
              query, mode: request.mode, mediaType: request.mediaType, anchors: canonicalAnchors,
              filters: effectiveFilters, favorites, count: Math.min(24, request.pageSize),
              searchAnswer: research.answer?.slice(0, 700),
              catalogueConnections: relatedRows.slice(0, 8).map(({ title, year, why }) => ({ title, year, why })),
            };
            const fallbackPicks = await groqFastPicks(this.env, groqInput, AbortSignal.any([signal, AbortSignal.timeout(9_000)]));
            if (fallbackPicks.length) {
              picks = fallbackPicks;
              usage.gptCalls = 1;
              usage.generationModel = 'groq-gpt-oss-120b';
              usage.pipeline = research.evidence.length ? 'tavily-groq-tmdb' : 'groq-tmdb';
              picks.forEach(enqueue);
              console.warn(JSON.stringify({ event: 'ask_groq_fallback_used', count: picks.length }));
            }
          } catch {
            remaining(signal);
          }
        }
        if (!picks.length) {
          const relationships = relatedRows;
          if (!relationships.length) {
            const results = await catalogue;
            if (!results?.length) throw error;
            const elapsedMs = Date.now() - started;
            return { results, cached: false, metrics: { ...usage, pipeline: 'tmdb-catalogue', elapsedMs, verified: results.length, accepted: results.length } };
          }
          picks=[];
          usage.pipeline=research.evidence.length?'tavily-tmdb':'tmdb-related';
          relationships.forEach((pick, index) => enqueue(pick, index));
          console.warn(JSON.stringify({event:'ask_catalogue_relationship_recovery',count:relationships.length}));
        }
      }
      flush();
      if(request.voiceFast){
        const target=Math.min(request.pageSize,request.pageSize<=8?request.pageSize:8);
        const softTarget=Math.min(request.pageSize,5);
        const settleStart=Date.now();
        const allDone=Promise.allSettled(lanes);
        await new Promise<void>(resolve=>{
          let finished=false;
          const done=()=>{if(finished)return;finished=true;clearInterval(poll);resolve();};
          allDone.then(done);
          const poll=setInterval(()=>{
            if(signal.aborted||matched.size>=target||(Date.now()-settleStart>=750&&matched.size>=softTarget))done();
          },40);
        });
      } else {
        await Promise.allSettled(lanes);
      }
      if(!request.candidateHints?.length&&request.pageSize>=6&&matched.size<Math.min(request.pageSize,8)&&picks.length>0&&Date.now()-started<12_000){
        const titleKey=(title:string)=>title.toLowerCase().replace(/[^\p{L}\p{N}]/gu,'');
        const seen=new Set(picks.map(p=>titleKey(p.title)));
        const extra=await gemini4LiveRecommendationPicks(this.env,
          {query,mode:request.mode,mediaType:request.mediaType,anchors:canonicalAnchors,filters:effectiveFilters,favorites,
            count:Math.min(16,request.pageSize-matched.size+6),
            alreadySelected:picks.map(({title,year})=>({title,year})),
            curationFocus:'Additional distinct qualifying titles avoiding alreadySelected and watched exclusions'},
          AbortSignal.any([signal,AbortSignal.timeout(4500)])).catch(()=>undefined);
        if(extra?.picks.length){
          usage.geminiCalls++;
          for(const pick of extra.picks){
            const name=titleKey(pick.title);
            if(seen.has(name))continue;
            seen.add(name);
            enqueue(pick,picks.length);
            picks.push(pick);
          }
          flush();
      if(request.voiceFast){
        const target=Math.min(request.pageSize,request.pageSize<=8?request.pageSize:8);
        const softTarget=Math.min(request.pageSize,5);
        const settleStart=Date.now();
        const allDone=Promise.allSettled(lanes);
        await new Promise<void>(resolve=>{
          let finished=false;
          const done=()=>{if(finished)return;finished=true;clearInterval(poll);resolve();};
          allDone.then(done);
          const poll=setInterval(()=>{
            if(signal.aborted||matched.size>=target||(Date.now()-settleStart>=750&&matched.size>=softTarget))done();
          },40);
        });
      } else {
        await Promise.allSettled(lanes);
      }
        }
      }
      usage.generated=picks.length;
      remaining(signal);
      let results=[...matched.entries()].sort(([a],[b])=>a-b).map(([,result])=>result).slice(0,Math.min(24,request.pageSize));
      if(results.length<Math.min(request.pageSize,6)&&(filters.minimumYear||filters.maximumYear)&&!request.candidateHints?.length){
        try{
          const minY=filters.minimumYear;
          const maxY=filters.maximumYear;
          const maxBackfillDate=maxY?(`${maxY}-12-31`<today?`${maxY}-12-31`:today):today;
          const tmdb=new TmdbClient(this.env,4,AbortSignal.any([signal,AbortSignal.timeout(2500)]));
          const genreMap=await this.genreMap(request.mediaType,Date.now()+2500);
          const genreIdByName=new Map([...genreMap.entries()].map(([id,name])=>[normalize(name),id]));
          const incIds=filters.includedGenres.map(g=>genreIdByName.get(normalize(g))).filter((v):v is number=>!!v);
          const excIds=filters.excludedGenres.map(g=>genreIdByName.get(normalize(g))).filter((v):v is number=>!!v);
          const backfillPage=await tmdb.discover(request.mediaType,{
            page:1,sort_by:'popularity.desc',
            'vote_count.gte':minY&&minY>=currentYear?10:40,
            ...(incIds.length?{with_genres:incIds.join(',')}:{}),
            ...(excIds.length?{without_genres:excIds.join(',')}:{}),
            ...(filters.originalLanguage?{with_original_language:filters.originalLanguage}:{}),
            ...(request.mediaType==='tv'?{...(minY?{'first_air_date.gte':`${minY}-01-01`}:{}),'first_air_date.lte':maxBackfillDate}:{...(minY?{'primary_release_date.gte':`${minY}-01-01`}:{}),'primary_release_date.lte':maxBackfillDate}),
          });
          const seenIds=new Set(results.map(r=>r.tmdbId));
          const titleKey=(v:string)=>v.toLowerCase().replace(/[^\p{L}\p{N}]/gu,'');
          const blockedTitles=new Set(filters.excludedTitles.map(titleKey));
          for(const item of backfillPage.results){
            if(results.length>=Math.min(24,request.pageSize))break;
            if(item.adult||!item.poster_path||excluded.has(item.id)||seenIds.has(item.id))continue;
            const c=toCandidate(item,request.mediaType,genreMap);
            if(!c||!c.releaseDate||blockedTitles.has(titleKey(c.title))||!passesHardFilters(c,filters))continue;
            seenIds.add(c.tmdbId);
            results.push({
              tmdbId:c.tmdbId,mediaType:request.mediaType,title:c.title,originalTitle:c.originalTitle,
              posterPath:c.posterPath,backdropPath:c.backdropPath,releaseDate:c.releaseDate,
              runtimeMinutes:c.runtimeMinutes,status:c.status,genres:c.genres,
              originalLanguage:c.originalLanguage,originCountries:c.originCountries,
              tmdbRating:c.tmdbRating,tmdbVoteCount:c.tmdbVoteCount,
              matchLevel:'Relevant' as const,finalScore:0,matchReasons:[],
              retrievalSources:[`https://www.themoviedb.org/${request.mediaType}/${c.tmdbId}`],
            });
          }
        }catch{remaining(signal);}
      }
      usage.elapsedMs=Date.now()-started;usage.firstResultsMs??=usage.elapsedMs;usage.verified=results.length;usage.accepted=results.length;
      const value:ResearchResult={results,metrics:usage,cached:false,...(request.candidateHints?.length?{researchBrief:{answer:research.answer?.slice(0,1200),excerpts:research.evidence.slice(0,5).map(v=>({title:v.title,url:v.url,text:v.text.slice(0,700)}))}}:{})};
      if(results.length)this.put(key,value,usage.pipeline==='tavily-tmdb'?300000:DAY);
      console.log(JSON.stringify({event:'ask_fast_complete',...usage}));
      return value;
    });
  }
  async daily(type: MediaType) {
    return (
      this.read<{ results: RecommendationResult[]; publishedAt: number }>(
        "daily:" + type,
      ) || { results: [], publishedAt: 0 }
    );
  }
  async catalogueDaily() {
    return this.single('catalogue-daily',async()=>{
      const old=['movie','tv'].map(type=>this.read<{results:RecommendationResult[];publishedAt:number;source:string}>('daily:catalogue:'+type));
      if(old.every(v=>v&&v.results.length>=20&&v.publishedAt>Date.now()-DAY))return old;
      try {
        const today=new Date().toISOString().slice(0,10);const minimum=Number(today.slice(0,4))-3;
        const tmdb=new TmdbClient(this.env,14,AbortSignal.timeout(8500));
        const collections=await lanes(['movie','tv'] as MediaType[],2,async type=>{
          const [pages,genre]=await Promise.all([lanes([1,2,3],2,page=>tmdb.discover(type,{page,sort_by:'popularity.desc','vote_count.gte':20,'vote_average.gte':6,...(type==='tv'?{'first_air_date.gte':`${minimum}-01-01`,'first_air_date.lte':today}:{'primary_release_date.gte':`${minimum}-01-01`,'primary_release_date.lte':today})})),tmdb.genres(type)]);
          return catalogueSuggestions(pages.flatMap(p=>p.results),type,new Map(genre.genres.map(g=>[g.id,g.name])),today);
        });
        if(collections.some(v=>v.length<20))throw Error('CATALOGUE_INCOMPLETE');
        const publishedAt=Date.now();const pair=collections.map(results=>({results,publishedAt,source:'catalogue'}));
        this.ctx.storage.transactionSync(()=>pair.forEach((v,i)=>this.put('daily:catalogue:'+(i?'tv':'movie'),v,400*DAY)));
        return pair;
      }catch(error){console.warn('ask_catalogue_retained',error instanceof Error?error.name:'unavailable');return old;}
    });
  }
  private nextResearchDay(){return Date.parse(new Date().toISOString().slice(0,10))+DAY+60000;}
  private quotaRetryAt(){return Math.max(this.read<number>('quota:provider-blocked:'+new Date().toISOString().slice(0,10)+':retryAt')||0,this.researchBudget().retryAt)||this.nextResearchDay();}
  /** First installation must bootstrap without an operator POST. The alarm owns
   * long research work; GET stays fast and never starts an unbounded waitUntil. */
  async dailyForClient(type:MediaType) {
    const collection=await this.daily(type);
    const needsFresh=!collection.results.length||collection.publishedAt<=Date.now()-3*DAY||collection.publishedAt>Date.now()+60000;
    const refreshing=this.flights.has("daily-refresh");
    const budget=this.researchBudget();
    const limited=!!this.read<boolean>('quota:provider-blocked:'+new Date().toISOString().slice(0,10))||budget.limited;
    let pending=this.read<number>('daily:refreshAt');
    if(needsFresh && limited && !budget.limited && (this.read<number>('quota:neurons:'+new Date().toISOString().slice(0,10))||0)+10<=9000 && Date.now()-(this.read<number>('quota:provider-blocked:'+new Date().toISOString().slice(0,10)+':checkedAt')||0)>=3600000) {
      pending=Date.now()+1000;this.put('daily:refreshAt',pending,2*DAY);await this.ctx.storage.setAlarm(pending);
      const fallback=needsFresh?(await this.catalogueDaily())[type==='tv'?1:0]:undefined;
      const visible=fallback?.results.length?fallback:collection;
      return {...visible,state:visible.results.length?'ready':'warming',retryAt:pending};
    }
    if(needsFresh && !pending && !refreshing) {
      const attempts=this.read<number>('daily:bootstrap:'+new Date().toISOString().slice(0,10))||0;
      if(limited || attempts<3 && await this.needsRefresh()) {
        pending=limited?this.quotaRetryAt():Date.now()+1000;
        this.put('daily:refreshAt',pending,2*DAY);
        await this.ctx.storage.setAlarm(pending);
      }
    }
    const fallback=needsFresh?(await this.catalogueDaily())[type==='tv'?1:0]:undefined;
    const visible=fallback?.results.length?fallback:{...collection,source:'research'};
    return {...visible,state:visible.results.length?'ready':refreshing?'warming':limited?'limited':pending?'warming':'unavailable',retryAt:refreshing?Date.now()+5000:pending||0,budget,lastFailure:this.read('daily:lastFailure'),lastEvaluation:this.read('daily:lastEvaluation')};
  }
  async refreshDaily() {
    return this.single("daily-refresh", async () => {
      await this.recoverQuotaCircuit();
      const date = new Date(),
        year = date.getUTCFullYear();
      const old = await Promise.all([this.daily("movie"), this.daily("tv")]);
      const collections = await lanes(
        ["movie", "tv"] as MediaType[],
        1,
        async (type, i) =>
          this.recommend("scheduled", {
            requestId: crypto.randomUUID(),
            mode: "describe",
            query: `Current, popular and noteworthy ${type === "movie" ? "films" : "series"} released ${year - 3} through ${year}. A diverse editorial discovery collection for ${date.toISOString().slice(0, 10)}. Avoid yesterday's picks where equally strong fresh choices exist.`,
            mediaType: type,
            filters: {
              minimumYear: year - 3,
              maximumYear: year,
              excludedTmdbIds: old[i].results.slice(0, 32).map((v) => v.tmdbId),
            },
            pageSize: 24,
          }),
      );
      console.log(JSON.stringify({event:"ask_daily_evaluated",counts:collections.map(c=>c.results.length),metrics:collections.map(c=>c.metrics)}));
        this.put('daily:lastEvaluation',{counts:collections.map(c=>c.results.length),at:Date.now()},2*DAY);
      if (collections.some((c) => c.results.length < 20))
        throw new ServiceError(
          "EDITORIAL_INCOMPLETE",
          "Daily collection retained",
          503,
          true,
        );
      // Both collections publish together only after the complete protocol succeeds.
      const publishedAt=Date.now();
      this.ctx.storage.transactionSync(() => {
        collections.forEach((c, i) =>
          this.put(
            "daily:" + (i ? "tv" : "movie"),
            { results: c.results, publishedAt, metrics: c.metrics },
            400 * DAY,
          ),
        );
      });
      return {
        published: true,
        counts: collections.map((c) => c.results.length),
      };
    }).catch(error=>{this.put('daily:lastFailure',{code:researchFailure(error)?.code||'RESEARCH_UNAVAILABLE',at:Date.now()},2*DAY);console.warn("ask_daily_failed",error instanceof Error?error.message.slice(0,180):"unknown");throw wireFailure(error);});
  }
  async needsRefresh() {
    const last = this.read<number>("daily:attempt") || 0;
    const [a, b] = await Promise.all([this.daily("movie"), this.daily("tv")]);
    // A transient first-run outage must not leave the carousel empty for an hour.
    // Keep repeated bootstrap attempts bounded; populated collections retain the
    // longer backoff and their last-good data.
    const backoff = a.results.length && b.results.length ? 3_600_000 : 300_000;
    if (Date.now() - last < backoff) return false;
    if (new Date(Math.min(a.publishedAt,b.publishedAt)).toISOString().slice(0,10)===new Date().toISOString().slice(0,10)) return false;
    this.put("daily:attempt", Date.now(), DAY);
    return true;
  }
}

export async function askRoute(
  request: Request,
  env: RecommendationEnv,
  ctx?: ExecutionContext,
): Promise<Response | null> {
  const url = new URL(request.url);
  if (!url.pathname.startsWith("/v4/ask/")) return null;
  try {
    const owner = await verifyIdentity(
      request.headers.get("authorization")?.replace(/^Bearer /, "") || "",
      env.CURSOR_SIGNING_SECRET,
    );
    if (
      !(
        await env.RECOMMENDATION_RATE_LIMITER.limit({ key: "ask:" + owner.sub })
      ).success
    )
      throw new ServiceError("RATE_LIMITED", "Try again shortly", 429, true);
    const service = env.ASK_RESEARCH.getByName("shared-v1");
    if (url.pathname === "/v4/ask/daily" && request.method === "GET") {
      const type = z.enum(["movie", "tv"]).parse(url.searchParams.get("type"));
        return Response.json(await service.dailyForClient(type), {
        headers: { "cache-control": "no-store" },
      });
    }
    if (request.method !== "POST") return new Response(null, { status: 405 });
    const raw = await boundedJson(new Response(request.body), 24000);
    if (url.pathname.endsWith("/refresh-daily")) {
      if (!(await service.needsRefresh()))
        return Response.json({ cached: true });
      return Response.json(await service.refreshDaily());
    }
    if (url.pathname.endsWith("/cancel")) {
      const b = z.object({ requestId: z.string().uuid() }).strict().parse(raw);
      await service.cancel(owner.sub, b.requestId);
      return Response.json({ cancelled: true });
    }
    if (url.pathname.endsWith("/research")) {
      const b = WebResearchSchema.parse(raw);
      return Response.json(
        await service.research(owner.sub, crypto.randomUUID(), b),
      );
    }
    if (url.pathname.endsWith("/recommendations")) {
      const b = AskRequestSchema.parse(raw);
      const stream=url.searchParams.get('stream')==='1';
      const useLive=usesGemini4Live(b);
      // An older object cannot answer this RPC with legacy recommendations.
      const result=stream?await service.recommendStream(owner.sub,b):await service.recommend(owner.sub,b);
      if(result instanceof ReadableStream)return new Response(result,{headers:{'content-type':'application/x-ndjson; charset=utf-8','cache-control':'no-store','x-content-type-options':'nosniff'}});
      return Response.json(
        {
          requestId: b.requestId,
          ...result,
          totalResults: result.totalResults??result.results.length,
          nextCursor: result.nextCursor??null,
          hasMore: result.hasMore??false,
        },
        { headers: { "cache-control": "no-store" } },
      );
    }
    return new Response(null, { status: 404 });
  } catch (error) {
    const remote = researchFailure(error);
    if (remote)
      return Response.json(
        {
          error: {
            code: remote.code,
            message:
              remote.status === 429
                ? "Research limit reached"
                : "Research unavailable",
            retryable: true,
          },
        },
        { status: remote.status },
      );
    if (error instanceof ServiceError)
      return Response.json(
        {
          error: {
            code: error.code,
            message: error.message,
            retryable: error.retryable,
          },
        },
        { status: error.status },
      );
    if (error instanceof z.ZodError)
      return Response.json(
        { error: { code: "INVALID_REQUEST", retryable: false } },
        { status: 400 },
      );
    if (error instanceof Error && error.message === "UNAUTHORIZED")
      return Response.json(
        { error: { code: "UNAUTHORIZED", retryable: false } },
        { status: 401 },
      );
    console.warn(
      "ask_research_failed",
      error instanceof Error ? error.message.slice(0, 180) : "error",
    );
    return Response.json(
      {
        error: {
          code: "RESEARCH_UNAVAILABLE",
          message: "Research unavailable",
          retryable: true,
        },
      },
      { status: 503 },
    );
  }
}

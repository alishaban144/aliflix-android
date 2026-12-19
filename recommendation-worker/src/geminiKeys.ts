import {waitUntil} from 'cloudflare:workers';
import {estimateGeminiInput,geminiCooldown,isGeminiApiKeyError} from './geminiQuota';
import type { RecommendationEnv, SecretBindings } from './types';

export type GeminiKeySlot = 'primary' | 'secondary' | 'tertiary' | 'hydrogen-a' | 'hydrogen-b' | `project-${number}`;
type GeminiCredentials = Pick<SecretBindings, 'GEMINI_API_KEY' | 'GEMINI_API_KEY_SECONDARY' | 'GEMINI_API_KEY_TERTIARY' |
 'GEMINI_API_KEY_HYDROGEN_A' | 'GEMINI_API_KEY_HYDROGEN_B' | `GEMINI_API_KEY_${number}`> & Partial<Pick<RecommendationEnv,'TALK_SESSIONS'|'GEMINI_FREE_TIER_MODE'|'GEMINI_FREE_TIER_RPM'|'GEMINI_FREE_TIER_TPM'>>;
type Key = { slot: GeminiKeySlot; value: string };
type Cooling = { until: number; status: number };
type LatencyStats = { ewmaMs: number; samples: number; updatedAt: number };
type GeminiRequestInit=RequestInit & {geminiInputTokens?:number};

const SLOW_SLOT_EWMA_MS = 2_500;
const LATENCY_TTL_MS = 10 * 60_000;
const slotLatency = new Map<GeminiKeySlot, LatencyStats>();

/** Best-effort per-isolate EWMA latency tracker. Never stores credentials or
 * mutates order for fresh/unscored keys. */
export function recordGeminiLatency(slot: GeminiKeySlot | undefined, elapsedMs: number) {
 if (!slot || !Number.isFinite(elapsedMs) || elapsedMs < 0) return;
 const now = Date.now();
 const prev = slotLatency.get(slot);
 if (!prev || now - prev.updatedAt > LATENCY_TTL_MS) {
  slotLatency.set(slot, { ewmaMs: elapsedMs, samples: 1, updatedAt: now });
  return;
 }
 const ewmaMs = prev.ewmaMs * 0.65 + elapsedMs * 0.35;
 slotLatency.set(slot, { ewmaMs, samples: prev.samples + 1, updatedAt: now });
}

/** Keeps healthy and unscored slots in their original order and demotes only
 * consistently slow slots (>= 2 samples with EWMA > 2,500ms) to the tail. */
export function preferFastGeminiSlots<T extends GeminiKeySlot>(slots: T[]): T[] {
 if (slots.length <= 1 || slotLatency.size === 0) return slots;
 const now = Date.now();
 const healthy: T[] = [];
 const slow: Array<{ slot: T; ewmaMs: number }> = [];
 for (const slot of slots) {
  const stats = slotLatency.get(slot);
  if (stats && now - stats.updatedAt <= LATENCY_TTL_MS && stats.samples >= 2 && stats.ewmaMs > SLOW_SLOT_EWMA_MS) {
   slow.push({ slot, ewmaMs: stats.ewmaMs });
  } else {
   healthy.push(slot);
  }
 }
 if (!slow.length || !healthy.length) return slots;
 slow.sort((a, b) => a.ewmaMs - b.ewmaMs);
 return [...healthy, ...slow.map(entry => entry.slot)];
}

export function resetGeminiLatencyForTest() {
 slotLatency.clear();
}

function keys(env: GeminiCredentials): Key[] {
 const result: Key[] = [];
 for (const [slot, value] of [
  ['primary', env.GEMINI_API_KEY], ['secondary', env.GEMINI_API_KEY_SECONDARY], ['tertiary',env.GEMINI_API_KEY_TERTIARY],
  ['hydrogen-a', env.GEMINI_API_KEY_HYDROGEN_A], ['hydrogen-b', env.GEMINI_API_KEY_HYDROGEN_B],
 ] as const)
  if (value?.trim() && !result.some(key => key.value === value.trim())) result.push({ slot, value: value.trim() });
 // Numbered Worker secrets can be added independently of the APK. Slot
 // names are stable across gaps, removals and credential replacements.
 for (let n = 6; n <= 16; n++) {
  const value = env[`GEMINI_API_KEY_${n}`]?.trim();
  if (value && !result.some(key => key.value === value)) result.push({ slot: `project-${n}`, value });
 }
 return result;
}
export const hasGeminiCredentials = (env: GeminiCredentials) => keys(env).length > 0;
export const configuredGeminiSlots = (env:GeminiCredentials)=>keys(env).map(key=>key.slot);
const canRotateProject = (status: number) => [401, 403, 408, 429].includes(status) || status >= 500;
const shouldRotateResponse = async (response: Response) => canRotateProject(response.status) || await isGeminiApiKeyError(response);

export function rotateGeminiCandidates<T>(candidates: T[]): T[] {
 const start=candidates.length>1 ? Math.floor(Math.random()*candidates.length) : 0;
 return [...candidates.slice(start),...candidates.slice(0,start)];
}
export function spreadGeminiCandidates<T>(candidates: T[]): T[] {
 const result = [...candidates];
 for (let index = 0; index < result.length - 1; index++) {
  const pick = index + Math.floor(Math.random() * (result.length - index));
  [result[index], result[pick]] = [result[pick], result[index]];
 }
 return result;
}
export function redactGeminiKeys(env: GeminiCredentials, text: string) {
 for (const key of keys(env)) text = text.replaceAll(key.value, '[key]');
 return text;
}

// Best-effort edge-local cooldowns, scoped to a model/API family. Cache keys
// contain a hash, never a credential. No secret or mutable quota state lives in
// module globals, and a quota error for embeddings does not disable voice.
async function healthRequest(key: Key, url: string) {
 const path = new URL(url).pathname;
 const family = path.match(/\/models\/([^/:]+)/)?.[1] || (path.startsWith('/v1beta/interactions') ? 'live-duplex-v2' : path.includes('/auth_tokens') ? 'live-token' : 'live-stream');
 const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(key.value));
 const id = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
 return new Request(`https://aliflix-provider-health.invalid/gemini/${family}/${id}`);
}
async function cooling(request: Request): Promise<Cooling | undefined> {
 try {
  const response = await caches.default.match(request);
  const value = response && await response.json<Cooling>();
  return value && value.until > Date.now() ? value : undefined;
 } catch { return undefined; }
}
async function cool(request: Request, response: Response) {
 const value=await geminiCooldown(response),duration=Math.max(1,Math.ceil((value.until-Date.now())/1000));
 try { await caches.default.put(request, Response.json(value,
  { headers: { 'cache-control': `max-age=${duration}` } })); } catch {}
 return value;
}

/** Balance independent projects; at most one attempt per distinct key, within
 * the caller's original deadline. A minted Live session can pin its project. */
export async function geminiProjectRequest(env: GeminiCredentials, url: string, init: GeminiRequestInit,
 pinned?: GeminiKeySlot,excluded:GeminiKeySlot[]=[]): Promise<{ response: Response; keySlot?: GeminiKeySlot }> {
 const free=env.GEMINI_FREE_TIER_MODE==='true';
 if(free&&!env.TALK_SESSIONS)throw Error('GEMINI_BUDGET_UNAVAILABLE');
 const quota=free?env.TALK_SESSIONS!.getByName('gemini-project-budget-v1'):undefined;
 const {geminiInputTokens,...requestInit}=init;
 const cost=geminiInputTokens??estimateGeminiInput(init.body),rpm=Math.max(1,Math.min(20,Number(env.GEMINI_FREE_TIER_RPM)||3)),tpm=Math.max(1024,Number(env.GEMINI_FREE_TIER_TPM)||32000);
 const pool = keys(env), trackHealth = pool.length > 1||free;
 let candidates = pool.filter(key=>!excluded.includes(key.slot));
 if (pinned) candidates = candidates.filter(key => key.slot === pinned);
 else candidates = rotateGeminiCandidates(candidates);
 if (!candidates.length) throw Error('GEMINI_NOT_CONFIGURED');
 const unavailable: Cooling[] = [];
 for (let index = 0; index < candidates.length; index++) {
  init.signal?.throwIfAborted();
  const key = candidates[index], health = trackHealth ? await healthRequest(key, url) : undefined;
  const state = health ? await cooling(health) : undefined;
  if (state) { unavailable.push(state); continue; }
  const pieces=health?.url.split('/'),owner=pieces?.at(-1)||'',scope=pieces?.at(-2)||'';
  let lease:string|undefined;
  if(quota){
   const grant=await quota.acquireGeminiBudget(owner,scope,scope==='live-token'?0:cost,scope==='live-token'?rpm*2:rpm,tpm);
   if(!grant.allowed){unavailable.push({until:grant.retryAt||Date.now()+1000,status:grant.status||429});continue;}
   lease=grant.lease;
  }
  const headers = new Headers(init.headers); headers.set('x-goog-api-key', key.value);
  let response: Response;
  const startedAt = Date.now();
  try {
   init.signal?.throwIfAborted();
   response = await fetch(url, { ...requestInit, headers });
  }
  catch (error) {
   if (init.signal?.aborted || index === candidates.length - 1) throw error;
   continue;
  }finally{
   if(quota&&lease)await quota.releaseGeminiBudget(owner,scope,lease).catch(()=>undefined);
  }
  if (!(await shouldRotateResponse(response))) {
   if (response.ok) recordGeminiLatency(key.slot, Date.now() - startedAt);
   return { response, keySlot: key.slot };
  }
  const blocked=health?await cool(health,response):undefined;
  if(quota&&blocked)await quota.blockGeminiBudget(owner,scope,blocked.until,blocked.status);
  if (index === candidates.length - 1) return { response, keySlot: key.slot };
  await response.body?.cancel().catch(() => undefined);
  unavailable.push(blocked||{ until: Date.now() + 2000, status: response.status });
 }
 const until = Math.min(...unavailable.map(value => value.until));
 const status = unavailable.every(value => value.status === 429) ? 429 : 503;
 return { response: Response.json({ error: { code: status, status: status === 429 ? 'RESOURCE_EXHAUSTED' : 'UNAVAILABLE',
  message: 'Gemini project capacity is temporarily unavailable.' } },
  { status, headers: { 'retry-after': String(Math.max(1, Math.ceil((until - Date.now()) / 1000))) } }) };
}

export async function fetchGemini(env: GeminiCredentials, url: string, init: GeminiRequestInit) {
 return (await geminiProjectRequest(env, url, init)).response;
}

/** Starts a backup only while earlier candidates are still pending. */
export function startGeminiHedges<T>(count: number, delayMs: number, attempt: () => Promise<T>) {
 const waiting: Array<() => void> = [];
 const attempts = Array.from({length: Math.min(3, count)}, (_, lane) => {
  if (!lane || delayMs <= 0) return attempt();
  return new Promise<void>(resolve => {
   const timer = setTimeout(resolve, lane * delayMs);
   waiting.push(() => { clearTimeout(timer); resolve(); });
  }).then(attempt);
 });
 return { attempts, release: () => waiting.forEach(wake => wake()) };
}

type GeminiGenerationResult<T> = {data: T; keySlot?: GeminiKeySlot} | {response: Response};

/** Race replayable generation requests under one deadline. Only a fully
 * decoded answer or a definitive request error can end the race early. */
export async function raceGeminiGeneration<T>(env: GeminiCredentials, url: string,
 init: GeminiRequestInit & {body: string}, decode: (response: Response) => Promise<T>,
 excluded: GeminiKeySlot[] = [],
 retain: (promise: Promise<unknown>)=>void = waitUntil,
 hedgeDelayMs = 650,
): Promise<GeminiGenerationResult<T>> {
 const eligible = configuredGeminiSlots(env).filter(slot => !excluded.includes(slot));
 const slots = preferFastGeminiSlots(spreadGeminiCandidates(eligible));
 const requestInit = {...init, geminiInputTokens: init.geminiInputTokens ?? estimateGeminiInput(init.body)};
 if (slots.length <= 1) {
  const {response, keySlot} = await geminiProjectRequest(env, url, requestInit, slots[0], excluded);
  init.signal?.throwIfAborted();
  return response.ok ? {data: await decode(response), keySlot} : {response};
 }

 const controllers: AbortController[] = [];
 const failures: Array<{response: Response; controller: AbortController; provider: boolean}> = [];
 let keep: AbortController | undefined;
 let decodeError: unknown;
 let stopped = false;
 const attemptAvailableProjects = async (): Promise<{result: GeminiGenerationResult<T>; controller: AbortController}> => {
  while (slots.length && !stopped) {
   init.signal?.throwIfAborted();
   const controller = new AbortController();
   controllers.push(controller);
   const signal = init.signal ? AbortSignal.any([init.signal, controller.signal]) : controller.signal;
   const slot = slots.shift()!;
   try {
    const {response, keySlot} = await geminiProjectRequest(env, url, {...requestInit, signal}, slot);
    signal.throwIfAborted();
    if (!response.ok) {
     if (await shouldRotateResponse(response)) {
      failures.push({response, controller, provider: keySlot !== undefined});
      continue;
     }
     stopped = true;
     return {result: {response}, controller};
    }
    try {
     const data = await decode(response);
     signal.throwIfAborted();
     stopped = true;
     return {result: {data, keySlot}, controller};
    } catch (error) {
     if (!signal.aborted) decodeError = error;
     throw error;
    }
   } catch (error) {
    signal.throwIfAborted();
    if (!slots.length || stopped) throw error;
   }
  }
  throw Error('No Gemini project produced a usable response');
 };

 const { attempts, release } = startGeminiHedges(eligible.length, hedgeDelayMs, attemptAvailableProjects);
 try {
  const winner = await Promise.any(attempts);
  keep = winner.controller;
  return winner.result;
 } catch (error) {
  init.signal?.throwIfAborted();
  if (decodeError !== undefined) throw decodeError;
  const failure = failures.find(entry => entry.provider) ?? failures[0];
  if (!failure) throw (error instanceof AggregateError ? error.errors[0] ?? error : error);
  keep = failure.controller;
  return {response: failure.response};
 } finally {
  stopped = true;
  release();
  for (const controller of controllers) if (controller !== keep) controller.abort();
  retain(Promise.allSettled(attempts));
 }
}

/** Only server-observed provider errors may cool a shared project. Client
 * rotation hints stay private to that conversation in TalkSession. */
export async function markGeminiUnavailable(env:GeminiCredentials,slot:GeminiKeySlot,url:string,status:number){
 const key=keys(env).find(key=>key.slot===slot);if(!key)return;
 const request=await healthRequest(key,url),blocked=await cool(request,Response.json({error:{message:'Live provider capacity unavailable'}},{status}));
 if(env.GEMINI_FREE_TIER_MODE==='true'&&env.TALK_SESSIONS){
  const parts=request.url.split('/');
  await env.TALK_SESSIONS.getByName('gemini-project-budget-v1').blockGeminiBudget(parts.at(-1)!,parts.at(-2)!,blocked.until,blocked.status);
 }
}

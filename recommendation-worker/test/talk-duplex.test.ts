import { env, runInDurableObject } from 'cloudflare:test';
import { afterEach, expect, it, vi } from 'vitest';
import { TalkSession } from '../src/talk';
import { answerDuplexOffer, DuplexOfferSchema } from '../src/talkDuplex';
import type { RecommendationEnv } from '../src/types';

afterEach(() => vi.restoreAllMocks());

function poolEnv() {
 const keys = Array.from({ length: 8 }, () => 'test-duplex-' + crypto.randomUUID());
 const bindings = {
  ...env,
  CURSOR_SIGNING_SECRET: 'test-only',
  GEMINI_API_KEY: keys[0],
  GEMINI_API_KEY_SECONDARY: keys[1],
  GEMINI_API_KEY_TERTIARY: keys[2],
  GEMINI_API_KEY_HYDROGEN_A: keys[3],
  GEMINI_API_KEY_HYDROGEN_B: keys[4],
  GEMINI_API_KEY_6: keys[5],
  GEMINI_API_KEY_7: keys[6],
  GEMINI_API_KEY_8: keys[7],
 };
 return { keys, bindings };
}

it('keeps duplex negotiation on one project and retries capacity without splitting a handshake', async () => {
 const { keys, bindings } = poolEnv();
 const offer = 'v=0\r\n' + 'x'.repeat(64);
 const answer = 'v=0\r\na=setup:active\r\na=candidate: 1 udp 100 192.0.2.1 9000 typ host\r\n';
 vi.spyOn(Math, 'random').mockReturnValue(0);
 const fetcher = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
  const key = new Headers(init?.headers).get('x-goog-api-key')!;
  const slot = keys.indexOf(key);
  const request = JSON.parse(String(init?.body));
  expect(String(url)).not.toContain(key);
  if (String(url).endsWith('/interactions')) {
   expect(request).toMatchObject({ model: 'gemini-live-duplex-1', store: false, input_mode: 'silent' });
   return slot < 3 ? new Response(null, { status: 429 }) : Response.json({ id: `interaction-${slot}` });
  }
  expect(String(url)).toMatch(new RegExp(`/interaction-${slot}:webrtc$`));
  expect(request).toEqual({ offer_sdp: offer });
  if (slot === 3) return new Response(null, { status: 503 });
  return Response.json({ answer_sdp: answer });
 });
 const request = DuplexOfferSchema.parse({ offer, viewing: { title: 'Arrival', position: 240 } });
 expect(await answerDuplexOffer(bindings, request)).toEqual({
  model: 'gemini-live-duplex-1',
  answer: answer.replace('candidate: ', 'candidate:aliflix1 '),
  keySlot: 'hydrogen-b',
 });
 expect(fetcher.mock.calls.map(([, init]) => new Headers(init?.headers).get('x-goog-api-key')))
  .toEqual([keys[0], keys[1], keys[2], keys[3], keys[3], keys[4], keys[4]]);
});

it('fails over across auth, key-error 400, network, and provider errors and skips cooling keys on new calls', async () => {
 const { keys, bindings } = poolEnv();
 const offer = 'v=0\r\n' + 'x'.repeat(64);
 const answer = 'v=0\r\na=setup:active\r\n';
 vi.spyOn(Math, 'random').mockReturnValue(0);
 const fetcher = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
  const key = new Headers(init?.headers).get('x-goog-api-key')!;
  const slot = keys.indexOf(key);
  if (String(url).endsWith('/interactions')) {
   if (slot === 0) return new Response(null, { status: 403 });
   if (slot === 1) return Response.json({ error: { code: 400, status: 'INVALID_ARGUMENT', message: 'API key not valid. Please pass a valid API key.' } }, { status: 400 });
   if (slot === 2) throw new TypeError('network down');
   if (slot > 3 && slot < 7) return new Response(null, {status: 429});
   return Response.json({ id: `interaction-${slot}` });
  }
  if (slot === 3) return new Response(null, { status: 503 });
  return Response.json({ answer_sdp: answer });
 });
 const request = DuplexOfferSchema.parse({ offer });
 const first = await answerDuplexOffer(bindings, request);
 expect(first.keySlot).toBe('project-8');
 expect(fetcher.mock.calls.map(([, init]) => new Headers(init?.headers).get('x-goog-api-key')))
  .toEqual([keys[0], keys[1], keys[2], keys[3], keys[3], keys[4], keys[5], keys[6], keys[7], keys[7]]);

 fetcher.mockClear();
 const second = await answerDuplexOffer(bindings, request);
 expect(second.keySlot).toBe('project-8');
 expect(fetcher.mock.calls.map(([, init]) => new Headers(init?.headers).get('x-goog-api-key')))
  .toEqual([keys[7], keys[7]]);
});

it('spreads calls across healthy keys and keeps one key per call', async () => {
 const { keys, bindings } = poolEnv();
 const offer = 'v=0\r\n' + 'x'.repeat(64);
 const answer = 'v=0\r\na=setup:active\r\n';
 const callsByKey: string[][] = [];
 let currentPair: string[] = [];
 vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
  const key = new Headers(init?.headers).get('x-goog-api-key')!;
  currentPair.push(key);
  if (String(url).endsWith('/interactions')) return Response.json({ id: 'interaction-ok' });
  callsByKey.push(currentPair);
  currentPair = [];
  return Response.json({ answer_sdp: answer });
 });
 const random = vi.spyOn(Math, 'random');
 for (const value of keys.map((_, i) => (i + 0.5) / keys.length)) {
  random.mockReturnValue(value);
  await answerDuplexOffer(bindings, DuplexOfferSchema.parse({ offer }));
 }
 expect(callsByKey.every(pair => pair.length === 2 && pair[0] === pair[1])).toBe(true);
 expect(new Set(callsByKey.map(pair => pair[0])).size).toBe(keys.length);
 expect(new Set(callsByKey.flat()).size).toBeLessThanOrEqual(keys.length);
});

it('TalkSession.duplex rotates across all eight keys without exposing slots or secrets and honors secret updates', async () => {
 await runInDurableObject(env.TALK_SESSIONS.getByName('duplex-eight-keys-' + crypto.randomUUID()), async (_, state) => {
  const { keys, bindings } = poolEnv();
  const offer = 'v=0\r\n' + 'x'.repeat(64);
  const answer = 'v=0\r\na=setup:active\r\n';
  vi.spyOn(Math, 'random').mockReturnValue(0);
  const usedInSession: string[] = [];
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
   const key = new Headers(init?.headers).get('x-goog-api-key')!;
   if (String(url).endsWith('/interactions')) {
    usedInSession.push(key);
    return Response.json({ id: `id-${usedInSession.length}` });
   }
   return Response.json({ answer_sdp: answer });
  });
  const service = new TalkSession(state, bindings as RecommendationEnv);
  const first = await service.duplex(DuplexOfferSchema.parse({ offer }));
  expect(first).toMatchObject({ model: 'gemini-live-duplex-1', answer });
  expect(first).not.toHaveProperty('keySlot');
  expect(JSON.stringify(first)).not.toContain(keys[0]);

  for (let i = 0; i < keys.length - 1; i++) {
   const rotated = await service.duplex(DuplexOfferSchema.parse({ offer, session: first.session, rotateProject: true }));
   expect(rotated.session).toBe(first.session);
   expect(rotated).not.toHaveProperty('keySlot');
  }
  expect(usedInSession).toEqual(keys);
  await expect(service.duplex(DuplexOfferSchema.parse({ offer, session: first.session, rotateProject: true }))).rejects.toThrow('LIVE_UNAVAILABLE');

  const replacementKey = 'replaced-' + crypto.randomUUID();
  const updatedService = new TalkSession(state, { ...bindings, GEMINI_API_KEY: replacementKey } as RecommendationEnv);
  usedInSession.length = 0;
  await updatedService.duplex(DuplexOfferSchema.parse({ offer }));
  expect(usedInSession).toEqual([replacementKey]);
 });
});

it('does not spend a second interaction for an invalid SDP', async () => {
 const { bindings } = poolEnv();
 const fetcher = vi.spyOn(globalThis, 'fetch')
  .mockResolvedValueOnce(Response.json({id:'invalid-offer'}))
  .mockResolvedValueOnce(Response.json({error:{code:400,status:'INVALID_ARGUMENT'}},{status:400}));
 await expect(answerDuplexOffer(bindings, DuplexOfferSchema.parse({offer:'v=0'+'x'.repeat(64)})))
  .rejects.toThrow('LIVE_UNAVAILABLE');
 expect(fetcher).toHaveBeenCalledTimes(2);
});

it('sends lowercase Interactions function tools, silent userSnapshot seed, and provisions live session for tool routes', async () => {
 await runInDurableObject(env.TALK_SESSIONS.getByName('duplex-full-cap-' + crypto.randomUUID()), async (_, state) => {
  const { bindings } = poolEnv();
  const offer = 'v=0\r\n' + 'x'.repeat(64);
  const answer = 'v=0\r\na=setup:active\r\n';
  let capturedBody: Record<string, any> | undefined;
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
   if (String(url).endsWith('/interactions')) {
    capturedBody = JSON.parse(String(init?.body));
    return Response.json({ id: 'interaction-cap' });
   }
   return Response.json({ answer_sdp: answer });
  });
  const service = new TalkSession(state, bindings as RecommendationEnv);
  const parsed = DuplexOfferSchema.parse({
   offer,
   voice: 'Fola',
   responseLanguage: 'en',
   userSnapshot: {
    favorites: [{ id: 100, type: 'movie', title: 'Arrival', year: '2016' }],
    myList: [{ id: 200, type: 'tv', title: 'Severance', year: '2022' }],
    recentlyWatched: [{ id: 300, type: 'movie', title: 'Dune', year: '2021', completed: true }],
    visibleCards: [{ position: 1, key: 'movie:100', tmdbId: 100, type: 'movie', title: 'Arrival', year: '2016' }],
    recentChats: [{ title: 'Sci-fi picks', exchanges: [{ role: 'user', text: 'Give me slow sci-fi' }, { role: 'assistant', text: 'Arrival and Solaris.' }] }],
    clientDate: '2026-12-18',
   },
  });
  const result = await service.duplex(parsed);
  expect(result.session).toBeTruthy();
  expect(capturedBody?.system_instruction).toContain('USER CONTEXT (live Aliflix snapshot');
  expect(capturedBody?.system_instruction.indexOf('LANGUAGE:')).toBeGreaterThan(-1);
  expect(capturedBody?.system_instruction.indexOf('LANGUAGE:')).toBeLessThan(capturedBody?.system_instruction.indexOf('USER CONTEXT (live Aliflix snapshot'));
  expect(capturedBody?.system_instruction).toContain('Arrival');
  expect(capturedBody?.system_instruction).toContain('Severance');
  expect(capturedBody?.system_instruction).toContain('Sci-fi picks');
  expect(capturedBody?.system_instruction).not.toContain('no ability to see their screen');
  expect(capturedBody?.system_instruction).toContain('DIRECT TOOL EXECUTION');
  expect(capturedBody?.generation_config?.thinking_level).toBe('low');
  const tools = capturedBody?.tools as Array<{ type: string; name: string; description?: string; parameters: { type: string; properties?: Record<string, any> } }>;
  expect(tools.map(t => t.name)).toEqual(expect.arrayContaining([
   'recommendations', 'show_title_cards', 'app_control', 'viewing_context', 'title_facts', 'film_knowledge', 'web_research', 'aliflix_app', 'remember_recommendations',
  ]));
  expect(tools.every(t => t.type === 'function' && t.parameters.type === 'object')).toBe(true);
  expect(tools.find(t => t.name === 'recommendations')?.description).toContain('SILENTLY');
  const appControlActions = tools.find(t => t.name === 'app_control')?.parameters?.properties?.action?.enum as string[];
  expect(appControlActions).not.toContain('scene_recall');
  // Provisioned live:<session> allows existing tool routes (e.g. viewing/knowledge/recommendations) to authorize.
  const storedLive = state.storage.sql.exec<{ value: string }>('SELECT value FROM memory WHERE key=?', 'live:' + result.session).toArray();
  expect(storedLive.length).toBe(1);
  expect(JSON.parse(storedLive[0].value).context.companionVersion).toBe(24);
 });
});

it('explicitly embeds empty favorites [] in Duplex system_instruction so empty lists are never hallucinated', async () => {
 const { bindings } = poolEnv();
 let capturedBody: Record<string, any> | undefined;
 vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
  if (String(url).endsWith('/interactions')) {
   capturedBody = JSON.parse(String(init?.body));
   return Response.json({ id: 'interaction-empty-favs' });
  }
  return Response.json({ answer_sdp: 'v=0\r\na=setup:active\r\n' });
 });
 await answerDuplexOffer(bindings, DuplexOfferSchema.parse({
  offer: 'v=0\r\n' + 'x'.repeat(64),
  userSnapshot: { favorites: [], myList: [], recentlyWatched: [], recentChats: [] },
 }));
 expect(capturedBody?.system_instruction).toContain('"favorites":[]');
 expect(capturedBody?.system_instruction).toContain('say it is empty');
});

it('exposes scene_recall and scene_story in Duplex app_control when an active player is attached', async () => {
 const { bindings } = poolEnv();
 let capturedBody: Record<string, any> | undefined;
 vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
  if (String(url).endsWith('/interactions')) {
   capturedBody = JSON.parse(String(init?.body));
   return Response.json({ id: 'interaction-player' });
  }
  return Response.json({ answer_sdp: 'v=0\r\na=setup:active\r\n' });
 });
 await answerDuplexOffer(bindings, DuplexOfferSchema.parse({
  offer: 'v=0\r\n' + 'x'.repeat(64),
  viewing: { id: 1399, type: 'tv', title: 'Game of Thrones', season: 1, episode: 1, position: 320 },
  userSnapshot: {
   activeScene: {
    heardDialogue: 'Winter is coming.',
    dialogue: [{ seconds: 305, speaker: 'Ned Stark', text: 'The man who passes the sentence should swing the sword.' }],
   },
  },
 }));
 const tools = capturedBody?.tools as Array<{ name: string; parameters: { properties: { action?: { enum: string[] } } } }>;
 const appControl = tools.find(t => t.name === 'app_control')!;
 expect(appControl.parameters.properties.action!.enum).toContain('scene_recall');
 expect(appControl.parameters.properties.action!.enum).toContain('scene_story');
 expect(tools.map(t => t.name)).toEqual(expect.arrayContaining(['scene_recall', 'player_control']));
 expect(capturedBody?.system_instruction).toContain('activeScene');
 expect(capturedBody?.system_instruction).toContain('swing the sword');
});

it('hedges Duplex setup across a second project when the first project stalls', async () => {
 const { keys, bindings } = poolEnv();
 vi.spyOn(Math, 'random').mockReturnValue(0);
 vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
  const key = new Headers(init?.headers).get('x-goog-api-key')!;
  const slot = keys.indexOf(key);
  if (slot === 0) {
   return new Promise((_, reject) => {
    const timer = setTimeout(() => reject(new Error('late')), 4_000);
    init?.signal?.addEventListener('abort', () => { clearTimeout(timer); reject(new DOMException('aborted', 'AbortError')); }, { once: true });
   });
  }
  if (String(url).endsWith('/interactions')) return Response.json({ id: `interaction-${slot}` });
  return Response.json({ answer_sdp: 'v=0\r\na=setup:active\r\n' });
 });
 const started = Date.now();
 const result = await answerDuplexOffer(bindings, DuplexOfferSchema.parse({ offer: 'v=0\r\n' + 'x'.repeat(64) }));
 expect(result.keySlot).toBe('secondary');
 const elapsed = Date.now() - started;
 expect(elapsed).toBeGreaterThanOrEqual(2_300);
 expect(elapsed).toBeLessThan(3_800);
});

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

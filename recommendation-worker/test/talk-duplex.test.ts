import { env } from 'cloudflare:test';
import { afterEach, expect, it, vi } from 'vitest';
import { answerDuplexOffer, DuplexOfferSchema } from '../src/talkDuplex';

afterEach(() => vi.restoreAllMocks());

it('keeps duplex negotiation on one project and retries capacity across all five slots', async () => {
 const keys = Array.from({ length: 5 }, () => crypto.randomUUID());
 const bindings = { ...env, CURSOR_SIGNING_SECRET: 'test-only', GEMINI_API_KEY: keys[0], GEMINI_API_KEY_SECONDARY: keys[1], GEMINI_API_KEY_TERTIARY: keys[2],
  GEMINI_API_KEY_HYDROGEN_A: keys[3], GEMINI_API_KEY_HYDROGEN_B: keys[4] };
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
  model: 'gemini-live-duplex-1', answer: answer.replace('candidate: ', 'candidate:aliflix1 '),
 });
 expect(fetcher.mock.calls.map(([,init]) => new Headers(init?.headers).get('x-goog-api-key')))
  .toEqual([keys[0], keys[1], keys[2], keys[3], keys[3], keys[4], keys[4]]);
});

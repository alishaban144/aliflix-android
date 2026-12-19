import { env, runInDurableObject } from 'cloudflare:test';
import { describe, expect, it, vi } from 'vitest';
import { talkChatRecommendationCount, talkRecommendationCount } from '../src/talkIntent';
import { TalkContextSchema } from '../src/talkEvidence';
import { liveSetup } from '../src/talkProviders';
import { conversationLiveInstructions } from '../src/talkConversation';
import { AskRequestSchema, researchCacheIdentity } from '../src/askResearch';
import { TalkSession, talkRoute } from '../src/talk';
import { issueIdentity } from '../src/watchParty';
import type { RecommendationEnv, RecommendationResult } from '../src/types';

describe('talk v21 discovery, screen awareness, and zero-fluff upgrades', () => {
 it('defaults open discovery requests to 8 voice / 12 chat and never truncates to 3', () => {
  expect(talkRecommendationCount('suggest some surreal scifi movies to watch')).toBe(8);
  expect(talkRecommendationCount('suggest some surreal scifi movies to watch', 3)).toBe(3);
  expect(talkRecommendationCount('suggest some surreal scifi movies to watch', undefined, 8)).toBe(8);
  expect(talkChatRecommendationCount('suggest some surreal scifi movies to watch')).toBe(12);
 });

 it('parses explicit multilingual quantities while ignoring years, seasons, and runtimes', () => {
  expect(talkRecommendationCount('give me 5 dark psychological thrillers from 1999 under 110 minutes')).toBe(5);
  expect(talkRecommendationCount('show me 12 sci-fi films from the last 3 years')).toBe(12);
  expect(talkRecommendationCount('empfiehl mir sechs gute filme wie Dark')).toBe(6);
  expect(talkRecommendationCount('اقترح لي ٥ أفلام خيال علمي')).toBe(5);
  expect(talkRecommendationCount('movies after Season 2 under 95 min')).toBe(8);
 });

 it('configures v21 Gemini 4 Live setup without bridge, research_note, or present_recommendations', () => {
  const voiceContext = TalkContextSchema.parse({ companionVersion: 21, textMode: false, recentProgress: [] });
  const setup = liveSetup(voiceContext);
  const tools = setup.tools[0].functionDeclarations as Array<{ name: string; parameters?: Record<string, any> }>;
  const names = tools.map((t) => t.name);

  expect(names).not.toContain('research_note');
  expect(names).not.toContain('present_recommendations');
  expect(names).toContain('recommendations');
  expect(names).toContain('show_title_cards');

  const recParams = tools.find((t) => t.name === 'recommendations')!.parameters!;
  expect(recParams.properties.bridge).toBeUndefined();
  expect(recParams.properties.candidates).toBeUndefined();
  expect(recParams.properties.similarTo).toBeDefined();
  expect(recParams.properties.count.maximum).toBe(16);

  const cardParams = tools.find((t) => t.name === 'show_title_cards')!.parameters!;
  expect(cardParams.properties.titles.maxItems).toBe(16);
 });

 it('keeps conciseLiveInstructions focused on visibleOnScreen and zero fluff for v21', () => {
  const voiceContext = TalkContextSchema.parse({ companionVersion: 21, textMode: false, recentProgress: [] });
  const prompt = conversationLiveInstructions(voiceContext);
  expect(prompt).toContain('visibleOnScreen');
  expect(prompt).toContain('ALREADY VISIBLE');
  expect(prompt).toContain('once they appear');
  expect(prompt).toContain('ZERO FLUFF');

  const legacyContext = TalkContextSchema.parse({ companionVersion: 20, textMode: false, recentProgress: [] });
  const legacyPrompt = conversationLiveInstructions(legacyContext);
  expect(legacyPrompt).toContain('NATIVE ORCHESTRATOR');
 });
});

it('waits for question-specific evidence only on supported player voice connections', () => {
 const player = {id: 42, type:'tv', season:2, episode:5};
 const setup = (version: number, textMode: boolean, activePlayer?: typeof player) =>
    liveSetup(TalkContextSchema.parse({companionVersion:version, textMode, activePlayer, recentProgress:[]}));
 const read = (live:ReturnType<typeof liveSetup>) => live.tools[0].functionDeclarations.find(tool=>tool.name==='scene_evidence');
 const voice = setup(23,false,player);
 expect(read(voice)).toMatchObject({behavior:'BLOCKING',parameters:{required:['question']}});
 expect(read(setup(22,false,player))).toBeUndefined();
 expect(read(setup(23,true,player))).toBeUndefined();
 expect(read(setup(23,false))).toBeUndefined();
 expect(voice.systemInstruction.parts[0].text).toContain('BEFORE speaking');
 expect(voice.systemInstruction.parts[0].text).toContain('responsibilityExchangeFound');
 expect(voice.systemInstruction.parts[0].text).toContain('speakerPerspective');
 expect(voice.systemInstruction.parts[0].text).toContain('makerExchangeFound');
 expect(setup(23,true,player).systemInstruction.parts[0].text).toContain('roleEvidence');
 expect(voice.systemInstruction.parts[0].text).toContain('Questions may use read-only');
 expect(voice.systemInstruction.parts[0].text).not.toContain('never questions or hypotheticals');
 expect(voice.systemInstruction.parts[0].text).not.toContain('Do not automatically invoke scene_story');
 expect(voice.systemInstruction.parts[0].text).not.toContain('retrieve it with scene_recall');
 const topicTool = voice.tools[0].functionDeclarations.find(tool => tool.name === 'conversation_topic');
 expect(topicTool?.description).not.toContain('show_title_cards');
});

describe('talk v22 fast written chat', () => {
 it('declares deliver_chat_reply and fast written instructions only for v22 textMode while keeping AUDIO modality', () => {
  const chatV22 = TalkContextSchema.parse({ companionVersion: 22, textMode: true, recentProgress: [] });
  const setup = liveSetup(chatV22);
  const tools = setup.tools[0].functionDeclarations as Array<{ name: string; parameters?: Record<string, any> }>;
  const deliver = tools.find((t) => t.name === 'deliver_chat_reply');

  expect(deliver).toBeDefined();
  expect(deliver!.parameters?.required).toEqual(['text']);
  expect(setup.generationConfig.responseModalities).toEqual(['AUDIO']);
  expect(setup.systemInstruction.parts[0].text).toContain('deliver_chat_reply');
 });

 it('omits deliver_chat_reply for v22 voice mode and legacy v21 textMode', () => {
  const voiceV22 = liveSetup(TalkContextSchema.parse({ companionVersion: 22, textMode: false, recentProgress: [] }));
  const chatV21 = liveSetup(TalkContextSchema.parse({ companionVersion: 21, textMode: true, recentProgress: [] }));
  const names = (s: ReturnType<typeof liveSetup>) => (s.tools[0].functionDeclarations as Array<{ name: string }>).map((t) => t.name);

  expect(names(voiceV22)).not.toContain('deliver_chat_reply');
  expect(names(chatV21)).not.toContain('deliver_chat_reply');
 });
});

describe('talk v24 zero-filler blocking recommendations and phonetic tolerance', () => {
 it('marks recommendations BLOCKING on v24 voice, preserves NON_BLOCKING on v23, and passes customVocabulary', () => {
  const v24Voice = liveSetup(TalkContextSchema.parse({
   companionVersion: 24,
   textMode: false,
   customVocabulary: ['Ex Machina', 'Mulholland Drive'],
   recentProgress: [],
  }));
  const v24Tools = v24Voice.tools[0].functionDeclarations as Array<{ name: string; behavior?: string }>;
  expect(v24Tools.find((t) => t.name === 'recommendations')?.behavior).toBe('BLOCKING');
  expect(v24Tools.find((t) => t.name === 'show_title_cards')?.behavior).toBe('NON_BLOCKING');
  expect(v24Voice.inputAudioTranscription).toMatchObject({ customVocabulary: ['Ex Machina', 'Mulholland Drive'] });
  expect(v24Voice.systemInstruction.parts[0].text).toContain('PHONETIC TOLERANCE');
  expect(v24Voice.systemInstruction.parts[0].text).toContain('likelyReferencedTitles');

  const v23Voice = liveSetup(TalkContextSchema.parse({ companionVersion: 23, textMode: false, recentProgress: [] }));
  const v23Tools = v23Voice.tools[0].functionDeclarations as Array<{ name: string; behavior?: string }>;
  expect(v23Tools.find((t) => t.name === 'recommendations')?.behavior).toBe('NON_BLOCKING');
 });

 it('strips voiceFast from researchCacheIdentity so voice racing shares cache fingerprints', () => {
  const base = AskRequestSchema.parse({
   requestId: crypto.randomUUID(),
   mode: 'describe',
   mediaType: 'movie',
   query: 'dark moody thrillers',
   pageSize: 8,
   aiModel: 'gemini-4-live',
  });
  const fast = AskRequestSchema.parse({ ...base, voiceFast: true });
  expect(researchCacheIdentity(fast)).toEqual(researchCacheIdentity(base));
 });
});

describe('talk recommendations NDJSON early card streaming', () => {
 const sample = (id: number, title: string): RecommendationResult => ({
  tmdbId: id,
  mediaType: 'movie',
  title,
  releaseDate: '2016-11-11',
  posterPath: `/p${id}.jpg`,
  backdropPath: `/b${id}.jpg`,
  overview: 'Sample movie.',
  genres: ['Science Fiction'],
  originCountries: ['US'],
  originalLanguage: 'en',
  runtimeMinutes: 116,
  tmdbRating: 7.9,
  tmdbVoteCount: 5000,
  matchLevel: 'Strong',
  finalScore: 0.9,
  matchReasons: ['Cerebral tension'],
  retrievalSources: [`https://www.themoviedb.org/movie/${id}`],
 });

 it('streams partial verified cards (>=2 then >=5) followed by final payload, while preserving JSON for non-streaming callers', async () => {
  const secret = 'ndjson-test-secret';
  const sub = 'ndjson-user-' + crypto.randomUUID();
  const token = await issueIdentity({ sub, kind: 'guest', exp: Date.now() + 60_000 }, secret);
  const cards = [
   sample(1, 'Arrival'),
   sample(2, 'Ex Machina'),
   sample(3, 'Moon'),
   sample(4, 'Primer'),
   sample(5, 'Coherence'),
   sample(6, 'Annihilation'),
  ];
  const fakeResearch = {
   recommend: vi.fn(async () => ({ results: cards, cached: false, metrics: {} })),
   recommendStream: vi.fn(async () => {
    const encoder = new TextEncoder();
    return new ReadableStream<Uint8Array>({
     start(controller) {
      controller.enqueue(encoder.encode(JSON.stringify({ type: 'progress', inProgress: true }) + '\n'));
      controller.enqueue(encoder.encode(JSON.stringify({ type: 'results', inProgress: true, results: cards.slice(0, 1) }) + '\n'));
      controller.enqueue(encoder.encode(JSON.stringify({ type: 'results', inProgress: true, results: cards.slice(0, 2) }) + '\n'));
      controller.enqueue(encoder.encode(JSON.stringify({ type: 'results', inProgress: true, results: cards.slice(0, 3) }) + '\n'));
      controller.enqueue(encoder.encode(JSON.stringify({ type: 'results', inProgress: true, results: cards.slice(0, 5) }) + '\n'));
      controller.enqueue(encoder.encode(JSON.stringify({ type: 'results', inProgress: false, results: cards, cached: false }) + '\n'));
      controller.close();
     },
    });
   }),
   cancel: vi.fn(async () => undefined),
   daily: vi.fn(async () => ({ results: [] })),
   catalogueDaily: vi.fn(async () => []),
   tmdbFallback: vi.fn(async () => []),
  };
  const testEnv = {
   ...env,
   CURSOR_SIGNING_SECRET: secret,
   GEMINI_API_KEY: 'test-key-' + crypto.randomUUID(),
   ASK_RESEARCH: { getByName: () => fakeResearch },
  } as unknown as RecommendationEnv;

  vi.spyOn(globalThis, 'fetch').mockImplementation(async () => Response.json({ name: 'auth_tokens/ndjson-test' }));
  const userStub = env.TALK_SESSIONS.getByName('user:' + sub);
  const sessionId = await runInDurableObject(userStub, async (_, state) => {
   const service = new TalkSession(state, testEnv);
   const opened = await service.open(TalkContextSchema.parse({ companionVersion: 24, textMode: false, recentProgress: [] }));
   return opened.session;
  });

  // Verify TalkSession.researchStream emits partial@2, partial@5, then final matching Talk JSON contract.
  const packets = await runInDurableObject(userStub, async (_, state) => {
   const service = new TalkSession(state, testEnv);
   const stream = await service.researchStream(
    sessionId,
    crypto.randomUUID(),
    { query: 'mind-bending sci-fi films', mediaType: 'movie' },
    'mind-bending sci-fi films',
   );
   const raw = await new Response(stream).text();
   return raw.trim().split('\n').map(line => JSON.parse(line) as { type: string; results?: Array<{ title: string }>; payload?: Record<string, any> });
  });
  expect(packets.map(p => p.type)).toEqual(['partial', 'partial', 'final']);
  expect(packets[0].results?.map(r => r.title)).toEqual(['Arrival', 'Ex Machina']);
  expect(packets[1].results?.map(r => r.title)).toEqual(['Arrival', 'Ex Machina', 'Moon', 'Primer', 'Coherence']);
  expect(packets[2].payload?.status).toBe('displayed_on_screen');
  expect(packets[2].payload?.results).toHaveLength(6);
 });

 it('negotiates application/x-ndjson vs application/json content-type on /v1/talk/recommendations', async () => {
  const secret = 'ndjson-route-secret';
  const token = await issueIdentity({ sub: 'route-user', kind: 'guest', exp: Date.now() + 60_000 }, secret);
  const encoder = new TextEncoder();
  const fakeTalkStub = {
   researchStream: vi.fn(async () => new ReadableStream({
    start(c) {
     c.enqueue(encoder.encode(JSON.stringify({ type: 'partial', selectionId: 's', results: [], requestedCount: 8 }) + '\n'));
     c.enqueue(encoder.encode(JSON.stringify({ type: 'final', payload: { status: 'displayed_on_screen', results: [] } }) + '\n'));
     c.close();
    },
   })),
   research: vi.fn(async () => ({ status: 'displayed_on_screen', results: [] })),
  };
  const routeEnv = {
   ...env,
   CURSOR_SIGNING_SECRET: secret,
   TALK_SESSIONS: { getByName: () => fakeTalkStub },
  } as unknown as RecommendationEnv;
  const payload = JSON.stringify({
   session: crypto.randomUUID(),
   requestId: crypto.randomUUID(),
   question: 'dark sci-fi movies',
   request: { query: 'dark sci-fi movies', mediaType: 'movie' },
  });
  const ndjsonReq = new Request('https://test/v1/talk/recommendations', {
   method: 'POST',
   headers: {
    authorization: `Bearer ${token}`,
    accept: 'application/x-ndjson',
    'content-type': 'application/json',
   },
   body: payload,
  });
  const ndjsonRes = await talkRoute(ndjsonReq, routeEnv);
  expect(ndjsonRes?.status).toBe(200);
  expect(ndjsonRes?.headers.get('content-type')).toContain('application/x-ndjson');
  expect(fakeTalkStub.researchStream).toHaveBeenCalledTimes(1);
  expect(fakeTalkStub.research).not.toHaveBeenCalled();
  const lines = (await ndjsonRes!.text()).trim().split('\n').map(l => JSON.parse(l));
  expect(lines.map(l => l.type)).toEqual(['partial', 'final']);

  const jsonReq = new Request('https://test/v1/talk/recommendations', {
   method: 'POST',
   headers: {
    authorization: `Bearer ${token}`,
    'content-type': 'application/json',
   },
   body: payload,
  });
  const jsonRes = await talkRoute(jsonReq, routeEnv);
  expect(jsonRes?.status).toBe(200);
  expect(jsonRes?.headers.get('content-type')).toContain('application/json');
  expect(fakeTalkStub.research).toHaveBeenCalledTimes(1);
  expect((await jsonRes!.json() as Record<string, any>).status).toBe('displayed_on_screen');
 });
});

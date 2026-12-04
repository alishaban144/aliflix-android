import { afterEach, describe, expect, it, vi } from 'vitest';
import { embedForSearch, recommendDescribeTitles, recommendSimilarTitles } from '../src/gemini';
import { gemini4LiveRecommendationPicks } from '../src/fastRecommendations';
import { EDITORIAL_RECOMMENDATIONS_PROMPT } from '../src/prompts';

function liveJsonSocketResponse(
  onPayload: (payload: { setup?: any; clientContent?: any; realtimeInput?: { text: string } }, send: (v: unknown) => void) => void,
) {
  const pair = new WebSocketPair();
  pair[1].accept();
  const send = (v: unknown) => pair[1].send(JSON.stringify(v));
  pair[1].addEventListener('message', event => {
    const msg = JSON.parse(String(event.data));
    if (msg.setup) send({ setupComplete: {} });
    onPayload(msg, send);
  });
  return new Response(null, { status: 101, webSocket: pair[0] });
}

describe('Gemini 4 Live editorial contract', () => {
  afterEach(() => vi.unstubAllGlobals());
  it.each(['describe', 'similar'])('uses only Gemini 4 Live and requests twenty rated titles for %s', async mode => {
    const recommendations = Array.from({ length: 20 }, (_, i) => ({
      title: `Title ${i}`,
      releaseYear: 2025,
      rating: 10 - i / 10,
    }));
    let capturedSetup: any;
    let capturedContent: any;
    const fetchMock = vi.fn(async (_url: string, _init?: RequestInit) =>
      liveJsonSocketResponse((msg, send) => {
        if (msg.setup) capturedSetup = msg.setup;
        if (msg.clientContent) {
          capturedContent = msg.clientContent;
          send({
            serverContent: {
              modelTurn: {
                parts: [
                  { thought: true, text: 'reasoning' },
                  { text: JSON.stringify({ recommendations }) },
                ],
              },
              turnComplete: true,
            },
          });
        }
      }),
    );
    vi.stubGlobal('fetch', fetchMock);
    const env = { GEMINI_API_KEY: 'fixture' } as any;
    const result = mode === 'describe'
      ? await recommendDescribeTitles(env, 'Movies about aliens and AI. Recent', 'movie', {})
      : await recommendSimilarTitles(env, [], 'movie', '', {});
    expect(result).toHaveLength(20);
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(String(fetchMock.mock.calls[0][0])).toContain('BidiGenerateContent');
    expect(capturedSetup.model).toBe('models/gemini-4-live');
    expect(capturedSetup.generationConfig.responseModalities).toEqual(['AUDIO']);
    expect(capturedSetup.generationConfig.maxOutputTokens).toBe(8192);
    expect(capturedSetup.systemInstruction.parts[0].text).toContain(EDITORIAL_RECOMMENDATIONS_PROMPT);
    expect(JSON.parse(capturedContent.turns[0].parts[0].text).targetCount).toBe(20);
  });

  it('does not invent results after a quota failure', async () => {
    const fetchMock = vi.fn(async () => Response.json({ error: { message: 'Quota' } }, { status: 429 }));
    vi.stubGlobal('fetch', fetchMock);
    await expect(recommendDescribeTitles({ GEMINI_API_KEY: 'fixture' } as any, 'aliens', 'movie', {}))
      .rejects.toMatchObject({ code: 'GEMINI_UNAVAILABLE' });
    expect(fetchMock).toHaveBeenCalledOnce();
  });

  it.each([
    ['malformed JSON', '{'],
    ['invalid schema', '{"recommendations":[{"title":"Missing year and rating"}]}'],
  ])('ignores an early key failure with %s and uses the validated recommendation from the other key', async (_failure, invalid) => {
    const primary = 'primary-' + crypto.randomUUID();
    const secondary = 'secondary-' + crypto.randomUUID();
    vi.spyOn(Math, 'random').mockReturnValue(0);
    const recommendations = [{ title: 'Arrival', releaseYear: 2016, rating: 9 }];
    const fetchMock = vi.fn(async (_url: string, init?: RequestInit) => {
      const key = new Headers(init?.headers).get('x-goog-api-key');
      return liveJsonSocketResponse((msg, send) => {
        if (!msg.clientContent) return;
        if (key === primary) {
          send({ serverContent: { modelTurn: { parts: [{ text: invalid }] }, turnComplete: true } });
        } else {
          send({ serverContent: { modelTurn: { parts: [{ text: JSON.stringify({ recommendations }) }] }, turnComplete: true } });
        }
      });
    });
    vi.stubGlobal('fetch', fetchMock);
    const result = await recommendDescribeTitles(
      { GEMINI_API_KEY: primary, GEMINI_API_KEY_SECONDARY: secondary } as any,
      'Films about first contact',
      'movie',
      {},
      [],
      1,
    );
    expect(result).toMatchObject(recommendations);
  });
});

it('balances all 3 standard keys for Gemini 4 Live curation and ignores thought parts', async () => {
  const k1 = 'fixture-1-' + crypto.randomUUID();
  const k2 = 'fixture-2-' + crypto.randomUUID();
  const k3 = 'fixture-3-' + crypto.randomUUID();
  const seenKeys: string[] = [];
  vi.spyOn(Math, 'random').mockReturnValue(0.4);
  const fetcher = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    expect(String(input)).toContain('BidiGenerateContent');
    seenKeys.push(new Headers(init?.headers).get('x-goog-api-key')!);
    return liveJsonSocketResponse((msg, send) => {
      if (msg.setup) {
        expect(msg.setup.model).toBe('models/gemini-4-live');
        expect(msg.setup.generationConfig.responseModalities).toEqual(['AUDIO']);
        expect(msg.setup.tools[0].functionDeclarations[0].behavior).toBe('BLOCKING');
      }
      if (msg.realtimeInput) {
        const pick = { title: 'The Assistant', year: 2019, why: 'A junior employee navigating workplace pressure '.repeat(6) };
        send({
          serverContent: {
            modelTurn: {
              parts: [
                { thought: true, text: 'internal' },
                { text: JSON.stringify(pick) },
              ],
            },
            turnComplete: true,
          },
        });
      }
    });
  });
  try {
    const picks = await gemini4LiveRecommendationPicks(
      { GEMINI_API_KEY: k1, GEMINI_API_KEY_SECONDARY: k2, GEMINI_API_KEY_TERTIARY: k3 } as any,
      { count: 1 },
      AbortSignal.timeout(1500),
    );
    expect(picks).toMatchObject({
      model: 'gemini-4-live',
      picks: [{ title: 'The Assistant', year: 2019, why: expect.stringMatching(/^A junior employee/) }],
    });
    expect(picks.picks[0].why).toHaveLength(180);
    expect(['primary', 'secondary', 'tertiary']).toContain(picks.keySlot);
    expect(seenKeys).toEqual([k2]);
  } finally {
    fetcher.mockRestore();
  }
});

describe('Gemini Embedding 2 retrieval', () => {
  afterEach(() => vi.unstubAllGlobals());
  it('uses the current model, independent batches and the model-2 prefix contract', async () => {
    const fetchMock=vi.fn(async (_url:string,init?:RequestInit)=>{
      const request=JSON.parse(String(init?.body));
      return Response.json({embeddings:request.requests.map((_:unknown,index:number)=>({values:Array.from({length:768},(_,i)=>i===index?1:0)}))});
    });
    vi.stubGlobal('fetch',fetchMock);
    const result=await embedForSearch({GEMINI_API_KEY:'fixture'} as any,'Why did she fall?', ['Someone loosened the railing.', 'The train departed.']);
    expect(result.queryVector).toHaveLength(768);
    expect(result.candidateVectors).toHaveLength(2);
    const bodies=fetchMock.mock.calls.map(([url,init])=>{expect(url).toContain('/gemini-embedding-2:batchEmbedContents');return JSON.parse(String(init?.body));});
    expect(bodies[0].requests[0].content.parts[0].text).toBe('task: search result | query: Why did she fall?');
    expect(bodies[1].requests).toHaveLength(2);
    expect(bodies[1].requests[0].content.parts[0].text).toBe('title: none | text: Someone loosened the railing.');
    for(const body of bodies)for(const request of body.requests){
      expect(request).not.toHaveProperty('taskType');
      expect(request.embedContentConfig.outputDimensionality).toBe(768);
    }
    expect(result.candidateVectors[0]).not.toEqual(result.candidateVectors[1]);
  });
  it('rejects non-finite or wrong-dimensional vectors instead of corrupting relevance scores', async () => {
    vi.stubGlobal('fetch',vi.fn(async()=>Response.json({embeddings:[{values:[1,2,3]}]})));
    await expect(embedForSearch({GEMINI_API_KEY:'fixture'} as any,'question',[])).rejects.toMatchObject({code:'GEMINI_UNAVAILABLE'});
  });
});

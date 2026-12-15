import {editorialSeedCandidates,catalogueSuggestions} from '../src/askResearch';
import {titleSearch} from '../src/catalog';
import {afterEach,expect,it,vi} from 'vitest';
import {env} from 'cloudflare:test';
import {TmdbClient,tmdbCredentials} from '../src/tmdb';
afterEach(()=>vi.restoreAllMocks());
it('reserves the request budget atomically after parallel edge health reads',async()=>{
 const fetcher=vi.spyOn(globalThis,'fetch').mockImplementation(async()=>Response.json({results:[]}));
 const bindings={...env,TMDB_API_KEY:'budget-one',TMDB_API_KEY_2:'budget-two',CURSOR_SIGNING_SECRET:'test'};
 const client=new TmdbClient(bindings,1);
 const results=await Promise.allSettled([client.searchMulti('a'),client.searchMulti('b'),client.searchMulti('c')]);
 expect(results.filter(x=>x.status==='fulfilled')).toHaveLength(1);
 expect(client.callsUsed).toBe(1);
 expect(fetcher).toHaveBeenCalledTimes(1);
});
it('does not retry or start another TMDB call after a rate limit', async () => {
 const fetch = vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{}', {
   status: 429, headers: { 'retry-after': '60' },
 }));
 const client = new TmdbClient({ ...env, TMDB_READ_ACCESS_TOKEN: 'test-only', CURSOR_SIGNING_SECRET: 'test-only' });
 await expect(client.genres('movie')).rejects.toMatchObject({ code: 'TMDB_RATE_LIMITED' });
 await expect(client.genres('tv')).rejects.toMatchObject({ code: 'TMDB_RATE_LIMITED' });
 expect(fetch).toHaveBeenCalledTimes(1);
});
it('tries every distinct configured key after throttling and auth failure within a small budget', async () => {
 const rotation = vi.spyOn(Math, 'random').mockReturnValue(0);
 const keys: string[] = [];
 const upstream = vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
  const key = new URL(String(input)).searchParams.get('api_key')!;
  keys.push(key);
  if (key === 'first') return new Response('{}', { status: 429, headers: { 'retry-after': '60' } });
  if (key === 'second') return new Response('{}', { status: 401 });
  return Response.json({ genres: [] });
 });
 const bindings = {...env, CURSOR_SIGNING_SECRET: 'test-only', TMDB_API_KEY: 'first', TMDB_API_KEY_2: 'second', TMDB_API_KEY_3: 'third', TMDB_API_KEYS: 'second,third'};
 await expect(new TmdbClient(bindings, 2).genres('movie')).resolves.toEqual({genres: []});
 expect(keys).toEqual(['first', 'second', 'third']);
 rotation.mockReturnValue(0.99);
 await new TmdbClient(bindings).genres('tv');
 expect(upstream).toHaveBeenCalledTimes(4);
 expect(keys.at(-1)).toBe('third');
});
it('keeps cooldowns across new clients and automatically re-enters a recovered key', async () => {
 const bindings = {...env, CURSOR_SIGNING_SECRET:'test', TMDB_API_KEY:'one', TMDB_API_KEY_2:'two'};
 vi.spyOn(Math,'random').mockReturnValue(0);
 const clock = vi.spyOn(Date,'now').mockReturnValue(1_000_000);
 const keys:string[]=[];
 vi.spyOn(globalThis,'fetch').mockImplementation(async target=>{
   keys.push(new URL(String(target)).searchParams.get('api_key')!);
   if(keys.length===1)return new Response('',{status:429,headers:{'retry-after':new Date(1_060_000).toUTCString()}});
   return Response.json({results:[]});
 });
 await new TmdbClient(bindings).searchMulti('a');
 await new TmdbClient(bindings).searchMulti('b');
 clock.mockReturnValue(1_061_000);
 await new TmdbClient(bindings).searchMulti('c');
 expect(keys).toEqual(['one','two','two','one']);
});
it('rotates on a disguised auth error, malformed search data and timeouts in the same request', async () => {
 const bindings = {...env, CURSOR_SIGNING_SECRET:'test', TMDB_API_KEYS:'one two three four'};
 vi.spyOn(Math,'random').mockReturnValue(0);
 const fetch = vi.spyOn(globalThis,'fetch')
   .mockResolvedValueOnce(Response.json({success:false,status_code:7}))
   .mockResolvedValueOnce(Response.json({}))
   .mockRejectedValueOnce(new Error('connection reset'))
   .mockResolvedValueOnce(Response.json({results:[{id:14}]}));
 await expect(new TmdbClient(bindings).searchMulti('a')).resolves.toMatchObject({results:[{id:14}]});
 expect(fetch.mock.calls.map(([target])=>new URL(String(target)).searchParams.get('api_key'))).toEqual(['one','two','three','four']);
});
it('counts an API key and a TMDB read token from its same app once', () => {
 const apiKey = '1'.repeat(32);
 const token = (aud: string) => 'header.' + btoa(JSON.stringify({ aud })).replace(/=+$/, '') + '.signature';
 const bindings = {
  TMDB_API_KEY: apiKey,
  TMDB_READ_ACCESS_TOKEN: token(apiKey),
  TMDB_READ_ACCESS_TOKEN_2: token('2'.repeat(32)),
 };
 expect(tmdbCredentials(bindings).map(credential => credential.kind)).toEqual(['key', 'token']);
});
it('research fetches only structured details and TV identifiers, leaving full title pages unchanged',async()=>{
 const urls:string[]=[];
 vi.spyOn(globalThis,'fetch').mockImplementation(async url=>{urls.push(String(url));return Response.json({id:70523,name:'Dark',first_air_date:'2017-12-01',genres:[],external_ids:{imdb_id:'tt5753856'}});});
 const client=new TmdbClient({...env,TMDB_READ_ACCESS_TOKEN:'test-only',CURSOR_SIGNING_SECRET:'test-only'});
 const result=await client.researchDetails('tv',70523);
 expect(result.external_ids?.imdb_id).toBe('tt5753856');
 expect(new URL(urls[0]).searchParams.get('append_to_response')).toBe('external_ids');
 await client.researchDetails('movie',11);expect(new URL(urls[1]).searchParams.has('append_to_response')).toBe(false);
 await client.details('tv',70523);expect(new URL(urls[2]).searchParams.get('append_to_response')).toContain('aggregate_credits');
});

it('editorial seeds preserve actual premiere years and strip editorial prose before model use',async()=>{
 const discover=vi.fn(async()=>({page:1,total_pages:1,total_results:4,results:[
  {id:1,name:'A recent series',first_air_date:'2024-01-02',overview:'Must never reach the model'},
  {id:2,name:'Older season is not a premiere',first_air_date:'2018-01-01'},
  {id:3,name:'Unannounced',first_air_date:''},
  {id:4,name:'Future',first_air_date:'2028-01-01'}
 ]}));
 const seeds=await editorialSeedCandidates({discover} as unknown as TmdbClient,'tv',2023,2026);
 expect(seeds).toEqual([{title:'A recent series',year:2024,id:1,evidence:[],reason:''}]);
 expect(discover).toHaveBeenCalledTimes(3);
 expect(discover.mock.calls[0]).toEqual(['tv',expect.objectContaining({'first_air_date.gte':'2023-01-01'})]);
});

it('catalogue suggestions exclude unreleased, adult, low-confidence and duplicate identities without inventing AI scores',()=>{
 const valid={id:1,name:'Verified series',first_air_date:'2025-01-02',poster_path:'/poster.jpg',vote_count:100,vote_average:8,genre_ids:[18]};
 const results=catalogueSuggestions([valid,valid,{...valid,id:2,first_air_date:'2027-01-01'},{...valid,id:3,adult:true},{...valid,id:4,vote_count:0},{...valid,id:5,first_air_date:'2010-01-01'}],'tv',new Map([[18,'Drama']]),'2026-10-20');
 expect(results).toHaveLength(1);expect(results[0]).toMatchObject({tmdbId:1,genres:['Drama'],finalScore:0,matchReasons:[],retrievalSources:['https://www.themoviedb.org/tv/1']});
});

it('shares TMDB cooldowns across separate env objects on the same edge POP immediately', async () => {
 vi.spyOn(Math, 'random').mockReturnValue(0);
 const keys: string[] = [];
 vi.spyOn(globalThis, 'fetch').mockImplementation(async target => {
  keys.push(new URL(String(target)).searchParams.get('api_key')!);
  if (keys.length === 1) return new Response('{}', { status: 429, headers: { 'retry-after': '60' } });
  return Response.json({ results: [] });
 });
 const firstEnv = { ...env, CURSOR_SIGNING_SECRET: 'test', TMDB_API_KEY: 'edge-pop-1', TMDB_API_KEY_2: 'edge-pop-2' };
 const secondEnv = { ...env, CURSOR_SIGNING_SECRET: 'test', TMDB_API_KEY: 'edge-pop-1', TMDB_API_KEY_2: 'edge-pop-2' };
 await new TmdbClient(firstEnv).searchMulti('first');
 await new TmdbClient(secondEnv).searchMulti('second');
 expect(keys).toEqual(['edge-pop-1', 'edge-pop-2', 'edge-pop-2']);
});

it('titleSearch rotates keys across parallel calls and survives partial TV/genre failure', async () => {
 vi.spyOn(Math, 'random').mockReturnValue(0);
 vi.spyOn(globalThis, 'fetch').mockImplementation(async target => {
  const url = new URL(String(target));
  if (url.searchParams.get('api_key') === 'bad-key') return new Response('{}', { status: 401 });
  if (url.pathname.includes('/genre/')) return new Response('{}', { status: 503 });
  if (url.pathname === '/3/search/tv') return new Response('{}', { status: 503 });
  return Response.json({ results: [{ id: 157336, title: 'Interstellar', release_date: '2014-11-05', popularity: 90, vote_count: 35000 }] });
 });
 const searchEnv = { ...env, CURSOR_SIGNING_SECRET: 'test', TMDB_API_KEY: 'bad-key', TMDB_API_KEY_2: 'good-key' };
 const out = await titleSearch(searchEnv, 'Interstellar');
 expect(out.results.map(r => r.tmdbId)).toEqual([157336]);
});

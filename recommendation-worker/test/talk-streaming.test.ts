import {afterEach,describe,expect,it,vi} from 'vitest';
import {boundedJson,issueLiveToken,liveSetup,liveInstructions} from '../src/talkProviders';
import {TalkContextSchema} from '../src/talkEvidence';
import {env} from 'cloudflare:test';
afterEach(()=>vi.restoreAllMocks());
describe('Live bounded provisioning',()=>{
 it('returns manual activity metadata while keeping its actual config locked in the token',async()=>{
  const spy=vi.spyOn(globalThis,'fetch').mockResolvedValue(Response.json({name:'auth_tokens/test-manual-activity'}));
  const token=await issueLiveToken({...env,GEMINI_API_KEY:'test',CURSOR_SIGNING_SECRET:'test'},TalkContextSchema.parse({companionVersion:9}),Date.now()+60000);
  const mint=JSON.parse(String(spy.mock.calls[0][1]?.body));
  expect(mint.bidiGenerateContentSetup.realtimeInputConfig.automaticActivityDetection).toEqual({disabled:true});
  expect(mint.fieldMask.split(',')).toContain('realtimeInputConfig');
  expect(token.inputActivity).toBe('manual');
  expect(token.setup).not.toHaveProperty('systemInstruction');
 });
 it('exposes real card control only to capable clients and welcomes general conversation',()=>{
  const context=TalkContextSchema.parse({companionVersion:4,recentProgress:[]});
  expect(liveSetup(context).tools[0].functionDeclarations.map(t=>t.name)).toContain('show_title_cards');
  expect(liveSetup(TalkContextSchema.parse({companionVersion:3,recentProgress:[]})).tools[0].functionDeclarations.map(t=>t.name)).not.toContain('show_title_cards');
  expect(liveInstructions(context)).toContain('Respond naturally to EVERY user utterance');
  const capable=liveSetup(TalkContextSchema.parse({companionVersion:5,recentProgress:[]}));
  expect(capable.tools[0].functionDeclarations.map(t=>t.name)).toContain('app_control');
  expect(liveSetup(context).tools[0].functionDeclarations.map(t=>t.name)).not.toContain('app_control');
  expect(capable.contextWindowCompression.slidingWindow.targetTokens).toBe('8192');
  expect(liveInstructions(TalkContextSchema.parse({companionVersion:5,recentProgress:[]}))).not.toContain('Do not claim you can control playback');
  expect(liveInstructions(context)).toContain('Do not claim you can control playback');
 });
 it('locks Gemini Live 1 for capable clients and keeps installed versions and the rollback setting compatible',async()=>{
  const spy=vi.spyOn(globalThis,'fetch').mockImplementation(async()=>Response.json({name:'auth_tokens/model-config'}));
  const config={...env,CURSOR_SIGNING_SECRET:'test',GEMINI_API_KEY:'test'};
  const deadline=Date.now()+60_000;
  const capable=TalkContextSchema.parse({companionVersion:23,voiceModelConfig:true,activePlayer:{id:1,type:'movie'}});
  const old=TalkContextSchema.parse({companionVersion:23});
  const upgraded=await issueLiveToken(config,capable,deadline);
  expect(upgraded).toMatchObject({model:'gemini-live-1',voice:'Fola',setup:{model:'models/gemini-live-1'}});
  const setup=JSON.parse(String(spy.mock.calls[0][1]?.body)).bidiGenerateContentSetup;
  expect(setup.tools[0].functionDeclarations.map((tool:{name:string})=>tool.name)).toContain('scene_evidence');
  expect(await issueLiveToken(config,old,deadline)).toMatchObject({model:'gemini-4-live',voice:'Aoede'});
  expect((await issueLiveToken({...config,TALK_LIVE_MODEL:'gemini-4-live'},capable,deadline)).model).toBe('gemini-4-live');
 });
 it('rejects oversized and failing responses',async()=>{await expect(boundedJson(Response.json({value:'x'.repeat(100)}),20)).rejects.toThrow('RESPONSE_LIMIT');await expect(boundedJson(new Response('unavailable',{status:503}))).rejects.toThrow('SOURCE_UNAVAILABLE');});
 it('has no automatic voice or model fallback on failure',async()=>{const spy=vi.spyOn(globalThis,'fetch').mockResolvedValue(new Response('',{status:503}));await expect(issueLiveToken({...env,GEMINI_API_KEY:'test',CURSOR_SIGNING_SECRET:'test'},TalkContextSchema.parse({}),Date.now()+60000)).rejects.toThrow();expect(spy).toHaveBeenCalledTimes(1);expect(String(spy.mock.calls[0][0])).toContain('generativelanguage.googleapis.com');});
});

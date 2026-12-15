import {describe,it,expect,vi,afterEach} from 'vitest';
import {StoryRequestSchema,validateStoryUnderstanding,limitedStoryContext,understandPlayerStory,playerStoryResearch,STORY_ANALYSIS_INSTRUCTIONS,type StorySources} from '../src/talkStory';
import {liveSetup} from '../src/talkProviders';
import {TalkContextSchema} from '../src/talkEvidence';
import type {RecommendationEnv} from '../src/types';
const request=()=>StoryRequestSchema.parse({id:10,kind:'movie',title:'Owned scene fixture',sourceKey:'cut-a:revision-2',anchorSeconds:1200,
 question:'Why are they escaping, and who is reassuring Jane?',dialogue:[[20,22,'Daniel took the evidence from the company.'],[75,78,'Jane is in danger because they want it back.'],[1195,1198,'Look, Jane, it was not you.']],
 transcriptComplete:true,frames:[{seconds:1198,data:'/9j/AA=='}],captionAlignment:'edition_selected_alignment_unverified'});
const sources:StorySources={id:10,kind:'movie',title:'Owned scene fixture',creditsUrl:'https://www.themoviedb.org/movie/10/cast',
 characters:[{name:'Daniel Kellner',performer:'Credited performer'},{name:'Jane Blankenship',performer:'Another performer'},{name:'Future Identity',performer:'Future performer'}],
 evidence:[{id:'wiki-rev-1',title:'Owned plot source',text:'Daniel and Jane flee the company after he takes its evidence. A future event is quarantined background.',url:'https://en.wikipedia.org/w/index.php?oldid=1',license:'CC BY-SA'}]};
const answer=()=>({characters:[{name:'Daniel Kellner',sceneRole:'The driver comforting Jane',cueIds:[0,1,2],frameIds:[0],sourceIds:['credits','wiki-rev-1'],basis:'story_and_scene',firstEstablishedSeconds:1198}],
 facts:[{text:'They are pursued over evidence Daniel took; his reassurance separates Jane from responsibility.',kind:'established',cueIds:[0,1,2],frameIds:[0],sourceIds:['wiki-rev-1'],revealSeconds:1198}],
 explanation:'Daniel and Jane are fleeing the company pursuing its stolen evidence, not merely reacting to noise.',unknowns:[]});
afterEach(()=>vi.restoreAllMocks());
describe('named source-bound player story',()=>{
 it('leaves room for tool/system context and a multimodal follow-up before compressing protocol 17',()=>{
  const current=liveSetup(TalkContextSchema.parse({companionVersion:17,recentProgress:[]}));
  const legacy=liveSetup(TalkContextSchema.parse({companionVersion:16,recentProgress:[]}));
  expect(current.contextWindowCompression).toEqual({triggerTokens:'24576',slidingWindow:{targetTokens:'16384'}});
  expect(legacy.contextWindowCompression.slidingWindow.targetTokens).toBe('8192');
 });
 it('retrieves references for a single Live pass without calling another inference model or certifying untimed research',()=>{
  const fetcher=vi.spyOn(globalThis,'fetch');const result=playerStoryResearch(request(),sources);
  expect(result.status).toBe('research_ready');expect(fetcher).not.toHaveBeenCalled();
  expect(result.independentResearch[0].id).toBe('wiki-rev-1');expect(result.scope).toContain('FUTURE'.toLowerCase());
  expect(result.mentionedCharacters).not.toContain('Future Identity');
  expect(result.dialogueCount).toBe(3);expect(result.transcriptComplete).toBe(true);
 });
 it('supports a name established by earlier story even when the current caption has no speaker label',()=>{
  const result=validateStoryUnderstanding(answer(),request(),sources);
  expect(result.characters[0].name).toBe('Daniel Kellner');expect(result.facts[0].cueIds).toContain(0);
 });
 it('canonicalizes a unique first-name answer without inventing another credited person',()=>{
  const value=answer();value.characters[0].name='Daniel';expect(validateStoryUnderstanding(value,request(),sources).characters[0].name).toBe('Daniel Kellner');
  value.characters[0].name='Kellner';expect(validateStoryUnderstanding(value,request(),sources).characters[0].name).toBe('Daniel Kellner');
  value.characters[0].name='Daniel Kellner';expect(()=>validateStoryUnderstanding(value,request(),{...sources,characters:[...sources.characters,{name:'Daniel Other',performer:'Other'}]})).not.toThrow();
  value.characters[0].name='Daniel';expect(()=>validateStoryUnderstanding(value,request(),{...sources,characters:[...sources.characters,{name:'Daniel Other',performer:'Other'}]})).toThrow();
  expect(validateStoryUnderstanding(value,request(),{...sources,characters:[{name:'Dr. Daniel Kellner',performer:'Credited'}]}).characters[0].name).toBe('Dr. Daniel Kellner');
 });
 it('allows an early identity to be corroborated by later already-viewed dialogue',()=>{
  const value=answer();value.characters[0].firstEstablishedSeconds=20;
  expect(validateStoryUnderstanding(value,request(),sources).characters[0].name).toBe('Daniel Kellner');
  value.characters[0].cueIds=[2];expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
 });
 it('retains independently valid claims while removing an unsupported claim and its prose',()=>{
  const value=answer();value.facts.push({...value.facts[0],frameIds:[99]});
  const result=validateStoryUnderstanding(value,request(),sources,true);
  expect(result.characters).toHaveLength(1);expect(result.facts).toHaveLength(1);expect(result.explanation).toBe('');
  expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
 });
 it('anchors an early provider clock to the actual cited insert without admitting future or invented references',()=>{
  const value=answer();
  value.characters[0].cueIds=[2];
  value.characters[0].firstEstablishedSeconds=19.55;
  value.facts[0].cueIds=[];
  value.facts[0].revealSeconds=19.58;
  const repaired=validateStoryUnderstanding(value,request(),sources,true);
  expect(repaired.characters[0].firstEstablishedSeconds).toBe(1195);
  expect(repaired.facts[0].revealSeconds).toBe(1198);
  expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
  value.facts[0].revealSeconds=1201;
  expect(validateStoryUnderstanding(value,request(),sources,true).facts).toHaveLength(0);
  value.facts[0].revealSeconds=19.58;
  value.facts[0].frameIds=[99];
  expect(validateStoryUnderstanding(value,request(),sources,true).facts).toHaveLength(0);
 });
 it('rejects an invented name rather than making a confident character guess',()=>{const value=answer();value.characters[0].name='Invented Name';expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();});
 it('rejects a cast-only binding without actual scene and earlier dialogue support',()=>{
  const value=answer();value.characters[0].frameIds=[];expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
  value.characters[0].frameIds=[0];value.characters[0].cueIds=[];expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
 });
 it('rejects invalid references, invented research IDs and later revelation times',()=>{
  for(const change of [(a:ReturnType<typeof answer>)=>{a.facts[0].cueIds=[99]},(a:ReturnType<typeof answer>)=>{a.facts[0].sourceIds=['fake-source']},(a:ReturnType<typeof answer>)=>{a.facts[0].revealSeconds=1201}]){
   const value=answer();change(value);expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
  }
 });
 it('rejects future frame/caption input before analysis and demands the exact TV episode',()=>{
  expect(StoryRequestSchema.safeParse({...request(),frames:[{seconds:1201,data:'/9j/AA=='}]}).success).toBe(false);
  expect(StoryRequestSchema.safeParse({...request(),dialogue:[[1201,1202,'Later secret']]}).success).toBe(false);
  expect(StoryRequestSchema.safeParse({...request(),kind:'tv'}).success).toBe(false);
 });
 it('keeps the scene-specific input budget bounded',()=>{
  expect(StoryRequestSchema.safeParse({...request(),dialogue:Array.from({length:400},()=>[1,2,'x'.repeat(320)])}).success).toBe(false);
 });
 it('exposes only already-mentioned canonical names when analysis is unavailable, without certifying a face',()=>{
  const result=limitedStoryContext(request(),sources);expect(result.characters).toEqual([]);
  expect(result.mentionedCharacters.map(c=>c.name)).toEqual(['Daniel Kellner','Jane Blankenship']);
  expect(JSON.stringify(result)).not.toContain('Future Identity');
 });
 it('compiles grounded scene memory exclusively via Gemini 4 Live across keys',async()=>{
  const q=request();q.dialogue=Array.from({length:40},(_,i)=>[i*4,i*4+2,`Earlier exchange ${i}: `+'evidence '.repeat(4)]);
  let capturedSetup:any;let capturedClient:any;
  const fetcher=vi.spyOn(globalThis,'fetch').mockImplementation(async()=>{
   const pair=new WebSocketPair();pair[1].accept();
   pair[1].addEventListener('message',event=>{
    const msg=JSON.parse(String(event.data));
    if(msg.setup){capturedSetup=msg.setup;pair[1].send(JSON.stringify({setupComplete:{}}));}
    if(msg.clientContent){capturedClient=msg.clientContent;pair[1].send(JSON.stringify({toolCall:{functionCalls:[{name:'compile_scene_memory',args:answer()}]}}));}
   });
   return new Response(null,{status:101,webSocket:pair[0]});
  });
  const result=await understandPlayerStory(q,sources,{GEMINI_API_KEY:'test-only',GEMINI_SCENE_MODEL:'gemini-4-live'} as RecommendationEnv);
  expect(result.status).toBe('grounded');expect((result as {provider?:string}).provider).toBe('gemini-4-live');
  expect(capturedSetup.model).toBe('models/gemini-4-live');
  expect(capturedSetup.generationConfig.responseModalities).toEqual(['AUDIO']);
  expect(capturedSetup.generationConfig.thinkingConfig).toEqual({thinkingLevel:'minimal'});
  expect(capturedSetup.tools[0].functionDeclarations[0]).toMatchObject({name:'compile_scene_memory',behavior:'BLOCKING'});
  expect(capturedSetup.systemInstruction.parts[0].text).toContain('Do not speak');
  const data=JSON.parse(capturedClient.turns[0].parts[0].text);
  expect(data.independentResearch[0].id).toBe('wiki-rev-1');expect(capturedClient.turns[0].parts[2].inlineData.mimeType).toBe('image/jpeg');
  expect(JSON.stringify(result)).not.toContain('quarantined background');expect(capturedSetup.systemInstruction.parts[0].text).toContain('past event revealed later');
  expect(fetcher).toHaveBeenCalledTimes(1);
 });
 it('defers compilation on a greeting without spending model inference',async()=>{
  const fetcher=vi.spyOn(globalThis,'fetch');
  const q=request();q.question='Hi';
  const result=await understandPlayerStory(q,sources,{GEMINI_API_KEY:'test-only'} as RecommendationEnv);
  expect(result.status).toBe('research_ready');expect((result as any).deferred).toBe(true);expect(fetcher).not.toHaveBeenCalled();
 });
 it('requires evidence for a premise correction and retains a specifically unresolved premise',()=>{
  const value={...answer(),premiseChecks:[{claim:'Jane is responsible',verdict:'contradicted',correction:'The reassurance denies her responsibility.',cueIds:[2],frameIds:[]}]};
  expect(validateStoryUnderstanding(value,request(),sources).premiseChecks[0].verdict).toBe('contradicted');
  value.premiseChecks[0].cueIds=[99];expect(()=>validateStoryUnderstanding(value,request(),sources)).toThrow();
  value.premiseChecks[0]={claim:'The offscreen person is an extra',verdict:'unresolved',correction:'No binding established.',cueIds:[],frameIds:[]};
  expect(validateStoryUnderstanding(value,request(),sources).premiseChecks[0].verdict).toBe('unresolved');
 });
 it('treats a real provider quota refusal as limited evidence, never a fabricated named answer',async()=>{
  vi.spyOn(globalThis,'fetch').mockResolvedValue(new Response('quota',{status:429}));
  const result=await understandPlayerStory(request(),sources,{GEMINI_API_KEY:'test-only'} as RecommendationEnv);
  expect(result.status).toBe('limited');expect(result.characters).toEqual([]);
 });
 it('reports a bounded provider failure without exposing future source text as scene knowledge',async()=>{
  vi.spyOn(globalThis,'fetch').mockRejectedValue(new DOMException('deadline','TimeoutError'));
  const result=await understandPlayerStory(request(),sources,{GEMINI_API_KEY:'test-only'} as RecommendationEnv);
  expect(result).toMatchObject({status:'limited',preferredFailure:'timeout'});
  expect(JSON.stringify(result)).not.toContain('quarantined background');
 });
 it('never invokes legacy Cloudflare vision even when AI binding is passed without Gemini keys',async()=>{
  const run=vi.fn();
  const q=request();q.frames=Array.from({length:4},(_,i)=>({seconds:1190+i,data:'/9j/AA=='}));
  const result=await understandPlayerStory(q,sources,{AI:{run}} as unknown as RecommendationEnv);
  expect(result.status).toBe('limited');expect(run).not.toHaveBeenCalled();
 });
 it('versions the new read-only capability without breaking the installed client contract',()=>{
  const setup=(version:number)=>liveSetup(TalkContextSchema.parse({companionVersion:version,recentProgress:[],stickyLanguage:true}));
  const action=(version:number)=>setup(version).tools[0].functionDeclarations.find(t=>t.name==='app_control')!.parameters.properties.action.enum;
  expect(action(16)).toContain('scene_story');expect(action(15)).not.toContain('scene_story');
  expect(setup(16).systemInstruction.parts[0].text).toContain('NAMED STORY UNDERSTANDING');
  expect(STORY_ANALYSIS_INSTRUCTIONS).toContain('what the pursuer wants');
  expect(STORY_ANALYSIS_INSTRUCTIONS).toContain('Resolve each requested role independently');
  expect(STORY_ANALYSIS_INSTRUCTIONS).toContain('not yet been established by this pause');
 });
});

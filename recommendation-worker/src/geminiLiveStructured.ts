import { configuredGeminiSlots, geminiProjectRequest, markGeminiUnavailable, type GeminiKeySlot } from './geminiKeys';
import { estimateGeminiInput } from './geminiQuota';
import type { RecommendationEnv } from './types';

const GEMINI_4_LIVE = 'gemini-4-live';

/** A single bounded tool return via Gemini 4 Live across all Gemini API keys.
 * Uses AUDIO response modality + outputAudioTranscription + NON_BLOCKING tool declaration + low thinking. */
export async function geminiLiveStructured(env: RecommendationEnv, instruction: string, parts: unknown[], schema: unknown): Promise<unknown> {
 const deadline = AbortSignal.timeout(14000);
 const url = 'https://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent';
 const excluded: GeminiKeySlot[] = [];
 let failure: unknown = Error('SCENE_UNAVAILABLE');
 const tokens = estimateGeminiInput(JSON.stringify({ instruction, parts, schema }));
 for (let attempt = 0; attempt < configuredGeminiSlots(env).length; attempt++) {
  const { response, keySlot } = await geminiProjectRequest(env, url, { headers: { Upgrade: 'websocket' }, signal: deadline, geminiInputTokens: tokens }, undefined, excluded);
  try {
   const socket = response.webSocket;
   if (!socket) { await response.body?.cancel(); throw Error('SCENE_HTTP_' + response.status); }
   return await structuredSocket(socket, deadline, instruction, parts, schema);
  } catch (error) {
   failure = error;
   const status = error instanceof Error ? Number(/^SCENE_HTTP_(429|503)$/.exec(error.message)?.[1]) : 0;
   if (!keySlot || !status || deadline.aborted) throw error;
   excluded.push(keySlot);
   await markGeminiUnavailable(env, keySlot, url, status);
   if (status === 429) await markGeminiUnavailable(env, keySlot, 'https://generativelanguage.googleapis.com/v1beta/auth_tokens', status);
  }
 }
 throw failure;
}

async function structuredSocket(socket:WebSocket,deadline:AbortSignal,instruction:string,parts:unknown[],schema:unknown):Promise<unknown>{
 // Live tool schemas use the OpenAPI type names, not responseJsonSchema.
 const toolSchema=(value:unknown):unknown=>{
  if(Array.isArray(value))return value.map(toolSchema);
  if(!value||typeof value!=='object')return value;
  return Object.fromEntries(Object.entries(value).map(([key,item])=>[key,key==='type'&&typeof item==='string'?item.toUpperCase():toolSchema(item)]));
 };
 return new Promise((resolve,reject)=>{
  let settled=false,bytes=0;
  const finish=(value?:unknown,error?:unknown)=>{
   if(settled)return;settled=true;deadline.removeEventListener('abort',aborted);
   socket.removeEventListener('message',message);socket.removeEventListener('close',closed);socket.removeEventListener('error',closed);
   try{socket.close(1000,'Scene complete');}catch{}
   if(error)reject(error);else resolve(value);
  };
  const aborted=()=>finish(undefined,deadline.reason);
  const closed=(event?:Event)=>{
   const close=event as CloseEvent|undefined;
   const quota=close?.code===4429||/quota|RESOURCE_EXHAUSTED/i.test(close?.reason||'');
   finish(undefined,Error(quota?'SCENE_HTTP_429':event?.type==='error'?'SCENE_HTTP_503':'SCENE_UNAVAILABLE'));
  };
  const message=async(event:MessageEvent)=>{try{
   const raw=typeof event.data==='string'?event.data:event.data instanceof Blob?await event.data.text():new TextDecoder().decode(event.data as ArrayBuffer);
   if(settled)return;bytes+=raw.length;if(bytes>128000)throw Error('RESPONSE_LIMIT');
   const packet=JSON.parse(raw);if(packet.error)throw Error('SCENE_HTTP_'+(packet.error.code||503));
   if(packet.setupComplete)socket.send(JSON.stringify({clientContent:{turns:[{role:'user',parts}],turnComplete:true}}));
   for(const call of packet.toolCall?.functionCalls||[])if(call.name==='compile_scene_memory'){finish(call.args);return;}
   // No repeated nudges/generation loops and no unvalidated prose fallback.
   if(packet.serverContent?.turnComplete)closed();
  }catch(error){finish(undefined,error);}};
  socket.addEventListener('message',message);socket.addEventListener('close',closed);socket.addEventListener('error',closed);
  deadline.addEventListener('abort',aborted,{once:true});socket.accept();
  if(deadline.aborted){aborted();return;}
  socket.send(JSON.stringify({setup:{model:`models/${GEMINI_4_LIVE}`,
   generationConfig:{responseModalities:['AUDIO'],maxOutputTokens:3072,thinkingConfig:{thinkingLevel:'low'}},
   outputAudioTranscription:{},
   systemInstruction:{parts:[{text:instruction+' Return the compiled result by calling compile_scene_memory exactly once. No extra tools or lookups.'}]},
   tools:[{functionDeclarations:[{name:'compile_scene_memory',description:'Return the evidence-linked scene memory and premise corrections.',behavior:'NON_BLOCKING',parameters:toolSchema(schema)}]}],
  }}));
 });
}

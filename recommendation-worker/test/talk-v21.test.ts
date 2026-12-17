import { describe, expect, it } from 'vitest';
import { talkChatRecommendationCount, talkRecommendationCount } from '../src/talkIntent';
import { TalkContextSchema } from '../src/talkEvidence';
import { liveSetup } from '../src/talkProviders';
import { conversationLiveInstructions } from '../src/talkConversation';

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

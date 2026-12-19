import { afterEach, describe, expect, it } from 'vitest';
import { preferFastGeminiSlots, recordGeminiLatency, resetGeminiLatencyForTest, type GeminiKeySlot } from '../src/geminiKeys';
import { duplexTools } from '../src/talkDuplex';

afterEach(() => resetGeminiLatencyForTest());

describe('Duplex tool schema declarations', () => {
 it('declares all nine lowercase tools and gates player-only actions on activePlayer', () => {
  const noPlayerTools = duplexTools(false);
  const playerTools = duplexTools(true);
  expect(noPlayerTools.map(t => t.name)).toEqual([
   'recommendations',
   'show_title_cards',
   'app_control',
   'viewing_context',
   'title_facts',
   'film_knowledge',
   'web_research',
   'aliflix_app',
   'remember_recommendations',
  ]);
  expect(noPlayerTools.every(t => t.type === 'function' && t.parameters.type === 'object')).toBe(true);
  const noPlayerActions = (noPlayerTools.find(t => t.name === 'app_control')!.parameters as { properties: { action: { enum: string[] } } }).properties.action.enum;
  const playerActions = (playerTools.find(t => t.name === 'app_control')!.parameters as { properties: { action: { enum: string[] } } }).properties.action.enum;
  expect(noPlayerActions).not.toContain('scene_recall');
  expect(noPlayerActions).not.toContain('scene_story');
  expect(playerActions).toContain('scene_recall');
  expect(playerActions).toContain('scene_story');
  expect(noPlayerTools.map(t => t.name)).not.toContain('scene_recall');
  expect(noPlayerTools.map(t => t.name)).not.toContain('player_control');
  expect(playerTools.map(t => t.name)).toEqual(expect.arrayContaining(['scene_recall', 'player_control']));
 });
});

describe('Gemini per-isolate EWMA latency tie-breaker', () => {
 it('preserves exact order when slots are unscored or fast, and demotes consistently slow slots', () => {
  const slots: GeminiKeySlot[] = ['primary', 'secondary', 'tertiary', 'hydrogen-a'];
  expect(preferFastGeminiSlots(slots)).toEqual(slots);

  // Single slow sample must not demote yet.
  recordGeminiLatency('primary', 4_000);
  expect(preferFastGeminiSlots(slots)).toEqual(slots);

  // Second slow sample pushes primary behind healthy/unscored slots.
  recordGeminiLatency('primary', 3_800);
  expect(preferFastGeminiSlots(slots)).toEqual(['secondary', 'tertiary', 'hydrogen-a', 'primary']);

  // Another slower slot orders after a moderately slow slot.
  recordGeminiLatency('secondary', 6_000);
  recordGeminiLatency('secondary', 6_000);
  expect(preferFastGeminiSlots(slots)).toEqual(['tertiary', 'hydrogen-a', 'primary', 'secondary']);
 });
});

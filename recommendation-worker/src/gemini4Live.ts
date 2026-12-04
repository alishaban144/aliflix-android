import { configuredGeminiSlots, geminiProjectRequest, hasGeminiCredentials, markGeminiUnavailable, type GeminiKeySlot } from './geminiKeys';
import { estimateGeminiInput } from './geminiQuota';
import type { RecommendationEnv } from './types';

export const GEMINI_4_LIVE_MODEL = 'gemini-4-live';
export const GEMINI_LIVE_WS_URL = 'https://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent';

export type Gemini4LiveThinkingLevel = 'low' | 'medium' | 'high';

export function cleanGeminiJsonText(raw: string): string {
  let cleaned = raw.trim();
  if (cleaned.startsWith('```json')) cleaned = cleaned.slice(7);
  else if (cleaned.startsWith('```')) cleaned = cleaned.slice(3);
  if (cleaned.endsWith('```')) cleaned = cleaned.slice(0, -3);
  return cleaned.trim();
}

export function toOpenApiSchema(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(toOpenApiSchema);
  if (!value || typeof value !== 'object') return value;
  const source = value as Record<string, unknown>;
  const allowed = new Set([
    'type', 'nullable', 'properties', 'items', 'required', 'enum', 'description',
    'minimum', 'maximum', 'minItems', 'maxItems', 'minLength', 'maxLength',
  ]);
  const out: Record<string, unknown> = {};
  for (const [key, item] of Object.entries(source)) {
    if (!allowed.has(key) || item === undefined) continue;
    if (key === 'nullable' && item !== true) continue;
    if (key === 'type') {
      if (Array.isArray(item)) {
        const nonNull = item.filter((v): v is string => typeof v === 'string' && v.toLowerCase() !== 'null');
        if (nonNull.length) out.type = nonNull[0].toUpperCase();
        if (item.some(v => typeof v === 'string' && v.toLowerCase() === 'null')) out.nullable = true;
      } else if (typeof item === 'string') {
        out.type = item.toUpperCase();
      }
    } else {
      out[key] = toOpenApiSchema(item);
    }
  }
  return out;
}

function balancedSlots(env: RecommendationEnv): GeminiKeySlot[] {
  const pool = configuredGeminiSlots(env);
  if (pool.length <= 1) return pool;
  const start = Math.floor(Math.random() * pool.length);
  return [...pool.slice(start), ...pool.slice(0, start)];
}

export class Gemini4LiveError extends Error {
  constructor(
    public readonly code: 'LIVE_QUOTA' | 'LIVE_UNAVAILABLE' | 'LIVE_INVALID_OUTPUT' | 'LIVE_ABORTED',
    public readonly status: number,
    message: string,
  ) {
    super(message);
    this.name = 'Gemini4LiveError';
  }
}

interface LiveSocketOptions {
  systemInstruction: string;
  parts: Array<Record<string, unknown>>;
  thinkingLevel?: Gemini4LiveThinkingLevel;
  maxOutputTokens?: number;
  responseModalities?: Array<'TEXT' | 'AUDIO'>;
  tools?: unknown[];
  signal: AbortSignal;
  onTextDelta?: (delta: string, accumulated: string) => void;
  onToolCall?: (calls: Array<{ name?: string; args?: unknown }>) => unknown | undefined;
  allowTextFallback?: boolean;
}

function runLiveSocket(
  socket: WebSocket,
  deadline: AbortSignal,
  opts: LiveSocketOptions,
): Promise<{ text: string; toolResult?: unknown }> {
  return new Promise((resolve, reject) => {
    let settled = false;
    let rawBytes = 0;
    let accumulated = '';
    let settledTool: unknown;

    const finish = (value?: { text: string; toolResult?: unknown }, error?: unknown) => {
      if (settled) return;
      settled = true;
      deadline.removeEventListener('abort', onAbort);
      socket.removeEventListener('message', onMessage);
      socket.removeEventListener('close', onClosed);
      socket.removeEventListener('error', onClosed);
      try { socket.close(1000, 'Complete'); } catch {}
      if (error !== undefined) reject(error);
      else resolve(value!);
    };

    const onAbort = () => finish(undefined, new Gemini4LiveError('LIVE_ABORTED', 499, 'Gemini 4 Live aborted'));

    const onClosed = (event?: Event) => {
      const close = event as CloseEvent | undefined;
      const reason = close?.reason || '';
      if (!settled) {
        console.warn(JSON.stringify({ event: 'gemini4_live_close', code: close?.code, reason: reason.slice(0, 180) }));
      }
      const quota = close?.code === 4429 || /quota|RESOURCE_EXHAUSTED|429/i.test(reason);
      finish(
        undefined,
        new Gemini4LiveError(
          quota ? 'LIVE_QUOTA' : 'LIVE_UNAVAILABLE',
          quota ? 429 : 503,
          reason || (quota ? 'Gemini 4 Live quota exhausted' : 'Gemini 4 Live socket closed'),
        ),
      );
    };

    const onMessage = async (event: MessageEvent) => {
      try {
        const raw = typeof event.data === 'string'
          ? event.data
          : event.data instanceof Blob
            ? await event.data.text()
            : new TextDecoder().decode(event.data as ArrayBuffer);
        if (settled) return;
        rawBytes += raw.length;
        if (rawBytes > 262_144) {
          throw new Gemini4LiveError('LIVE_UNAVAILABLE', 413, 'Gemini 4 Live response exceeded limit');
        }
        const packet = JSON.parse(raw) as {
          error?: { code?: number; status?: string; message?: string };
          setupComplete?: unknown;
          toolCall?: { functionCalls?: Array<{ name?: string; args?: unknown }> };
          serverContent?: {
            modelTurn?: { parts?: Array<{ text?: unknown; thought?: boolean }> };
            outputTranscription?: { text?: unknown };
            turnComplete?: boolean;
          };
        };

        if (packet.error) {
          const code = Number(packet.error.code || 503);
          const quota = code === 429 || packet.error.status === 'RESOURCE_EXHAUSTED';
          throw new Gemini4LiveError(
            quota ? 'LIVE_QUOTA' : 'LIVE_UNAVAILABLE',
            quota ? 429 : code >= 400 ? code : 503,
            packet.error.message || 'Gemini 4 Live error',
          );
        }

        if (packet.setupComplete) {
          socket.send(JSON.stringify({
            clientContent: {
              turns: [{ role: 'user', parts: opts.parts }],
              turnComplete: true,
            },
          }));
          return;
        }

        if (opts.onToolCall && packet.toolCall?.functionCalls?.length) {
          const handled = opts.onToolCall(packet.toolCall.functionCalls);
          if (handled !== undefined) {
            settledTool = handled;
            finish({ text: accumulated, toolResult: settledTool });
            return;
          }
        }

        const parts = packet.serverContent?.modelTurn?.parts;
        if (Array.isArray(parts)) {
          for (const part of parts) {
            if (!part.thought && typeof part.text === 'string' && part.text.length > 0) {
              accumulated += part.text;
              opts.onTextDelta?.(part.text, accumulated);
            }
          }
        }
        const tx = packet.serverContent?.outputTranscription?.text;
        if (typeof tx === 'string' && tx.length > 0 && !parts?.some(p => !p.thought && typeof p.text === 'string' && p.text.length > 0)) {
          accumulated += tx;
          opts.onTextDelta?.(tx, accumulated);
        }

        if (packet.serverContent?.turnComplete) {
          if (opts.onToolCall && settledTool === undefined && !(opts.allowTextFallback && accumulated.trim())) {
            throw new Gemini4LiveError('LIVE_INVALID_OUTPUT', 502, 'Gemini 4 Live turn finished without required tool call');
          }
          finish({ text: accumulated, toolResult: settledTool });
        }
      } catch (error) {
        finish(undefined, error);
      }
    };

    socket.addEventListener('message', onMessage);
    socket.addEventListener('close', onClosed);
    socket.addEventListener('error', onClosed);
    deadline.addEventListener('abort', onAbort, { once: true });
    socket.accept();
    if (deadline.aborted) {
      onAbort();
      return;
    }

    const responseModalities = opts.responseModalities ?? ['AUDIO'];
    const generationConfig: Record<string, unknown> = {
      responseModalities,
      maxOutputTokens: opts.maxOutputTokens ?? 2048,
    };
    if (opts.thinkingLevel) {
      generationConfig.thinkingConfig = { thinkingLevel: opts.thinkingLevel };
    }
    const setup: Record<string, unknown> = {
      model: `models/${GEMINI_4_LIVE_MODEL}`,
      generationConfig,
      systemInstruction: { parts: [{ text: opts.systemInstruction }] },
    };
    if (responseModalities.includes('AUDIO')) {
      setup.outputAudioTranscription = {};
    }
    if (opts.tools?.length) {
      setup.tools = opts.tools;
    }
    socket.send(JSON.stringify({ setup }));
  });
}

export async function raceGemini4LiveAcrossKeys<T>(
  env: RecommendationEnv,
  signal: AbortSignal,
  timeoutMs: number,
  inputTokens: number,
  runAttempt: (socket: WebSocket, attemptSignal: AbortSignal) => Promise<T>,
  hedgeDelayMs = 650,
): Promise<{ data: T; keySlot: GeminiKeySlot }> {
  if (!hasGeminiCredentials(env)) {
    throw new Gemini4LiveError('LIVE_UNAVAILABLE', 503, 'Gemini credentials not configured');
  }
  const slots = balancedSlots(env);
  const overallDeadline = AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]);
  const queue = [...slots];
  const controllers: AbortController[] = [];
  let keepController: AbortController | undefined;
  let lastError: unknown = new Gemini4LiveError('LIVE_UNAVAILABLE', 503, 'Gemini 4 Live unavailable');
  let stopped = false;

  const tryQueue = async (): Promise<{ data: T; keySlot: GeminiKeySlot; controller: AbortController }> => {
    while (queue.length && !stopped) {
      overallDeadline.throwIfAborted();
      const slot = queue.shift()!;
      const controller = new AbortController();
      controllers.push(controller);
      const attemptSignal = AbortSignal.any([overallDeadline, controller.signal]);
      try {
        const { response } = await geminiProjectRequest(
          env,
          GEMINI_LIVE_WS_URL,
          { headers: { Upgrade: 'websocket' }, signal: attemptSignal, geminiInputTokens: inputTokens },
          slot,
        );
        attemptSignal.throwIfAborted();
        if (!response.webSocket) {
          const status = response.status || 503;
          void response.body?.cancel().catch(() => undefined);
          lastError = new Gemini4LiveError(status === 429 ? 'LIVE_QUOTA' : 'LIVE_UNAVAILABLE', status, `Gemini 4 Live HTTP ${status}`);
          if ([401, 403, 408, 429].includes(status) || status >= 500) {
            await markGeminiUnavailable(env, slot, GEMINI_LIVE_WS_URL, status);
          }
          if (![401, 403, 408, 429].includes(status) && status < 500) {
            stopped = true;
            throw lastError;
          }
          continue;
        }
        const data = await runAttempt(response.webSocket, attemptSignal);
        attemptSignal.throwIfAborted();
        stopped = true;
        return { data, keySlot: slot, controller };
      } catch (error) {
        if (signal.aborted) throw error;
        lastError = error;
        if (error instanceof Gemini4LiveError && (error.status === 429 || error.status >= 500 || error.status === 401 || error.status === 403)) {
          await markGeminiUnavailable(env, slot, GEMINI_LIVE_WS_URL, error.status);
          if (error.status === 429) {
            await markGeminiUnavailable(env, slot, 'https://generativelanguage.googleapis.com/v1beta/auth_tokens', 429);
          }
        }
      }
    }
    throw lastError;
  };

  let hedgeTimer: ReturnType<typeof setTimeout> | undefined;
  let releaseHedge: (() => void) | undefined;
  const attempts: Array<Promise<{ data: T; keySlot: GeminiKeySlot; controller: AbortController }>> = [tryQueue()];
  if (slots.length > 1) {
    attempts.push(
      (hedgeDelayMs > 0
        ? new Promise<void>(resolve => {
            releaseHedge = resolve;
            hedgeTimer = setTimeout(resolve, hedgeDelayMs);
          })
        : Promise.resolve()
      ).then(tryQueue),
    );
  }

  try {
    const winner = await Promise.any(attempts);
    keepController = winner.controller;
    return { data: winner.data, keySlot: winner.keySlot };
  } catch (error) {
    if (signal.aborted) throw signal.reason ?? error;
    const raw = lastError ?? (error instanceof AggregateError ? error.errors[0] ?? error : error);
    if (raw instanceof Gemini4LiveError) throw raw;
    throw new Gemini4LiveError('LIVE_UNAVAILABLE', 503, raw instanceof Error ? raw.message : 'Gemini 4 Live failed');
  } finally {
    stopped = true;
    if (hedgeTimer !== undefined) clearTimeout(hedgeTimer);
    releaseHedge?.();
    for (const c of controllers) {
      if (c !== keepController) c.abort();
    }
  }
}

export async function gemini4LiveText(
  env: RecommendationEnv,
  opts: {
    systemInstruction: string;
    parts: Array<Record<string, unknown>>;
    thinkingLevel?: Gemini4LiveThinkingLevel;
    maxOutputTokens?: number;
    timeoutMs?: number;
    signal: AbortSignal;
    onTextDelta?: (delta: string, accumulated: string) => void;
  },
): Promise<{ text: string; keySlot: GeminiKeySlot }> {
  const inputTokens = estimateGeminiInput(JSON.stringify({ system: opts.systemInstruction, parts: opts.parts }));
  const result = await raceGemini4LiveAcrossKeys(
    env,
    opts.signal,
    opts.timeoutMs ?? 15_000,
    inputTokens,
    (socket, attemptSignal) =>
      runLiveSocket(socket, attemptSignal, {
        systemInstruction: opts.systemInstruction,
        parts: opts.parts,
        thinkingLevel: opts.thinkingLevel,
        maxOutputTokens: opts.maxOutputTokens ?? 2048,
        responseModalities: ['AUDIO'],
        signal: attemptSignal,
        onTextDelta: opts.onTextDelta,
      }),
  );
  return { text: result.data.text, keySlot: result.keySlot };
}

export async function gemini4LiveJson<T>(
  env: RecommendationEnv,
  opts: {
    systemInstruction: string;
    parts: Array<Record<string, unknown>>;
    parse: (raw: unknown) => T;
    schema?: unknown;
    thinkingLevel?: Gemini4LiveThinkingLevel;
    maxOutputTokens?: number;
    timeoutMs?: number;
    signal: AbortSignal;
  },
): Promise<{ data: T; keySlot: GeminiKeySlot }> {
  const openApiSchema = opts.schema ? (toOpenApiSchema(opts.schema) as Record<string, unknown>) : undefined;
  const useTypedObjectTool = Boolean(openApiSchema && openApiSchema.type === 'OBJECT' && openApiSchema.properties);
  const toolParameters = useTypedObjectTool
    ? openApiSchema
    : {
        type: 'OBJECT',
        properties: { json: { type: 'STRING', description: 'Valid serialized JSON payload matching the requested structure.' } },
        required: ['json'],
      };
  const inputTokens = estimateGeminiInput(JSON.stringify({ system: opts.systemInstruction, parts: opts.parts }));
  return raceGemini4LiveAcrossKeys(
    env,
    opts.signal,
    opts.timeoutMs ?? 16_000,
    inputTokens,
    async (socket, attemptSignal) => {
      const res = await runLiveSocket(socket, attemptSignal, {
        systemInstruction: `${opts.systemInstruction}\nReturn the final answer immediately by calling submit_json once. Do not speak.`,
        parts: opts.parts,
        thinkingLevel: opts.thinkingLevel,
        maxOutputTokens: opts.maxOutputTokens ?? 4096,
        responseModalities: ['AUDIO'],
        tools: [{
          functionDeclarations: [{
            name: 'submit_json',
            description: 'Return the final structured JSON result immediately.',
            behavior: 'NON_BLOCKING',
            parameters: toolParameters,
          }],
        }],
        onToolCall: calls => {
          const args = calls.find(c => c.name === 'submit_json')?.args;
          return args !== undefined ? args : undefined;
        },
        allowTextFallback: true,
        signal: attemptSignal,
      });
      let decoded: unknown;
      if (res.toolResult !== undefined) {
        if (!useTypedObjectTool && res.toolResult && typeof res.toolResult === 'object' && 'json' in (res.toolResult as Record<string, unknown>)) {
          const jsonStr = String((res.toolResult as { json?: unknown }).json ?? '');
          decoded = JSON.parse(cleanGeminiJsonText(jsonStr));
        } else {
          decoded = res.toolResult;
        }
      } else {
        const cleaned = cleanGeminiJsonText(res.text);
        try {
          decoded = JSON.parse(cleaned);
        } catch {
          const objMatch = /\{[\s\S]*\}/.exec(cleaned);
          const arrMatch = /\[[\s\S]*\]/.exec(cleaned);
          const snippet = objMatch?.[0] ?? arrMatch?.[0];
          if (!snippet) {
            throw new Gemini4LiveError('LIVE_INVALID_OUTPUT', 502, 'Gemini 4 Live did not return JSON');
          }
          decoded = JSON.parse(snippet);
        }
      }
      return opts.parse(decoded);
    },
  );
}

export async function gemini4LiveTool<T>(
  env: RecommendationEnv,
  opts: {
    systemInstruction: string;
    parts: Array<Record<string, unknown>>;
    toolName: string;
    toolDescription: string;
    parameters: unknown;
    thinkingLevel?: Gemini4LiveThinkingLevel;
    maxOutputTokens?: number;
    timeoutMs?: number;
    responseModalities?: Array<'TEXT' | 'AUDIO'>;
    signal: AbortSignal;
  },
): Promise<{ args: T; keySlot: GeminiKeySlot }> {
  const inputTokens = estimateGeminiInput(JSON.stringify({ system: opts.systemInstruction, parts: opts.parts }));
  const res = await raceGemini4LiveAcrossKeys(
    env,
    opts.signal,
    opts.timeoutMs ?? 14_000,
    inputTokens,
    async (socket, attemptSignal) => {
      const out = await runLiveSocket(socket, attemptSignal, {
        systemInstruction: opts.systemInstruction,
        parts: opts.parts,
        thinkingLevel: opts.thinkingLevel,
        maxOutputTokens: opts.maxOutputTokens ?? 3072,
        responseModalities: opts.responseModalities ?? ['AUDIO'],
        tools: [{
          functionDeclarations: [{
            name: opts.toolName,
            description: opts.toolDescription,
            behavior: 'NON_BLOCKING',
            parameters: opts.parameters,
          }],
        }],
        signal: attemptSignal,
        onToolCall: calls => calls.find(c => c.name === opts.toolName)?.args,
      });
      return out.toolResult as T;
    },
  );
  return { args: res.data, keySlot: res.keySlot };
}

/** Extracts complete top-level JSON objects from a streaming buffer as soon as their closing '}' arrives. */
export function extractCompletedJsonObjects(buffer: string, fromOffset = 0): { objects: unknown[]; nextOffset: number } {
  const objects: unknown[] = [];
  let inString = false;
  let escaped = false;
  let depth = 0;
  let objStart = -1;
  let lastConsumed = fromOffset;

  for (let i = fromOffset; i < buffer.length; i++) {
    const ch = buffer[i];
    if (inString) {
      if (escaped) {
        escaped = false;
      } else if (ch === '\\') {
        escaped = true;
      } else if (ch === '"') {
        inString = false;
      }
      continue;
    }
    if (ch === '"') {
      inString = true;
      continue;
    }
    if (ch === '{') {
      if (depth === 0) objStart = i;
      depth++;
    } else if (ch === '}') {
      if (depth > 0) depth--;
      if (depth === 0 && objStart >= 0) {
        const candidateStr = buffer.slice(objStart, i + 1);
        try {
          const parsed = JSON.parse(candidateStr);
          // Skip an outer wrapper object {"candidates": [...]} if streamed; parse leaf pick objects
          if (parsed && typeof parsed === 'object' && !Array.isArray(parsed) && 'title' in parsed) {
            objects.push(parsed);
          } else if (parsed && typeof parsed === 'object' && Array.isArray((parsed as { candidates?: unknown[] }).candidates)) {
            for (const item of (parsed as { candidates: unknown[] }).candidates) objects.push(item);
          }
          lastConsumed = i + 1;
        } catch {
          // Ignore malformed chunk; wait for full JSON at turn end if needed
        }
        objStart = -1;
      }
    }
  }
  return { objects, nextOffset: lastConsumed };
}

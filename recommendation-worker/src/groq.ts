import { EDITORIAL_RECOMMENDATIONS_PROMPT } from './prompts';
import {
  DESCRIBE_RECOMMENDATIONS_PROMPT,
  INTERPRET_V3_PROMPT,
  SIMILAR_RECOMMENDATIONS_PROMPT,
  VERIFY_PREMISE_PROMPT,
  VERIFY_SIMILARITY_PROMPT,
} from './prompts';
import {
  GeminiDescribeJsonSchema,
  GeminiDescribeResponseSchema,
  GeminiIntentJsonSchema,
  GeminiIntentResponseSchema,
  GeminiPremiseAssessmentJsonSchema,
  GeminiPremiseAssessmentResponseSchema,
} from './schemas';
import {
  DescribeRecommendation,
  InterpretedIntent,
  MediaType,
  PremiseAssessment,
  PremiseCandidateDocument,
  RecommendationEnv,
  ServiceError,
  SimilarAnchorDocument,
} from './types';
import { z, ZodError } from 'zod';

const GROQ_API_URL = 'https://api.groq.com/openai/v1/chat/completions';
export const GROQ_MODEL = 'openai/gpt-oss-120b';
export const GROQ_TIMEOUT_MS = 24_000;
// GPT-OSS 120B counts hidden reasoning tokens inside max_completion_tokens.
// These ceilings cover the compact JSON contracts plus low-effort reasoning
// for the generation and verification calls in one interactive search.
export const GROQ_MAX_OUTPUT_TOKENS = 4_096;
export const GROQ_VERIFICATION_MAX_OUTPUT_TOKENS = 3_072;

const EMPTY_FILTERS = {
  originCountries: [], includedGenres: [], excludedGenres: [], productionCompanyIds: [], excludedTmdbIds: [], excludedTitles: [],
};

interface GroqChatCompletionResponse {
  choices?: Array<{
    finish_reason?: string;
    message?: { content?: unknown; refusal?: string | null };
  }>;
}

function strictJsonSchema(schema: unknown): unknown {
  if (Array.isArray(schema)) return schema.map(strictJsonSchema);
  if (!schema || typeof schema !== 'object') return schema;
  const source = schema as Record<string, unknown>;
  const converted: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(source)) {
    if (key === 'nullable') continue;
    converted[key] = key === 'type' && typeof value === 'string'
      ? value.toLowerCase()
      : strictJsonSchema(value);
  }
  if (source.nullable === true && typeof converted.type === 'string') {
    converted.type = [converted.type, 'null'];
  }
  if (converted.type === 'object' && converted.properties && typeof converted.properties === 'object') {
    converted.additionalProperties = false;
    converted.required = Object.keys(converted.properties as Record<string, unknown>);
  }
  return converted;
}

function cleanJsonText(raw: string): string {
  let cleaned = raw.trim();
  if (cleaned.startsWith('```json')) cleaned = cleaned.slice(7);
  else if (cleaned.startsWith('```')) cleaned = cleaned.slice(3);
  if (cleaned.endsWith('```')) cleaned = cleaned.slice(0, -3);
  return cleaned.trim();
}

function parseGroqOutput<T>(operation: string, parse: () => T): T {
  try {
    return parse();
  } catch (error) {
    console.warn(JSON.stringify({
      event: 'groq_schema_validation_failed',
      provider: 'groq',
      model: GROQ_MODEL,
      operation,
      error: error instanceof ZodError ? error.issues.slice(0, 4) : String(error),
    }));
    throw new ServiceError('GROQ_UNAVAILABLE', 'Groq returned invalid structured output.', 502, true);
  }
}

function boundAssessmentReasons(data: unknown): unknown {
  if (!data || typeof data !== 'object') return data;
  const source = data as { assessments?: unknown };
  if (!Array.isArray(source.assessments)) return data;
  return {
    ...source,
    assessments: source.assessments.map(assessment => {
      if (!assessment || typeof assessment !== 'object') return assessment;
      const item = assessment as Record<string, unknown>;
      if (typeof item.reason !== 'string' || item.reason.length <= 180) return item;
      const bounded = item.reason.slice(0, 180);
      const lastSpace = bounded.lastIndexOf(' ');
      return { ...item, reason: (lastSpace >= 120 ? bounded.slice(0, lastSpace) : bounded).trim() };
    }),
  };
}

function compactVerificationCandidates(candidates: PremiseCandidateDocument[]): Array<{
  index: number;
  title: string;
  originalTitle?: string;
  releaseYear?: number;
  overview: string;
  genres: string[];
  keywords: string[];
}> {
  return candidates.map(candidate => ({
    index: candidate.index,
    title: candidate.title,
    ...(candidate.originalTitle && candidate.originalTitle !== candidate.title
      ? { originalTitle: candidate.originalTitle }
      : {}),
    ...(candidate.releaseYear ? { releaseYear: candidate.releaseYear } : {}),
    overview: candidate.overview.slice(0, 400),
    genres: candidate.genres,
    keywords: candidate.keywords.slice(0, 6),
  }));
}

function assessmentJsonSchema(candidateCount: number): unknown {
  return {
    ...GeminiPremiseAssessmentJsonSchema,
    properties: {
      ...GeminiPremiseAssessmentJsonSchema.properties,
      assessments: {
        ...GeminiPremiseAssessmentJsonSchema.properties.assessments,
        minItems: candidateCount,
        maxItems: candidateCount,
      },
    },
  };
}

function alignAssessmentsToCandidateOrder(
  assessments: PremiseAssessment[],
  candidates: PremiseCandidateDocument[],
): PremiseAssessment[] {
  return assessments.slice(0, candidates.length).map((assessment, position) => ({
    ...assessment,
    // GPT-OSS can satisfy the fixed-size schema while repeating or inventing
    // index values. The response contract is positional, so restore the
    // authoritative index from the candidate array before the engine joins it.
    index: candidates[position].index,
  }));
}

async function groqStructuredContent<T>(
  env: RecommendationEnv,
  systemInstruction: string,
  input: unknown,
  schema: unknown,
  schemaName: string,
  operation: string,
  maxOutputTokens = GROQ_MAX_OUTPUT_TOKENS,
  reasoningEffort: 'low' | 'medium' | 'high' = 'low',
  temperature = 0.6,
): Promise<T> {
  if (!env.GROQ_API_KEY) {
    throw new ServiceError(
      'GROQ_NOT_CONFIGURED',
      'Groq is not configured on the recommendation service yet.',
      503,
      false,
    );
  }

  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), GROQ_TIMEOUT_MS);
  const startedAt = Date.now();
  try {
    const response = await fetch(GROQ_API_URL, {
      method: 'POST',
      headers: {
        authorization: `Bearer ${env.GROQ_API_KEY}`,
        'content-type': 'application/json',
      },
      body: JSON.stringify({
        model: GROQ_MODEL,
        // GPT-OSS reasons in-band. Keep every instruction in one user message
        // and hide reasoning so the strict schema-constrained content is the
        // only output. Groq rejects reasoning_format for GPT-OSS models.
        messages: [{
          role: 'user',
          content: `${systemInstruction}\n\nInput JSON:\n${JSON.stringify(input)}`,
        }],
        response_format: {
          type: 'json_schema',
          json_schema: {
            name: schemaName,
            strict: true,
            schema: strictJsonSchema(schema),
          },
        },
        reasoning_effort: reasoningEffort,
        include_reasoning: false,
        temperature,
        max_completion_tokens: maxOutputTokens,
      }),
      signal: controller.signal,
    });

    if (!response.ok) {
      const retryable = response.status === 408 || response.status === 429 || response.status >= 500;
      const providerError = await response.json().catch(() => undefined) as {
        error?: { code?: string; type?: string; message?: string };
      } | undefined;
      const providerCode = providerError?.error?.code;
      const providerType = providerError?.error?.type;
      const quotaExhausted = providerCode === 'insufficient_quota'
        || providerType === 'insufficient_quota'
        || /^insufficient_quota$/.test(providerCode || '');
      console.warn(JSON.stringify({
        event: 'groq_request_failed',
        provider: 'groq',
        model: GROQ_MODEL,
        operation,
        status: response.status,
        providerCode,
        providerType,
        providerMessage: providerError?.error?.message?.slice(0, 300),
        retryAfter: response.headers.get('retry-after'),
        remainingTokens: response.headers.get('x-ratelimit-remaining-tokens'),
        resetTokens: response.headers.get('x-ratelimit-reset-tokens'),
        retryable,
        elapsedMs: Date.now() - startedAt,
      }));
      // Configuration/authentication failures are permanent for this deploy;
      // never present them as a temporary outage the user should keep retrying.
      if (response.status === 401 || response.status === 403) {
        throw new ServiceError('GROQ_AUTH_FAILED', 'Groq rejected the recommendation service credentials.', 502, false);
      }
      if (quotaExhausted) {
        throw new ServiceError('GROQ_QUOTA_EXCEEDED', 'The Groq project quota is exhausted.', 503, false);
      }
      throw new ServiceError(
        'GROQ_UNAVAILABLE',
        retryable ? 'Groq is temporarily unavailable. Please try again.' : 'Groq rejected the recommendation request.',
        retryable ? 503 : 502,
        retryable,
      );
    }

    console.log(JSON.stringify({
      event: 'groq_request_completed',
      provider: 'groq',
      model: GROQ_MODEL,
      operation,
      elapsedMs: Date.now() - startedAt,
      remainingTokens: response.headers.get('x-ratelimit-remaining-tokens'),
      resetTokens: response.headers.get('x-ratelimit-reset-tokens'),
    }));
    const data = await response.json() as GroqChatCompletionResponse;
    const choice = data.choices?.[0];
    const text = choice?.message?.content;
    if (choice?.message?.refusal) {
      throw new ServiceError('GROQ_UNAVAILABLE', 'Groq could not complete this recommendation request.', 502, false);
    }
    if (typeof text !== 'string' || !text.trim()) {
      throw new ServiceError(
        'GROQ_UNAVAILABLE',
        `Groq returned no structured output (${choice?.finish_reason || 'unknown'})`,
        502,
        true,
      );
    }
    try {
      return JSON.parse(cleanJsonText(text)) as T;
    } catch (error) {
      console.warn(JSON.stringify({
        event: 'groq_json_parse_failed',
        provider: 'groq',
        model: GROQ_MODEL,
        operation,
        finishReason: choice?.finish_reason,
        error: error instanceof Error ? error.message : String(error),
      }));
      throw new ServiceError('GROQ_UNAVAILABLE', 'Groq returned malformed structured output.', 502, true);
    }
  } catch (error) {
    if (error instanceof ServiceError) throw error;
    if (error instanceof DOMException && error.name === 'AbortError') {
      throw new ServiceError('GROQ_UNAVAILABLE', `Groq ${operation} timed out`, 504, true);
    }
    console.warn(JSON.stringify({
      event: 'groq_network_failed',
      provider: 'groq',
      model: GROQ_MODEL,
      operation,
      error: error instanceof Error ? error.message.slice(0, 300) : String(error),
    }));
    throw new ServiceError('GROQ_UNAVAILABLE', 'Groq request failed.', 503, true);
  } finally {
    clearTimeout(timeout);
  }
}

export async function interpretQueryWithGroq(
  env: RecommendationEnv,
  query: string,
  mediaType: MediaType,
): Promise<InterpretedIntent> {
  if (!query.trim()) {
    return {
      hardFilters: { ...EMPTY_FILTERS }, requiredConceptGroups: [], softConcepts: [], excludedConcepts: [],
      excludedKeywords: [], crewNames: [], castNames: [], studioNames: [], certifications: [],
      genreHints: [], toneAndMood: [], broadSearchPhrases: [],
    };
  }
  const data = await groqStructuredContent<unknown>(
    env,
    INTERPRET_V3_PROMPT,
    { query, authoritativeMediaType: mediaType },
    GeminiIntentJsonSchema,
    'recommendation_intent',
    'query interpretation',
    4_096,
  );
  return parseGroqOutput('query interpretation', () => GeminiIntentResponseSchema.parse(data));
}

export async function recommendDescribeTitlesWithGroq(
  env: RecommendationEnv,
  query: string,
  mediaType: MediaType,
  explicitFilters: unknown,
  excludedTitles: string[] = [],
  targetCount = 20,
): Promise<DescribeRecommendation[]> {
  const data = await groqStructuredContent<unknown>(
    env,
    EDITORIAL_RECOMMENDATIONS_PROMPT,
    {
      query,
      currentDate: new Date().toISOString().slice(0, 10),
      authoritativeMediaType: mediaType,
      explicitFilters,
      targetCount: Math.min(20, Math.max(1, targetCount)),
      expansionPass: excludedTitles.length > 0,
      excludedTitles,
    },
    GeminiDescribeJsonSchema,
    'describe_recommendations',
    'Describe candidate generation',
  );
  return uniqueRecommendations(parseGroqOutput(
    'Describe candidate generation',
    () => GeminiDescribeResponseSchema.parse(data),
  ).recommendations);
}

export async function recommendSimilarTitlesWithGroq(
  env: RecommendationEnv,
  anchors: SimilarAnchorDocument[],
  mediaType: MediaType,
  refinement: string,
  explicitFilters: unknown,
  excludedTitles: string[] = [],
  targetCount = 20,
): Promise<DescribeRecommendation[]> {
  const data = await groqStructuredContent<unknown>(
    env,
    EDITORIAL_RECOMMENDATIONS_PROMPT,
    {
      anchors,
      currentDate: new Date().toISOString().slice(0, 10),
      authoritativeMediaType: mediaType,
      refinement,
      explicitFilters,
      targetCount: Math.min(20, Math.max(1, targetCount)),
      expansionPass: excludedTitles.length > 0,
      excludedTitles,
    },
    GeminiDescribeJsonSchema,
    'similar_recommendations',
    'Similar candidate generation',
  );
  return uniqueRecommendations(parseGroqOutput(
    'Similar candidate generation',
    () => GeminiDescribeResponseSchema.parse(data),
  ).recommendations);
}

function uniqueRecommendations(items: DescribeRecommendation[]): DescribeRecommendation[] {
  const seen = new Set<string>();
  return items.filter(item => {
    const key = `${item.title.toLocaleLowerCase()}:${item.releaseYear}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

export async function assessPremiseCandidatesWithGroq(
  env: RecommendationEnv,
  query: string,
  mediaType: MediaType,
  requiredConceptGroups: InterpretedIntent['requiredConceptGroups'],
  candidates: PremiseCandidateDocument[],
): Promise<PremiseAssessment[]> {
  if (!candidates.length) return [];
  const data = await groqStructuredContent<unknown>(
    env,
    VERIFY_PREMISE_PROMPT,
    {
      query,
      authoritativeMediaType: mediaType,
      requiredConceptGroups: requiredConceptGroups.map((group, index) => ({
        index, label: group.label, synonyms: group.synonyms,
      })),
      candidates: compactVerificationCandidates(candidates),
    },
    assessmentJsonSchema(candidates.length),
    'premise_assessments',
    'premise verification',
    GROQ_VERIFICATION_MAX_OUTPUT_TOKENS,
    'low',
    0.5,
  );
  const validIndexes = new Set(candidates.map(candidate => candidate.index));
  const assessments = parseGroqOutput(
    'premise verification',
    () => GeminiPremiseAssessmentResponseSchema.parse(boundAssessmentReasons(data)),
  ).assessments;
  return alignAssessmentsToCandidateOrder(assessments, candidates)
    .filter(assessment => validIndexes.has(assessment.index));
}

const GroqFastPicksSchema = z.object({
  candidates: z.array(z.object({
    title: z.string().trim().min(1).max(180),
    year: z.number().int().min(1870).max(2200),
    why: z.string().trim().min(1).max(180),
  })).max(24),
});

const GroqFastPicksJsonSchema = {
  type: 'OBJECT',
  properties: {
    candidates: {
      type: 'ARRAY',
      items: {
        type: 'OBJECT',
        properties: {
          title: { type: 'STRING' },
          year: { type: 'INTEGER' },
          why: { type: 'STRING' },
        },
        required: ['title', 'year', 'why'],
      },
    },
  },
  required: ['candidates'],
};

/** Fast fallback curator using Groq when every Gemini 4 Live slot fails or times out. */
export async function groqFastPicks(
  env: RecommendationEnv,
  input: Record<string, unknown>,
  signal: AbortSignal,
): Promise<Array<{ title: string; year: number; why: string }>> {
  if (!env.GROQ_API_KEY) {
    throw new ServiceError('GROQ_NOT_CONFIGURED', 'Groq is not configured.', 503, false);
  }
  const count = Math.min(24, Math.max(1, Number(input.count) || 12));
  const timeout = AbortSignal.any([signal, AbortSignal.timeout(9_000)]);
  const response = await fetch(GROQ_API_URL, {
    method: 'POST',
    headers: {
      authorization: `Bearer ${env.GROQ_API_KEY}`,
      'content-type': 'application/json',
    },
    body: JSON.stringify({
      model: GROQ_MODEL,
      messages: [{
        role: 'user',
        content:
          "You are Aliflix's cinema and television curator. Return real, released films or TV series matching the complete viewer request (mediaType, tone, era, setting, exclusions). " +
          'Strictly honor filters.minimumYear and filters.maximumYear — never substitute older titles when asked for a specific year or currentDate year; prioritize catalogueCandidates and sources for recent releases. ' +
          'For Similar, prioritize closest creative/narrative/tonal matches and exclude anchors. Never repeat alreadySelected or excludedTitles. ' +
          `Aim for at least ${count} distinct titles. Each item needs canonical title, integer release year, and a crisp spoiler-free 4-8 word hook in the viewer's language.\n\nInput JSON:\n${JSON.stringify({ ...input, requestedCount: count })}`,
      }],
      response_format: {
        type: 'json_schema',
        json_schema: {
          name: 'fast_picks',
          strict: true,
          schema: strictJsonSchema(GroqFastPicksJsonSchema),
        },
      },
      reasoning_effort: 'low',
      include_reasoning: false,
      temperature: 0.6,
      max_completion_tokens: Math.min(2_800, Math.max(900, count * 140)),
    }),
    signal: timeout,
  });
  if (!response.ok) {
    throw new ServiceError('GROQ_UNAVAILABLE', 'Groq fallback unavailable.', 503, true);
  }
  const body = await response.json() as GroqChatCompletionResponse;
  const content = body.choices?.[0]?.message?.content;
  if (typeof content !== 'string') {
    throw new ServiceError('GROQ_UNAVAILABLE', 'Groq returned empty picks.', 502, true);
  }
  const parsed = GroqFastPicksSchema.parse(JSON.parse(cleanJsonText(content)));
  const seen = new Set<string>();
  return parsed.candidates.filter(item => {
    const key = `${item.title.toLowerCase()}:${item.year}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

export async function assessSimilarCandidatesWithGroq(
  env: RecommendationEnv,
  anchors: SimilarAnchorDocument[],
  refinement: string,
  mediaType: MediaType,
  candidates: PremiseCandidateDocument[],
): Promise<PremiseAssessment[]> {
  if (!candidates.length) return [];
  const data = await groqStructuredContent<unknown>(
    env,
    VERIFY_SIMILARITY_PROMPT,
    {
      anchors,
      refinement,
      authoritativeMediaType: mediaType,
      candidates: compactVerificationCandidates(candidates),
    },
    assessmentJsonSchema(candidates.length),
    'similarity_assessments',
    'similarity verification',
    GROQ_VERIFICATION_MAX_OUTPUT_TOKENS,
    'low',
    0.5,
  );
  const validIndexes = new Set(candidates.map(candidate => candidate.index));
  const assessments = parseGroqOutput(
    'similarity verification',
    () => GeminiPremiseAssessmentResponseSchema.parse(boundAssessmentReasons(data)),
  ).assessments;
  return alignAssessmentsToCandidateOrder(assessments, candidates)
    .filter(assessment => validIndexes.has(assessment.index));
}

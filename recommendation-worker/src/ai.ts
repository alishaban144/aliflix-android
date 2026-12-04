import {
  assessPremiseCandidates,
  assessSimilarCandidates,
  fallbackIntentFromQuery,
  interpretQuery as interpretQueryWithGemini,
  recommendDescribeTitles as recommendDescribeTitlesWithGemini,
  recommendSimilarTitles as recommendSimilarTitlesWithGemini,
} from './gemini';
import {
  GeminiAiModel,
  RecommendationAiModel,
  RecommendationEnv,
  ServiceError,
} from './types';

export { embedForSearch } from './gemini';
export { fallbackIntentFromQuery };

export const DEFAULT_AI_MODEL: RecommendationAiModel = 'gemini-4-live';

export function selectedAiModel(env: RecommendationEnv): RecommendationAiModel {
  const configured = env.AI_GENERATION_MODEL || env.GEMINI_GENERATION_MODEL;
  return configured === 'gemini-4-live' ? configured : DEFAULT_AI_MODEL;
}

export function isCloudflareAiModel(_model: RecommendationAiModel): boolean {
  return false;
}

export function isGroqAiModel(_model: RecommendationAiModel): boolean {
  return false;
}

export function aiProviderName(_model: RecommendationAiModel): 'gemini' {
  return 'gemini';
}

export function isRetryableAiProviderError(error: unknown): error is ServiceError {
  return error instanceof ServiceError
    && error.retryable
    && error.code === 'GEMINI_UNAVAILABLE';
}

function geminiEnv(env: RecommendationEnv): RecommendationEnv {
  return { ...env, GEMINI_GENERATION_MODEL: selectedAiModel(env) as GeminiAiModel };
}

export async function interpretQuery(...args: Parameters<typeof interpretQueryWithGemini>) {
  return interpretQueryWithGemini(...([geminiEnv(args[0]), ...args.slice(1)] as typeof args));
}

export async function recommendDescribeTitles(...args: Parameters<typeof recommendDescribeTitlesWithGemini>) {
  return recommendDescribeTitlesWithGemini(...([geminiEnv(args[0]), ...args.slice(1)] as typeof args));
}

export async function recommendSimilarTitles(...args: Parameters<typeof recommendSimilarTitlesWithGemini>) {
  return recommendSimilarTitlesWithGemini(...([geminiEnv(args[0]), ...args.slice(1)] as typeof args));
}

export async function assessRecommendationPremise(...args: Parameters<typeof assessPremiseCandidates>) {
  return assessPremiseCandidates(...([geminiEnv(args[0]), ...args.slice(1)] as typeof args));
}

export async function assessRecommendationSimilarity(...args: Parameters<typeof assessSimilarCandidates>) {
  return assessSimilarCandidates(...([geminiEnv(args[0]), ...args.slice(1)] as typeof args));
}

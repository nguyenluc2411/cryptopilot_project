import type { Env } from "../config/env.js";
import { FallbackChatProvider } from "./fallback.js";
import { GeminiProvider } from "./gemini.js";
import type { KeyGroup, KeyLedger } from "./keys.js";
import { OpenRouterProvider } from "./openrouter.js";
import type { ChatProvider, LlmProvider } from "./provider.js";

/** Where a provider reports a key an operator has to replace. */
export type Warn = (message: string) => void;

/** The provider the environment names. Adding one is a case here and a class beside GeminiProvider. */
export function createProvider(env: Env, fetchFn: typeof fetch = fetch, warn?: Warn, ledger?: KeyLedger): LlmProvider {
  return build(env, env.LLM_API_KEY, env.LLM_TIMEOUT_MS, true, fetchFn, warn, ledger, "news");
}

/** What the free Gemini keys answer with when the administrator chose another maker's model. */
export const FREE_CHAT_MODEL = "gemini-3.5-flash-lite";

/** The free keys know Google's models only, and say which one answered since it may not be the one asked for. */
function onGemini(gemini: ChatProvider): ChatProvider {
  return {
    name: gemini.name,
    generateText: async (request) => {
      const model = request.model.startsWith("gemini-") ? request.model : FREE_CHAT_MODEL;
      return { ...(await gemini.generateText({ ...request, model })), model };
    },
  };
}

/**
 * The assistant's provider (NSF-16): the same model provider on its own keys, or on the shared keys when none is set.
 * With an OpenRouter key the paid models answer and the free keys are the last resort, when OpenRouter is down or its
 * credit is used up; OPENROUTER_FIRST=false asks the free keys first. The first of the two is not retried, so the
 * second has time left; the deadline of the question ends the last one.
 */
export function createChatProvider(
  env: Env,
  fetchFn: typeof fetch = fetch,
  warn?: Warn,
  ledger?: KeyLedger,
): ChatProvider {
  const apiKeys = env.LLM_CHAT_API_KEY ?? env.LLM_API_KEY;
  if (env.OPENROUTER_API_KEY === undefined) {
    return onGemini(build(env, apiKeys, env.LLM_CHAT_TIMEOUT_MS, true, fetchFn, warn, ledger, "chat"));
  }
  const free = onGemini(
    build(env, apiKeys, env.LLM_CHAT_TIMEOUT_MS, env.OPENROUTER_FIRST, fetchFn, warn, ledger, "chat"),
  );
  const paid = new OpenRouterProvider({
    apiKey: env.OPENROUTER_API_KEY,
    models: env.OPENROUTER_CHAT_MODELS,
    timeoutMs: env.LLM_CHAT_TIMEOUT_MS,
    fetch: fetchFn,
    ...(warn !== undefined ? { warn } : {}),
    ...(ledger !== undefined ? { ledger } : {}),
  });
  return env.OPENROUTER_FIRST
    ? new FallbackChatProvider(paid, free, warn)
    : new FallbackChatProvider(free, paid, warn);
}

/**
 * The news summaries' backup: the OpenRouter key under a group of its own, on the one model chosen for the news, asked
 * only when every free key failed and the backend says the administrator turned the backup on. None without an
 * OpenRouter key. No retry: OpenRouter already moves to another host inside the call.
 */
export function createNewsBackupProvider(
  env: Env,
  fetchFn: typeof fetch = fetch,
  warn?: Warn,
  ledger?: KeyLedger,
): LlmProvider | undefined {
  if (env.OPENROUTER_API_KEY === undefined) {
    return undefined;
  }
  return new OpenRouterProvider({
    apiKey: env.OPENROUTER_API_KEY,
    models: [env.OPENROUTER_NEWS_MODEL],
    timeoutMs: env.LLM_TIMEOUT_MS,
    fetch: fetchFn,
    group: "news_backup",
    ...(warn !== undefined ? { warn } : {}),
    ...(ledger !== undefined ? { ledger } : {}),
  });
}

function build(
  env: Env,
  apiKeys: readonly string[],
  timeoutMs: number,
  retry: boolean,
  fetchFn: typeof fetch,
  warn: Warn | undefined,
  ledger: KeyLedger | undefined,
  group: KeyGroup,
): LlmProvider {
  switch (env.LLM_PROVIDER) {
    case "gemini":
      return new GeminiProvider({
        apiKeys,
        timeoutMs,
        retry,
        fetch: fetchFn,
        ...(warn !== undefined ? { warn } : {}),
        ...(ledger !== undefined ? { ledger, group } : {}),
        ...(env.LLM_BASE_URL !== undefined ? { baseUrl: env.LLM_BASE_URL } : {}),
        ...(env.GEMINI_THINKING_LEVEL !== undefined ? { thinkingLevel: env.GEMINI_THINKING_LEVEL } : {}),
      });
  }
}

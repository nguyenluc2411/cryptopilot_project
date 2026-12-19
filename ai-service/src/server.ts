import { buildApp, SECRET_HEADER } from "./app.js";
import { loadEnv } from "./config/env.js";
import { createLimiter } from "./limiter/limiter.js";
import { createChatProvider, createNewsBackupProvider, createProvider } from "./llm/index.js";
import { KeyLedger } from "./llm/keys.js";
import { OpenRouterAccount } from "./llm/openrouterAccount.js";

const env = loadEnv();
const chatKeys = env.LLM_CHAT_API_KEY === undefined ? "LLM_API_KEY" : "LLM_CHAT_API_KEY";
// The message names the provider; the field names where its Gemini keys are set, as a key is told by its last characters.
const warnOf =
  (geminiKeys: string) =>
  (message: string): void =>
    app.log.warn({ geminiKeys }, message);
const ledger = new KeyLedger();
const newsBackup = createNewsBackupProvider(env, fetch, warnOf("LLM_API_KEY"), ledger);
const app = buildApp({
  sharedSecret: env.AI_SERVICE_SHARED_SECRET,
  provider: createProvider(env, fetch, warnOf("LLM_API_KEY"), ledger),
  limiter: createLimiter({ requestsPerMinute: env.LLM_REQUESTS_PER_MINUTE, maxConcurrent: env.LLM_MAX_CONCURRENT }),
  chat: {
    provider: createChatProvider(env, fetch, warnOf(chatKeys), ledger),
    limiter: createLimiter({
      requestsPerMinute: env.LLM_CHAT_REQUESTS_PER_MINUTE,
      maxConcurrent: env.LLM_CHAT_MAX_CONCURRENT,
    }),
    budgetMs: env.LLM_CHAT_BUDGET_MS,
  },
  ...(newsBackup === undefined ? {} : { newsBackup }),
  newsBudgetMs: env.LLM_NEWS_BUDGET_MS,
  keys: {
    ledger,
    ...(env.OPENROUTER_API_KEY === undefined
      ? {}
      : {
          openRouter: new OpenRouterAccount({ apiKey: env.OPENROUTER_API_KEY }),
          newsBackupModel: env.OPENROUTER_NEWS_MODEL,
        }),
  },
  logger: { level: "info", redact: [`req.headers["${SECRET_HEADER}"]`, "req.headers.authorization"] },
});
if (env.OPENROUTER_API_KEY === undefined) {
  app.log.info("OPENROUTER_API_KEY is not set: the assistant has the Gemini keys only");
}
if (env.LLM_CHAT_API_KEY === undefined) {
  app.log.warn("LLM_CHAT_API_KEY is not set: the assistant shares the news summary keys and their quota");
}

const shutdown = async (): Promise<void> => {
  await app.close();
  process.exit(0);
};
process.on("SIGINT", () => void shutdown());
process.on("SIGTERM", () => void shutdown());

await app.listen({ host: env.HOST, port: env.PORT });
// A broken key shows on the administration page before anything needs it.
void ledger.checkIfDue();

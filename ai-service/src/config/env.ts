import { z } from "zod";

/** A comma-separated list, blanks dropped: several keys of one provider, tried in turn when one is rate limited. */
const commaList = z
  .string()
  .transform((value) =>
    value
      .split(",")
      .map((item) => item.trim())
      .filter((item) => item.length > 0),
  );

/** A name left blank in .env is a name not set, so its default applies. */
const blankAsUnset = (value: unknown): unknown =>
  typeof value === "string" && value.trim() === "" ? undefined : value;

/**
 * The only models the paid provider may be asked for. One OpenRouter key opens every model it sells, some at a hundred
 * times the price, so a wrong name in the environment stops the start instead of spending the credit.
 */
export const PAID_CHAT_MODELS = ["google/gemini-3.5-flash-lite", "anthropic/claude-haiku-5.5"] as const;

/**
 * The models the news backup may use on OpenRouter: Gemini only. Tried on 2026-12-19 with the summary prompt and its
 * strict answer schema, Gemini kept the shape every time, while no OpenRouter host of Claude Haiku took the request
 * (HTTP 404), so a Claude backup would never summarize anything.
 */
export const NEWS_BACKUP_MODELS = ["google/gemini-3.5-flash-lite"] as const;

/**
 * The environment the service runs in. Only this service reads the LLM key (ADR-004): the backend never holds it.
 * The model, the prompt and the generation settings are not here; the backend sends them with every request, so
 * changing them needs no deployment of this service (TECHNICAL_DESIGN 7.14).
 */
export const EnvSchema = z.object({
  HOST: z.string().min(1).default("127.0.0.1"),
  PORT: z.coerce.number().int().min(1).max(65_535).default(7070),
  AI_SERVICE_SHARED_SECRET: z.string().min(32, "must be at least 32 characters"),
  LLM_PROVIDER: z.enum(["gemini"]).default("gemini"),
  LLM_API_KEY: commaList.pipe(z.array(z.string()).min(1, "needs at least one key")),
  LLM_BASE_URL: z.url().optional(),
  LLM_TIMEOUT_MS: z.coerce.number().int().positive().default(60_000),
  LLM_REQUESTS_PER_MINUTE: z.coerce.number().int().positive().default(10),
  LLM_MAX_CONCURRENT: z.coerce.number().int().positive().default(2),
  GEMINI_THINKING_LEVEL: z.enum(["minimal", "low", "medium", "high"]).optional(),
  /**
   * The assistant's own keys (NSF-16), so a conversation never waits behind the news summaries for the same quota.
   * Gemini counts its limits per Google Cloud project, so these keys belong to another project. Left blank, the
   * assistant shares LLM_API_KEY.
   */
  LLM_CHAT_API_KEY: z.preprocess(
    blankAsUnset,
    commaList.pipe(z.array(z.string()).min(1, "needs at least one key")).optional(),
  ),
  LLM_CHAT_REQUESTS_PER_MINUTE: z.coerce.number().int().positive().default(10),
  LLM_CHAT_MAX_CONCURRENT: z.coerce.number().int().positive().default(2),
  /** One assistant call; two of them and the pause before the retry fit inside the chat budget. */
  LLM_CHAT_TIMEOUT_MS: z.coerce.number().int().positive().default(25_000),
  /** How long a question may take here, queue included, when the backend does not say; the backend waits 60 s. */
  LLM_CHAT_BUDGET_MS: z.coerce.number().int().positive().default(60_000),
  /** The assistant's paid provider; blank, the assistant has the Gemini keys only. */
  OPENROUTER_API_KEY: z.preprocess(blankAsUnset, z.string().trim().optional()),
  /** The models OpenRouter may try, out of PAID_CHAT_MODELS; the one the administrator chose goes first (UC-50). */
  OPENROUTER_CHAT_MODELS: z.preprocess(
    blankAsUnset,
    z
      .string()
      .default(PAID_CHAT_MODELS.join(","))
      .pipe(commaList)
      .pipe(
        z
          .array(z.enum(PAID_CHAT_MODELS, `only ${PAID_CHAT_MODELS.join(" and ")} are allowed`))
          .min(1, "needs at least one model"),
      ),
  ),
  /** True: OpenRouter answers and the free Gemini keys are the last resort. False: the free keys are asked first. */
  OPENROUTER_FIRST: z.preprocess(blankAsUnset, z.stringbool().default(true)),
  /** The model the news summaries fall back to on OpenRouter when every free key fails and the backup is on. */
  OPENROUTER_NEWS_MODEL: z.preprocess(
    blankAsUnset,
    z.enum(NEWS_BACKUP_MODELS, `only ${NEWS_BACKUP_MODELS.join(" and ")} is allowed`).default(NEWS_BACKUP_MODELS[0]),
  ),
  /** How long one summary may take here, backup included; the backend waits 130 s. */
  LLM_NEWS_BUDGET_MS: z.coerce.number().int().positive().default(125_000),
});

export type Env = z.infer<typeof EnvSchema>;

/** The validated environment; the error names every wrong variable and never echoes a value. */
export function loadEnv(source: Record<string, string | undefined> = process.env): Env {
  const parsed = EnvSchema.safeParse(source);
  if (!parsed.success) {
    const problems = parsed.error.issues.map((issue) => `${issue.path.join(".")}: ${issue.message}`);
    throw new Error(`The AI Service environment is not valid: ${problems.join("; ")}`);
  }
  return parsed.data;
}

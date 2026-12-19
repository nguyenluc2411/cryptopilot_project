import type Bottleneck from "bottleneck";
import type { FastifyInstance } from "fastify";
import { keysCannotAnswer } from "../llm/gemini.js";
import { LlmError, spentOf, type GenerateRequest, type GenerateResult, type LlmProvider } from "../llm/provider.js";
import { newsSummaryUserPrompt, unfence } from "../prompts/newsSummary.js";
import {
  NEWS_SUMMARY_RESPONSE_SCHEMA,
  NewsSummaryAnswerSchema,
  NewsSummaryRequestSchema,
  type NewsSummaryResponse,
} from "../schemas/newsSummary.js";
import { failure, invalid } from "./failures.js";

export interface NewsSummaryRouteDeps {
  provider: LlmProvider;
  limiter: Bottleneck;
  /** The paid backup, asked only when the backend allows it and every free key failed; none without OpenRouter. */
  backup?: LlmProvider;
  /** How long one summary may take, backup included; the backup is not asked when too little of it is left. */
  budgetMs?: number;
}

/** The default budget: under the backend's 130 s wait, so an answer still arrives while it waits. */
const NEWS_BUDGET_MS = 125_000;

/** Less time than this left, the backup is not asked: its answer would come after the backend stopped waiting. */
const BACKUP_MIN_MS = 10_000;

/**
 * `POST /v1/news/summary`, NSF-11: one article in, its translated title, a summary, the article written again (D-129)
 * and a sentiment label out, with the token usage. The
 * request is checked before anything is sent to the provider, and the answer is checked before anything is returned:
 * a model that answers outside the shape is a failure, never a summary.
 *
 * With `backup: true` the backend says the administrator turned the paid backup on and today's allowance is not spent:
 * when every free key fails, the article goes to OpenRouter instead. Without it, or for a failure that is the request's
 * own, the free keys' failure is the answer, as before.
 */
export function registerNewsSummary(app: FastifyInstance, deps: NewsSummaryRouteDeps): void {
  app.post("/v1/news/summary", async (request, reply) => {
    const parsed = NewsSummaryRequestSchema.safeParse(request.body);
    if (!parsed.success) {
      return invalid(reply, parsed.error.issues);
    }
    const input = parsed.data;
    const startedAt = Date.now();
    const asked: GenerateRequest = {
      model: input.model,
      systemPrompt: input.systemPrompt,
      userPrompt: newsSummaryUserPrompt(input),
      temperature: input.temperature,
      maxOutputTokens: input.maxOutputTokens,
      responseSchema: NEWS_SUMMARY_RESPONSE_SCHEMA,
    };
    try {
      let result: GenerateResult;
      try {
        result = await deps.limiter.schedule(() => deps.provider.generateJson(asked));
      } catch (error) {
        const left = (deps.budgetMs ?? NEWS_BUDGET_MS) - (Date.now() - startedAt);
        if (
          input.backup !== true ||
          deps.backup === undefined ||
          !(error instanceof LlmError) ||
          !keysCannotAnswer(error) ||
          left < BACKUP_MIN_MS
        ) {
          throw error;
        }
        request.log.warn({ kind: error.kind }, `every free news key failed, asking the backup: ${error.message}`);
        try {
          result = await deps.backup.generateJson({ ...asked, signal: AbortSignal.timeout(left) });
        } catch (backupError) {
          // A backup refused for good must not end an article the free keys may still summarize at the next run.
          throw backupError instanceof LlmError && !backupError.retryable && error.retryable ? error : backupError;
        }
      }
      const answer = NewsSummaryAnswerSchema.safeParse(json(result.text));
      if (!answer.success) {
        return failure(reply, new LlmError("BAD_RESPONSE", "the model's answer is not a title, a summary and a sentiment"));
      }
      const body: NewsSummaryResponse = {
        title: answer.data.title,
        summary: answer.data.summary,
        ...(answer.data.body === undefined ? {} : { body: answer.data.body }),
        sentiment: answer.data.sentiment,
        model: result.model ?? input.model,
        inputTokens: result.inputTokens,
        outputTokens: result.outputTokens,
        ...spentOf(result),
      };
      return reply.send(body);
    } catch (error) {
      if (error instanceof LlmError) {
        request.log.warn({ kind: error.kind }, error.message);
        return failure(reply, error);
      }
      throw error;
    }
  });
}

function json(text: string): unknown {
  try {
    return JSON.parse(unfence(text));
  } catch {
    return undefined;
  }
}

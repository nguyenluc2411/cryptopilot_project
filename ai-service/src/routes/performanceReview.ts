import type { FastifyInstance } from "fastify";
import { LlmError, spentOf } from "../llm/provider.js";
import { unfence } from "../prompts/newsSummary.js";
import { performanceReviewUserPrompt } from "../prompts/performanceReview.js";
import {
  PerformanceReviewAnswerSchema,
  PerformanceReviewRequestSchema,
  type PerformanceReviewResponse,
  type ReviewPoint,
  type ReviewText,
} from "../schemas/performanceReview.js";
import { BUDGET_HEADER, DEFAULT_CHAT_BUDGET_MS, type ChatRouteDeps } from "./chat.js";
import { failure, invalid } from "./failures.js";

/**
 * `POST /v1/performance/review` (D-169, D-173): the Trader's figures in, the review in Vietnamese and English out,
 * through the assistant's provider and limiter, since a review is one of the day's questions (BR-50). The answer is
 * checked before it leaves: it must be the agreed JSON, every point keeps only the codes the request sent, so no point
 * cites a figure that does not exist, and a point left with none is dropped. A figure code the model wrote into a text
 * anyway is taken out of it, since the Trader reads words, not codes. An answer without an action left in either
 * language is a bad answer, never a review.
 */
export function registerPerformanceReview(app: FastifyInstance, deps: ChatRouteDeps): void {
  const configuredBudget = deps.budgetMs ?? DEFAULT_CHAT_BUDGET_MS;
  const deadlineAfter = deps.deadline ?? ((ms: number) => AbortSignal.timeout(ms));
  app.post("/v1/performance/review", async (request, reply) => {
    const parsed = PerformanceReviewRequestSchema.safeParse(request.body);
    if (!parsed.success) {
      return invalid(reply, parsed.error.issues);
    }
    const input = parsed.data;
    const signal = deadlineAfter(budgetOf(request.headers[BUDGET_HEADER], configuredBudget));
    try {
      const result = await deps.limiter.schedule(async () => {
        if (signal.aborted) {
          throw new LlmError("TIMEOUT", "the review was dropped: its caller stopped waiting while it was queued");
        }
        return deps.provider.generateText({
          model: input.model,
          systemPrompt: input.systemPrompt,
          turns: [{ role: "user", text: performanceReviewUserPrompt(input) }],
          temperature: input.temperature,
          maxOutputTokens: input.maxOutputTokens,
          signal,
        });
      });
      const answer = PerformanceReviewAnswerSchema.safeParse(json(result.text));
      if (!answer.success) {
        return failure(reply, new LlmError("BAD_RESPONSE", "the model's answer is not a review"));
      }
      const known = new Set(Object.keys(input.facts));
      const vi = grounded(answer.data.vi, known);
      const en = grounded(answer.data.en, known);
      if (vi === undefined || en === undefined) {
        return failure(reply, new LlmError("BAD_RESPONSE", "no action of the review cites a figure it was given"));
      }
      const body: PerformanceReviewResponse = {
        vi,
        en,
        model: result.model ?? input.model,
        inputTokens: result.inputTokens,
        outputTokens: result.outputTokens,
        ...spentOf(result),
      };
      request.log.info(
        {
          model: body.model,
          inputTokens: body.inputTokens,
          outputTokens: body.outputTokens,
        },
        "performance reviewed",
      );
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

/**
 * One language of the answer with each point's evidence cut to the codes that were sent and codes taken out of the
 * texts; `undefined` when no action or no summary is left.
 */
function grounded(review: ReviewText, known: ReadonlySet<string>): ReviewText | undefined {
  const points = (list: readonly ReviewPoint[]): ReviewPoint[] =>
    list
      .map((point) => ({
        text: withoutCodes(point.text),
        evidence: [...new Set(point.evidence.filter((code) => known.has(code)))],
      }))
      .filter((point) => point.text.length > 0 && point.evidence.length > 0);
  const summary = withoutCodes(review.summary);
  const actions = points(review.actions);
  if (summary.length === 0 || actions.length === 0) {
    return undefined;
  }
  return {
    summary,
    strengths: points(review.strengths),
    weaknesses: points(review.weaknesses),
    actions,
  };
}

/** A figure code, upper-case words joined by underscores, with the brackets or backticks around it. */
const CODE_IN_TEXT = /\s*[([`]?\b[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+\b[)\]`]?/g;

/** The text without figure codes: "quá nhỏ (ENOUGH_TRADES)." becomes "quá nhỏ.". */
export function withoutCodes(text: string): string {
  return text
    .replace(CODE_IN_TEXT, "")
    .replace(/\s+([.,;:!?])/g, "$1")
    .replace(/\s{2,}/g, " ")
    .trim();
}

function json(text: string): unknown {
  try {
    return JSON.parse(unfence(text));
  } catch {
    return undefined;
  }
}

/** The backend's budget when it sends a valid one no longer than the configured budget, else the configured one. */
function budgetOf(header: string | string[] | undefined, configured: number): number {
  const stated = typeof header === "string" ? Number(header) : Number.NaN;
  return Number.isInteger(stated) && stated > 0 ? Math.min(stated, configured) : configured;
}

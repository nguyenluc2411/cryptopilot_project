import type { FastifyInstance } from "fastify";
import { LlmError } from "../llm/provider.js";
import { unfence } from "../prompts/newsSummary.js";
import { performanceReviewUserPrompt } from "../prompts/performanceReview.js";
import {
  PerformanceReviewAnswerSchema,
  PerformanceReviewRequestSchema,
  type PerformanceReviewResponse,
  type ReviewPoint,
} from "../schemas/performanceReview.js";
import { BUDGET_HEADER, DEFAULT_CHAT_BUDGET_MS, type ChatRouteDeps } from "./chat.js";
import { failure, invalid } from "./failures.js";

/**
 * `POST /v1/performance/review` (D-169): the Trader's figures in, a review out, through the assistant's provider and
 * limiter, since a review is one of the day's questions (BR-50). The answer is checked before it leaves: it must be the
 * agreed JSON, and every point keeps only the codes the request sent, so no point cites a figure that does not exist; a
 * point left with none is dropped. An answer without an action left is a bad answer, never a review.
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
      const grounded = (points: readonly ReviewPoint[]): ReviewPoint[] =>
        points
          .map((point) => ({
            text: point.text,
            evidence: [...new Set(point.evidence.filter((code) => known.has(code)))],
          }))
          .filter((point) => point.evidence.length > 0);
      const actions = grounded(answer.data.actions);
      if (actions.length === 0) {
        return failure(reply, new LlmError("BAD_RESPONSE", "no action of the review cites a figure it was given"));
      }
      const body: PerformanceReviewResponse = {
        summary: answer.data.summary,
        strengths: grounded(answer.data.strengths),
        weaknesses: grounded(answer.data.weaknesses),
        actions,
        model: result.model ?? input.model,
        inputTokens: result.inputTokens,
        outputTokens: result.outputTokens,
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

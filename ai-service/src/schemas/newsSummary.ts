import { z } from "zod";
import type { Spent } from "../llm/provider.js";

export const SENTIMENTS = ["BULLISH", "NEUTRAL", "BEARISH"] as const;

/**
 * What the backend sends for one article (NSF-11). The model and the instructions come with it, from the backend's
 * configuration, so nothing about the task is fixed in this service. The model name is checked as a bare identifier
 * because it becomes part of the provider's URL path.
 */
export const NewsSummaryRequestSchema = z
  .object({
    model: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$/, "must be a model identifier"),
    systemPrompt: z.string().min(1).max(20_000),
    temperature: z.number().min(0).max(2),
    maxOutputTokens: z.number().int().min(16).max(8_192),
    article: z
      .object({
        title: z.string().min(1).max(500),
        source: z.string().max(100).optional(),
        text: z.string().min(1).max(40_000),
      })
      .strict(),
    /** Why the backend refused the previous answer for this article, so the retry can correct it. */
    feedback: z.string().min(1).max(1_000).optional(),
    /**
     * True when the administrator turned the paid backup on and today's allowance is not spent: the backup answers
     * when every free key fails. Absent or false, only the free keys are asked.
     */
    backup: z.boolean().optional(),
  })
  .strict();

export type NewsSummaryRequest = z.infer<typeof NewsSummaryRequestSchema>;

/**
 * What the model must return: the headline in the summary's language, the summary and the sentiment; anything else is
 * a bad answer, never passed on. The body, the article written again for its page in the app (D-129), is passed on
 * when the model wrote one: an answer without it still carries a sound summary.
 */
export const NewsSummaryAnswerSchema = z.object({
  title: z.string().trim().min(1),
  summary: z.string().trim().min(1),
  body: z.string().trim().min(1).optional(),
  sentiment: z.enum(SENTIMENTS),
});

export type NewsSummaryAnswer = z.infer<typeof NewsSummaryAnswerSchema>;

/** The same shape for the provider's structured output, in Gemini's OpenAPI dialect. */
export const NEWS_SUMMARY_RESPONSE_SCHEMA: Record<string, unknown> = {
  type: "OBJECT",
  properties: {
    title: { type: "STRING" },
    summary: { type: "STRING" },
    body: { type: "STRING" },
    sentiment: { type: "STRING", enum: [...SENTIMENTS] },
  },
  required: ["title", "summary", "body", "sentiment"],
  propertyOrdering: ["title", "summary", "body", "sentiment"],
};

export interface NewsSummaryResponse extends NewsSummaryAnswer, Spent {
  /** The model that answered: the one asked for, or the backup's. */
  model: string;
  inputTokens: number;
  outputTokens: number;
}

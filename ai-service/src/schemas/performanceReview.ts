import { z } from "zod";
import type { Spent } from "../llm/provider.js";

/**
 * The most figures one review is grounded in. The backend sends about fifty, and up to some 140 when every edge group
 * of D-173 reaches its minimum sample.
 */
export const MAX_FACTS = 160;
/** A review is written in both languages of the platform in one call (D-173). */
export const LANGUAGES = ["vi", "en"] as const;
export type ReviewLanguage = (typeof LANGUAGES)[number];

/** A figure's code: upper-case words joined by underscores, as the backend names them. */
const FactCode = z.string().regex(/^[A-Z][A-Z0-9_]{1,63}$/, "must be a figure code");

/**
 * What the backend sends for one performance review (D-169): the Trader's figures and the lessons the backend drew,
 * each under a stable code, and nothing about a single trade (BR-51). As for the chat, the model, the instructions and
 * the generation settings come from the backend, so this service decides nothing about the task.
 */
export const PerformanceReviewRequestSchema = z
  .object({
    model: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$/, "must be a model identifier"),
    systemPrompt: z.string().min(1).max(20_000),
    temperature: z.number().min(0).max(2),
    maxOutputTokens: z.number().int().min(16).max(8_192),
    facts: z
      .record(FactCode, z.union([z.string().max(64), z.number(), z.boolean()]))
      .refine((value) => Object.keys(value).length >= 1, {
        message: "must hold at least one figure",
      })
      .refine((value) => Object.keys(value).length <= MAX_FACTS, {
        message: `must hold at most ${MAX_FACTS} figures`,
      }),
  })
  .strict();

export type PerformanceReviewRequest = z.infer<typeof PerformanceReviewRequestSchema>;

const Point = z.object({
  text: z.string().trim().min(1).max(600),
  evidence: z.array(z.string()).max(6).default([]),
});

/** One language of the review: a summary, strengths, weaknesses and three actions, each point citing figure codes. */
const Review = z.object({
  summary: z.string().trim().min(1).max(1_200),
  strengths: z.array(Point).max(3).default([]),
  weaknesses: z.array(Point).max(3).default([]),
  actions: z.array(Point).min(1).max(3),
});

/** What the model must write: the same review in Vietnamese and in English (D-173). */
export const PerformanceReviewAnswerSchema = z.object({ vi: Review, en: Review });

export type ReviewPoint = { text: string; evidence: string[] };

export interface ReviewText {
  summary: string;
  strengths: ReviewPoint[];
  weaknesses: ReviewPoint[];
  actions: ReviewPoint[];
}

export interface PerformanceReviewResponse extends Spent {
  vi: ReviewText;
  en: ReviewText;
  model: string;
  inputTokens: number;
  outputTokens: number;
}

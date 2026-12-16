package com.cryptopilot.ai.model;

import java.util.Objects;

/**
 * What the AI Service answered to a performance review: the review in both languages (D-169 (5), D-173 (1)).
 *
 * @param texts the review in Vietnamese and in English
 * @param model the model that wrote it
 * @param inputTokens the tokens read
 * @param outputTokens the tokens written
 */
public record PerformanceReviewAnswer(PerformanceReviewTexts texts, String model, int inputTokens, int outputTokens) {

    public PerformanceReviewAnswer {
        Objects.requireNonNull(texts, "texts");
        Objects.requireNonNull(model, "model");
    }
}

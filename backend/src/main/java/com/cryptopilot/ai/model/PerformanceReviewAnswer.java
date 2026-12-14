package com.cryptopilot.ai.model;

import java.util.Objects;

/**
 * What the AI Service answered to a performance review (D-169 (5)).
 *
 * @param content the review
 * @param model the model that wrote it
 * @param inputTokens the tokens read
 * @param outputTokens the tokens written
 */
public record PerformanceReviewAnswer(
        PerformanceReviewContent content, String model, int inputTokens, int outputTokens) {

    public PerformanceReviewAnswer {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(model, "model");
    }
}

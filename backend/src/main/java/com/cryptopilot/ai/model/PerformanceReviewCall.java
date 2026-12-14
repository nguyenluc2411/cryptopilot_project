package com.cryptopilot.ai.model;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * One call of {@code POST /v1/performance/review}: the active configuration's model and settings, the review's own
 * instructions and the figures under their codes (D-169 (5), BR-51).
 *
 * @param model the model of the active configuration
 * @param systemPrompt the review's instructions
 * @param temperature the active configuration's temperature
 * @param maxOutputTokens the most tokens the review may use
 * @param language {@code vi} or {@code en}
 * @param facts the figures, each under its code, as plain values
 * @param timeout how long the caller waits
 */
public record PerformanceReviewCall(
        String model,
        String systemPrompt,
        BigDecimal temperature,
        int maxOutputTokens,
        String language,
        Map<String, Object> facts,
        Duration timeout) {

    public PerformanceReviewCall {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(systemPrompt, "systemPrompt");
        Objects.requireNonNull(temperature, "temperature");
        Objects.requireNonNull(language, "language");
        Objects.requireNonNull(timeout, "timeout");
        facts = Map.copyOf(facts);
    }
}

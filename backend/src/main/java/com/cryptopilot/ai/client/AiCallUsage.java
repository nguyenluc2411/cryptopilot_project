package com.cryptopilot.ai.client;

import java.math.BigDecimal;

/**
 * What one answer of the AI Service spent, as it reported it: the key that answered, named by its group and last four
 * characters ({@code news:ab12}), the model, the tokens, and the cost in US dollars when the provider charges for it
 * ({@code null} on the free keys).
 *
 * <p>Rule: UC-50; ADR-004.
 *
 * @param keyId the key that answered, never the key itself
 * @param model the model that answered
 * @param inputTokens the tokens read
 * @param outputTokens the tokens written, reasoning included
 * @param cost what the call cost in US dollars, or {@code null}
 */
public record AiCallUsage(String keyId, String model, int inputTokens, int outputTokens, BigDecimal cost) {}

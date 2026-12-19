package com.cryptopilot.ai.dto.response;

/**
 * What one OpenRouter model spent, on SCR-42 (UC-50).
 *
 * <p>Rule: UC-50.
 *
 * @param model the model, with its maker ({@code anthropic/claude-haiku-5.5})
 * @param today since 00:00 UTC+7
 * @param total every day counted
 */
public record AiModelUsageResponse(String model, AiUsageResponse today, AiUsageResponse total) {}

package com.cryptopilot.ai.model;

/**
 * What one key spent through one model (UC-50): today, and every day together.
 *
 * <p>Rule: UC-50.
 *
 * @param keyId the key as the AI Service names it, its group and last four characters
 * @param model the model that answered
 * @param today since 00:00 UTC+7
 * @param total every day counted
 */
public record AiKeyUsageRow(String keyId, String model, AiUsageFigures today, AiUsageFigures total) {}

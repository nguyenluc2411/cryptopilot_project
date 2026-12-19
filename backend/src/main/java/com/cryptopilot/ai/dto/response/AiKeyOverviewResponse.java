package com.cryptopilot.ai.dto.response;

import java.time.Instant;
import java.util.List;

/**
 * The keys of the AI Service on SCR-42 (UC-50): the free Gemini keys and the paid OpenRouter key, with what each spent
 * today and on every day counted. The counts are the backend's; the state of each key and the OpenRouter credit are
 * the AI Service's, which holds the keys (ADR-004).
 *
 * <p>Rule: UC-50; ADR-004.
 *
 * @param checkedAt when this was read
 * @param serviceReachable whether the AI Service answered; when it did not, every state is UNKNOWN and the keys are
 *     the ones counted so far
 * @param openRouter the OpenRouter key, or {@code null} when there is none
 * @param keys the Gemini keys, the news keys first
 * @param newsBackup the news summaries' paid backup: the switch, today's use and its key
 */
public record AiKeyOverviewResponse(
        Instant checkedAt,
        boolean serviceReachable,
        AiOpenRouterResponse openRouter,
        List<AiKeyResponse> keys,
        AiNewsBackupResponse newsBackup) {}

package com.cryptopilot.ai.dto.response;

import com.cryptopilot.ai.model.enums.AiKeyGroup;
import com.cryptopilot.ai.model.enums.AiKeyState;
import java.time.Instant;

/**
 * One key of the AI Service on SCR-42 (UC-50), named by its last four characters only (ADR-004).
 *
 * <p>Rule: UC-50; ADR-004.
 *
 * @param id the key as the AI Service names it, its group and last four characters
 * @param group what the key serves
 * @param last4 the key's last four characters
 * @param state what its last call showed; UNKNOWN when the AI Service could not be asked
 * @param lastUsedAt when it last answered since the AI Service started, or {@code null}
 * @param lastErrorAt when a call through it last failed since then, or {@code null}
 * @param lastError the HTTP status of that failure, or its kind when it had none
 * @param today what it spent since 00:00 UTC+7
 * @param total what it spent on every day counted
 */
public record AiKeyResponse(
        String id,
        AiKeyGroup group,
        String last4,
        AiKeyState state,
        Instant lastUsedAt,
        Instant lastErrorAt,
        String lastError,
        AiUsageResponse today,
        AiUsageResponse total) {}

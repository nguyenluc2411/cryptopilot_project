package com.cryptopilot.ai.dto.response;

import java.time.Instant;
import java.util.List;

/**
 * An AI review of the Trader's performance (D-169 (5)): behaviour and risk management only, each point citing the
 * figures it rests on, followed by the active disclaimer (BR-51).
 *
 * @param summary a few sentences on the whole
 * @param strengths at most three
 * @param weaknesses at most three
 * @param actions one to three, for the next two weeks
 * @param disclaimer the active configuration's disclaimer, or {@code null} when none is active
 * @param trades the closed trades it is about
 * @param language {@code vi} or {@code en}
 * @param createdAt when it was written
 * @param cached whether it was read back for the same filters and trades, without using the quota
 * @param quota the AI quota of today after it
 */
public record PerformanceReviewResponse(
        String summary,
        List<ReviewPointResponse> strengths,
        List<ReviewPointResponse> weaknesses,
        List<ReviewPointResponse> actions,
        String disclaimer,
        long trades,
        String language,
        Instant createdAt,
        boolean cached,
        QuotaResponse quota) {}

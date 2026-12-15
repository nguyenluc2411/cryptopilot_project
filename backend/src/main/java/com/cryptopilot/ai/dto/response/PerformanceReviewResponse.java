package com.cryptopilot.ai.dto.response;

import java.time.Instant;
import java.util.List;

/**
 * An AI review of the Trader's performance (D-169 (5)): behaviour and risk management only, each point citing the
 * figures it rests on, followed by the active disclaimer (BR-51). It is shown in the language asked for; the other
 * language of the same review costs nothing (D-173 (1)).
 *
 * @param summary a few sentences on the whole
 * @param strengths at most three
 * @param weaknesses at most three
 * @param actions one to three, for the next two weeks
 * @param disclaimer the active configuration's disclaimer, or {@code null} when none is active
 * @param trades the closed trades it was written on
 * @param currentTrades the closed trades the filters count now
 * @param language {@code vi} or {@code en}
 * @param createdAt when it was written
 * @param cached whether it was read back, without using the quota
 * @param stale whether the figures have changed since it was written, so writing it again would differ (D-173 (2))
 * @param quota the AI quota of today after it
 */
public record PerformanceReviewResponse(
        String summary,
        List<ReviewPointResponse> strengths,
        List<ReviewPointResponse> weaknesses,
        List<ReviewPointResponse> actions,
        String disclaimer,
        long trades,
        long currentTrades,
        String language,
        Instant createdAt,
        boolean cached,
        boolean stale,
        QuotaResponse quota) {}

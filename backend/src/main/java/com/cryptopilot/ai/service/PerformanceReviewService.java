package com.cryptopilot.ai.service;

import com.cryptopilot.ai.dto.request.PerformanceReviewRequest;
import com.cryptopilot.ai.dto.response.PerformanceReviewResponse;
import java.util.Optional;
import java.util.UUID;

/** The AI review of a Trader's performance (D-169 (5)). */
public interface PerformanceReviewService {

    /** The review already written for these filters, language and trades, if any; it costs nothing. */
    Optional<PerformanceReviewResponse> latest(UUID userId, PerformanceReviewRequest request);

    /** The review for these filters: read back when written already, otherwise written now for one question. */
    PerformanceReviewResponse review(UUID userId, PerformanceReviewRequest request);
}

package com.cryptopilot.ai.model;

import java.util.Optional;

/**
 * A performance review in both languages of the platform, written in one call and stored in one row (D-173 (1)). A row
 * written before T-165 holds one language; the other one is {@code null}.
 *
 * <p>Rule: BR-50; D-169 (5), D-173.
 *
 * @param vi the review in Vietnamese, or {@code null}
 * @param en the review in English, or {@code null}
 */
public record PerformanceReviewTexts(PerformanceReviewContent vi, PerformanceReviewContent en) {

    /** The review in {@code language} ({@code vi} or {@code en}), if this row has it. */
    public Optional<PerformanceReviewContent> in(String language) {
        return Optional.ofNullable("en".equals(language) ? en : vi);
    }
}

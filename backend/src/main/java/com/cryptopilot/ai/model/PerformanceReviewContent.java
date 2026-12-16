package com.cryptopilot.ai.model;

import java.util.List;
import java.util.Objects;

/**
 * What a performance review says, as stored and shown (D-169 (5)).
 *
 * @param summary a few sentences on the whole
 * @param strengths at most three
 * @param weaknesses at most three
 * @param actions what to do over the next two weeks, one to three
 */
public record PerformanceReviewContent(
        String summary, List<ReviewPoint> strengths, List<ReviewPoint> weaknesses, List<ReviewPoint> actions) {

    public PerformanceReviewContent {
        Objects.requireNonNull(summary, "summary");
        strengths = strengths == null ? List.of() : List.copyOf(strengths);
        weaknesses = weaknesses == null ? List.of() : List.copyOf(weaknesses);
        actions = actions == null ? List.of() : List.copyOf(actions);
    }
}

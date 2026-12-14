package com.cryptopilot.journal.model;

import com.cryptopilot.journal.model.enums.InsightBaseline;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;

/**
 * One lesson drawn from the performance insights, with the figures that justify it.
 *
 * <p>Rule: D-169 (3).
 *
 * @param code the rule the lesson comes from
 * @param trades the trades of the group
 * @param expectancyR the group's mean realized R; {@code null} when the lesson is not measured in R
 * @param baseline what the group is compared with; {@code null} when it is not compared
 * @param baselineR the expectancy of the baseline; {@code null} when it is not compared
 * @param impactR what the group cost in R; {@code null} when it cannot be measured in R
 * @param impactAmount what the group cost in the quote currency, above 0
 */
public record PerformanceLesson(
        PerformanceLessonCode code,
        long trades,
        BigDecimal expectancyR,
        InsightBaseline baseline,
        BigDecimal baselineR,
        BigDecimal impactR,
        BigDecimal impactAmount) {}

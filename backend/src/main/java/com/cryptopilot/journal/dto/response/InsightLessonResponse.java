package com.cryptopilot.journal.dto.response;

import com.cryptopilot.journal.model.enums.InsightBaseline;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;

/**
 * One lesson; the client words it from the code and these figures.
 *
 * <p>Rule: D-169 (3).
 *
 * @param code the rule the lesson comes from
 * @param trades the trades of the group
 * @param expectancyR the group's mean realized R, {@code null} when the lesson is not measured in R
 * @param baseline what the group is compared with, {@code null} when it is not compared
 * @param baselineR the baseline's expectancy, {@code null} when it is not compared
 * @param impactR the cost in R, {@code null} when it cannot be measured in R
 * @param impactAmount the cost in the quote currency, above 0
 */
public record InsightLessonResponse(
        PerformanceLessonCode code,
        long trades,
        BigDecimal expectancyR,
        InsightBaseline baseline,
        BigDecimal baselineR,
        BigDecimal impactR,
        BigDecimal impactAmount) {}

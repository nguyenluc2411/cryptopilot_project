package com.cryptopilot.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.journal.PerformanceReviewFacts;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewFactsTest {

    private static final PerformanceReviewFacts.Group NONE =
            new PerformanceReviewFacts.Group(0, null, null, BigDecimal.ZERO);

    @Test
    void D169_eachFigureGoesUnderItsCode_rAndAmountsToTwoDecimals_ratesAsPercent() {
        PerformanceReviewFacts facts = new PerformanceReviewFacts(
                6,
                6,
                false,
                new BigDecimal("0.33333333"),
                new BigDecimal("1.20000000"),
                new BigDecimal("-1.40000000"),
                new BigDecimal("-0.36666667"),
                new BigDecimal("-17.00000000"),
                new BigDecimal("2.00000000"),
                new BigDecimal("5.00000000"),
                new BigDecimal("7.00000000"),
                new BigDecimal("3.50000000"),
                new BigDecimal("-0.25000000"),
                new PerformanceReviewFacts.Group(2, new BigDecimal("0.5"), new BigDecimal("0.4"), new BigDecimal("8")),
                new PerformanceReviewFacts.Group(
                        4, new BigDecimal("0.25"), new BigDecimal("-0.86666667"), new BigDecimal("-25")),
                Map.of(
                        PerformanceBreach.STOP_WIDENED,
                        new PerformanceReviewFacts.Group(
                                1, BigDecimal.ZERO, new BigDecimal("-2"), new BigDecimal("-20")),
                        PerformanceBreach.NO_STOP_LOSS,
                        NONE),
                List.of(new PerformanceReviewFacts.Lesson(
                        PerformanceLessonCode.STOP_WIDENED, 1, new BigDecimal("24.00000000"), null)));

        Map<String, Object> out = ReviewFacts.of(facts);

        assertThat(out)
                .containsEntry("TRADES", 6L)
                .containsEntry("ENOUGH_TRADES", false)
                .containsEntry("WIN_RATE_PCT", "33.3")
                .containsEntry("EXPECTANCY_R", "-0.37")
                .containsEntry("NET_PNL", "-17.00")
                .containsEntry("LEAK_GIVEBACK_BEFORE_MANUAL_CLOSE_AMOUNT", "7.00")
                .containsEntry("FUNDING", "-0.25")
                .containsEntry("OFF_PLAN_EXPECTANCY_R", "-0.87")
                .containsEntry("BREACH_STOP_WIDENED_WIN_RATE_PCT", "0.0")
                .containsEntry("BREACH_NO_STOP_LOSS_TRADES", 0L)
                .containsEntry("LESSON_STOP_WIDENED_TRADES", 1L)
                .containsEntry("LESSON_STOP_WIDENED_AMOUNT", "24.00")
                .doesNotContainKeys("BREACH_NO_STOP_LOSS_NET_PNL", "BREACH_LATE_ENTRY_TRADES", "LESSON_STOP_WIDENED_R");
        assertThat(out.size()).isLessThanOrEqualTo(60);
    }
}

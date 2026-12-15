package com.cryptopilot.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.journal.PerformanceReviewFacts;
import com.cryptopilot.journal.model.enums.InsightDimension;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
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
                        PerformanceLessonCode.STOP_WIDENED, 1, new BigDecimal("24.00000000"), null)),
                20,
                5,
                null,
                null,
                List.of());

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
        assertThat(out.size()).isLessThanOrEqualTo(160);
    }

    @Test
    void D173_theT161Figures_afterLossPreviousAndEdgeGroups_goUnderTheirCodes() {
        PerformanceReviewFacts facts = facts(
                new PerformanceReviewFacts.AfterLoss(
                        60,
                        new PerformanceReviewFacts.Group(
                                1, BigDecimal.ZERO, new BigDecimal("-1.37"), new BigDecimal("-13.68")),
                        new PerformanceReviewFacts.Group(
                                3, new BigDecimal("0.33333333"), new BigDecimal("-0.54"), new BigDecimal("-16.65")),
                        new BigDecimal("0.42780000")),
                new PerformanceReviewFacts.Previous(1, BigDecimal.ZERO, new BigDecimal("-1.68")),
                List.of(
                        new PerformanceReviewFacts.Edge(
                                InsightDimension.SETUP_SCORE,
                                "60-79",
                                new PerformanceReviewFacts.Group(
                                        6, new BigDecimal("0.5"), new BigDecimal("0.3"), new BigDecimal("12"))),
                        new PerformanceReviewFacts.Edge(
                                InsightDimension.TIMEFRAME,
                                "1h",
                                new PerformanceReviewFacts.Group(
                                        5, new BigDecimal("0.2"), new BigDecimal("-0.8"), new BigDecimal("-30")))));

        Map<String, Object> out = ReviewFacts.of(facts);

        assertThat(out)
                .containsEntry("MIN_TRADES", 20)
                .containsEntry("LESSON_MIN_TRADES", 5)
                .containsEntry("AFTER_LOSS_WINDOW_MINUTES", 60)
                .containsEntry("AFTER_LOSS_EXPECTANCY_R", "-1.37")
                .containsEntry("NOT_AFTER_LOSS_WIN_RATE_PCT", "33.3")
                .containsEntry("AFTER_LOSS_RISK_RATIO", "0.43")
                .containsEntry("PREVIOUS_TRADES", 1L)
                .containsEntry("PREVIOUS_EXPECTANCY_R", "-1.68")
                .containsEntry("EDGE_SETUP_SCORE_60_79_TRADES", 6L)
                .containsEntry("EDGE_TIMEFRAME_1H_NET_PNL", "-30.00");
        assertThat(out.keySet()).allMatch(code -> code.matches("[A-Z][A-Z0-9_]{1,63}"));
    }

    @Test
    void D173_aPreviousPeriodWithoutTrades_sendsOnlyItsCount() {
        Map<String, Object> out =
                ReviewFacts.of(facts(null, new PerformanceReviewFacts.Previous(0, null, null), List.of()));

        assertThat(out).containsEntry("PREVIOUS_TRADES", 0L).doesNotContainKeys("PREVIOUS_EXPECTANCY_R");
        assertThat(out).doesNotContainKeys("AFTER_LOSS_TRADES");
    }

    @Test
    void D173_theHash_isTheSameForTheSameFigures_inAnyOrder_andChangesWithAnyFigure() {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("TRADES", 3L);
        one.put("EXPECTANCY_R", "-0.44");
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("EXPECTANCY_R", "-0.44");
        reordered.put("TRADES", 3L);
        Map<String, Object> changed = new LinkedHashMap<>(one);
        changed.put("EXPECTANCY_R", "-0.45");

        assertThat(ReviewFacts.hash(one)).isEqualTo(ReviewFacts.hash(reordered)).hasSize(64);
        assertThat(ReviewFacts.hash(changed)).isNotEqualTo(ReviewFacts.hash(one));
    }

    private static PerformanceReviewFacts facts(
            PerformanceReviewFacts.AfterLoss afterLoss,
            PerformanceReviewFacts.Previous previous,
            List<PerformanceReviewFacts.Edge> edges) {
        return new PerformanceReviewFacts(
                4,
                4,
                false,
                new BigDecimal("0.25"),
                new BigDecimal("0.06"),
                new BigDecimal("-1.02"),
                new BigDecimal("-0.75"),
                new BigDecimal("-30.33"),
                BigDecimal.ZERO,
                new BigDecimal("-9.38"),
                BigDecimal.ZERO,
                new BigDecimal("3.13"),
                BigDecimal.ZERO,
                NONE,
                NONE,
                Map.of(),
                List.of(),
                20,
                5,
                afterLoss,
                previous,
                edges);
    }
}

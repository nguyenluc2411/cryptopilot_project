package com.cryptopilot.journal.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.journal.model.AfterLossFigures;
import com.cryptopilot.journal.model.InsightGroup;
import com.cryptopilot.journal.model.InsightLeak;
import com.cryptopilot.journal.model.PerformanceInsightFigures;
import com.cryptopilot.journal.model.PerformanceLesson;
import com.cryptopilot.journal.model.enums.InsightBaseline;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The rule-based lessons of the performance insights, on figures built by hand.
 *
 * <p>Rule: D-169 (3), D-172.
 */
class PerformanceLessonsTest {

    private static final int MIN = 5;
    private static final InsightGroup NONE = group(0, 0, null, "0", "0", "0");
    private static final InsightLeak NO_LEAK = new InsightLeak(0, BigDecimal.ZERO, BigDecimal.ZERO);

    /** As planned: 5 trades at +0.5R. Widened: 5 trades at −1.5R, risk 50, net −75 → 0.5 × 50 + 75 = 100; 2R × 5. */
    @Test
    void D169_breachWorseThanAsPlanned_costsTheBaselineTimesRiskLessItsNet() {
        Map<PerformanceBreach, InsightGroup> breaches = breaches();
        breaches.put(PerformanceBreach.STOP_WIDENED, group(5, 5, "-1.5", "50", "-75", "-75"));

        List<PerformanceLesson> lessons =
                PerformanceLessons.draw(figures(group(5, 5, "0.5", "50", "25", "25"), breaches, NO_LEAK), MIN);

        assertThat(lessons).singleElement().satisfies(lesson -> {
            assertThat(lesson.code()).isEqualTo(PerformanceLessonCode.STOP_WIDENED);
            assertThat(lesson.trades()).isEqualTo(5);
            assertThat(lesson.expectancyR()).isEqualByComparingTo("-1.5");
            assertThat(lesson.baseline()).isEqualTo(InsightBaseline.AS_PLANNED);
            assertThat(lesson.baselineR()).isEqualByComparingTo("0.5");
            assertThat(lesson.impactR()).isEqualByComparingTo("10");
            assertThat(lesson.impactAmount()).isEqualByComparingTo("100");
        });
    }

    /** Soon after a loss: 5 trades at −1R, risk 50, net −50, against +0.5R as planned → 75; 7.5R. */
    @Test
    void D172_tradesSoonAfterALoss_worseThanAsPlanned_giveTheAfterLossLesson() {
        InsightGroup asPlanned = group(5, 5, "0.5", "50", "25", "25");
        PerformanceInsightFigures figures = new PerformanceInsightFigures(
                NONE,
                null,
                null,
                NO_LEAK,
                NO_LEAK,
                NO_LEAK,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                asPlanned,
                NONE,
                breaches(),
                new AfterLossFigures(group(5, 5, "-1", "50", "-50", "-50"), NONE, null, null));

        assertThat(PerformanceLessons.draw(figures, MIN)).singleElement().satisfies(lesson -> {
            assertThat(lesson.code()).isEqualTo(PerformanceLessonCode.AFTER_LOSS);
            assertThat(lesson.baseline()).isEqualTo(InsightBaseline.AS_PLANNED);
            assertThat(lesson.impactR()).isEqualByComparingTo("7.5");
            assertThat(lesson.impactAmount()).isEqualByComparingTo("75");
        });
    }

    @Test
    void D169_groupBelowTheMinimum_givesNoLesson() {
        Map<PerformanceBreach, InsightGroup> breaches = breaches();
        breaches.put(PerformanceBreach.LATE_ENTRY, group(4, 4, "-2", "40", "-80", "-80"));

        assertThat(PerformanceLessons.draw(figures(group(5, 5, "0.5", "50", "25", "25"), breaches, NO_LEAK), MIN))
                .isEmpty();
    }

    /** As planned has 4 trades with R, so the baseline is 0R: 5 trades at −0.2R, risk 50, net −10 → 10; 1R. */
    @Test
    void D169_tooFewTradesAsPlanned_comparesWithBreakingEven() {
        Map<PerformanceBreach, InsightGroup> breaches = breaches();
        breaches.put(PerformanceBreach.MANUAL_CLOSE, group(5, 5, "-0.2", "50", "-10", "-10"));

        List<PerformanceLesson> lessons =
                PerformanceLessons.draw(figures(group(4, 4, "3", "40", "120", "120"), breaches, NO_LEAK), MIN);

        assertThat(lessons).singleElement().satisfies(lesson -> {
            assertThat(lesson.baseline()).isEqualTo(InsightBaseline.BREAKEVEN);
            assertThat(lesson.baselineR()).isEqualByComparingTo("0");
            assertThat(lesson.impactR()).isEqualByComparingTo("1");
            assertThat(lesson.impactAmount()).isEqualByComparingTo("10");
        });
    }

    @Test
    void D169_breachBetterThanTheBaseline_givesNoLesson() {
        Map<PerformanceBreach, InsightGroup> breaches = breaches();
        breaches.put(PerformanceBreach.MANUAL_CLOSE, group(6, 6, "0.8", "60", "48", "48"));

        assertThat(PerformanceLessons.draw(figures(group(5, 5, "0.5", "50", "25", "25"), breaches, NO_LEAK), MIN))
                .isEmpty();
    }

    @Test
    void D169_tradesWithoutStopThatLost_costTheirLoss_andProfitableOnesGiveNoLesson() {
        Map<PerformanceBreach, InsightGroup> losing = breaches();
        losing.put(PerformanceBreach.NO_STOP_LOSS, group(5, 0, null, "0", "-40", "0"));
        Map<PerformanceBreach, InsightGroup> winning = breaches();
        winning.put(PerformanceBreach.NO_STOP_LOSS, group(5, 0, null, "0", "40", "0"));

        assertThat(PerformanceLessons.draw(figures(NONE, losing, NO_LEAK), MIN))
                .singleElement()
                .satisfies(lesson -> {
                    assertThat(lesson.code()).isEqualTo(PerformanceLessonCode.NO_STOP_LOSS);
                    assertThat(lesson.trades()).isEqualTo(5);
                    assertThat(lesson.impactAmount()).isEqualByComparingTo("40");
                    assertThat(lesson.impactR()).isNull();
                    assertThat(lesson.baseline()).isNull();
                });
        assertThat(PerformanceLessons.draw(figures(NONE, winning, NO_LEAK), MIN))
                .isEmpty();
    }

    @Test
    void D169_lossesBeyondTheStop_costTheLeak() {
        List<PerformanceLesson> lessons = PerformanceLessons.draw(
                figures(NONE, breaches(), new InsightLeak(5, new BigDecimal("30"), new BigDecimal("3"))), MIN);

        assertThat(lessons).singleElement().satisfies(lesson -> {
            assertThat(lesson.code()).isEqualTo(PerformanceLessonCode.LOSS_BEYOND_STOP);
            assertThat(lesson.impactR()).isEqualByComparingTo("3");
            assertThat(lesson.impactAmount()).isEqualByComparingTo("30");
        });
    }

    /** Against 0R: late entry costs 10, manual close 25, no stop 40, beyond the stop 30. */
    @Test
    void D169_lessons_comeCostliestFirst() {
        Map<PerformanceBreach, InsightGroup> breaches = breaches();
        breaches.put(PerformanceBreach.LATE_ENTRY, group(5, 5, "-0.2", "50", "-10", "-10"));
        breaches.put(PerformanceBreach.MANUAL_CLOSE, group(5, 5, "-0.5", "50", "-25", "-25"));
        breaches.put(PerformanceBreach.NO_STOP_LOSS, group(5, 0, null, "0", "-40", "0"));

        List<PerformanceLesson> lessons = PerformanceLessons.draw(
                figures(NONE, breaches, new InsightLeak(5, new BigDecimal("30"), new BigDecimal("3"))), MIN);

        assertThat(lessons)
                .extracting(PerformanceLesson::code)
                .containsExactly(
                        PerformanceLessonCode.NO_STOP_LOSS,
                        PerformanceLessonCode.LOSS_BEYOND_STOP,
                        PerformanceLessonCode.MANUAL_CLOSE,
                        PerformanceLessonCode.LATE_ENTRY);
    }

    @Test
    void D169_minimumBelowOne_isRefused() {
        assertThatThrownBy(() -> PerformanceLessons.draw(figures(NONE, breaches(), NO_LEAK), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Map<PerformanceBreach, InsightGroup> breaches() {
        Map<PerformanceBreach, InsightGroup> breaches = new EnumMap<>(PerformanceBreach.class);
        for (PerformanceBreach breach : PerformanceBreach.values()) {
            breaches.put(breach, NONE);
        }
        return breaches;
    }

    private static PerformanceInsightFigures figures(
            InsightGroup asPlanned, Map<PerformanceBreach, InsightGroup> breaches, InsightLeak beyond) {
        return new PerformanceInsightFigures(
                NONE,
                null,
                null,
                NO_LEAK,
                beyond,
                NO_LEAK,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                asPlanned,
                NONE,
                breaches,
                new AfterLossFigures(NONE, NONE, null, null));
    }

    private static InsightGroup group(
            long trades, long withR, String expectancyR, String risk, String net, String netWithR) {
        return new InsightGroup(
                trades,
                0,
                0,
                null,
                new BigDecimal(net),
                withR,
                expectancyR == null ? null : new BigDecimal(expectancyR),
                new BigDecimal(risk),
                new BigDecimal(netWithR));
    }
}

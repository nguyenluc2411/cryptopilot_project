package com.cryptopilot.journal.service.impl;

import com.cryptopilot.journal.model.InsightGroup;
import com.cryptopilot.journal.model.InsightLeak;
import com.cryptopilot.journal.model.PerformanceInsightFigures;
import com.cryptopilot.journal.model.PerformanceLesson;
import com.cryptopilot.journal.model.enums.InsightBaseline;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Draws the lessons of the performance insights from their figures, with fixed rules and no model: each lesson names a
 * habit that cost money, says how much, and is ranked by that amount so the costliest habit comes first.
 *
 * <p>Rule: D-169 (3), D-172.
 *
 * <p>Reference: Tharp, V. K. (2007). <i>Trade Your Way to Financial Freedom</i> (2nd ed.). McGraw-Hill (expectancy in
 * R as the yardstick of a group of trades). Steenbarger, B. N. (2003). <i>The Psychology of Trading</i>. Wiley
 * (reviewing one's own trades by rule-breaking pattern).
 */
final class PerformanceLessons {

    /** The scale of every amount and R of a lesson, the one the statistics are rounded to. */
    static final int SCALE = 8;

    /** The breaches measured in R against the baseline, with the lesson each one gives. */
    private static final Map<PerformanceBreach, PerformanceLessonCode> MEASURED_BREACHES = new EnumMap<>(Map.of(
            PerformanceBreach.STOP_WIDENED, PerformanceLessonCode.STOP_WIDENED,
            PerformanceBreach.LATE_ENTRY, PerformanceLessonCode.LATE_ENTRY,
            PerformanceBreach.MANUAL_CLOSE, PerformanceLessonCode.MANUAL_CLOSE));

    private PerformanceLessons() {}

    /**
     * The lessons, the largest cost first (ties in the order of {@link PerformanceLessonCode}). A group gives a lesson
     * only when it holds at least {@code minTrades} trades and cost more than nothing:
     *
     * <ul>
     *   <li>a widened stop, a late entry, a manual close or an entry soon after a loss (D-172), measured in R against
     *       the baseline: the trades as planned
     *       when at least {@code minTrades} of them have R, otherwise breaking even. The cost is what the group's
     *       trades would have made at the baseline's expectancy, {@code baselineR × risk − net P/L}, so a larger
     *       position weighs more;
     *   <li>trades without a stop loss, when together they lost money: the cost is that loss;
     *   <li>losses beyond the stop: the cost is the leak itself.
     * </ul>
     *
     * <p>Rule: D-169 (3).
     *
     * @param figures the figures of the insights
     * @param minTrades {@code PERFORMANCE_LESSON_MIN_TRADES}, at least 1
     */
    static List<PerformanceLesson> draw(PerformanceInsightFigures figures, int minTrades) {
        Objects.requireNonNull(figures, "figures");
        if (minTrades < 1) {
            throw new IllegalArgumentException("minTrades must be at least 1: " + minTrades);
        }
        InsightGroup asPlanned = figures.asPlanned();
        boolean measured = asPlanned.tradesWithR() >= minTrades && asPlanned.expectancyR() != null;
        InsightBaseline baseline = measured ? InsightBaseline.AS_PLANNED : InsightBaseline.BREAKEVEN;
        BigDecimal baselineR = measured ? asPlanned.expectancyR() : BigDecimal.ZERO;

        List<PerformanceLesson> lessons = new ArrayList<>();
        for (Map.Entry<PerformanceBreach, PerformanceLessonCode> rule : MEASURED_BREACHES.entrySet()) {
            measured(rule.getValue(), figures.breaches().get(rule.getKey()), minTrades, baseline, baselineR)
                    .ifPresent(lessons::add);
        }
        if (figures.afterLoss() != null) {
            measured(
                            PerformanceLessonCode.AFTER_LOSS,
                            figures.afterLoss().soonAfterLoss(),
                            minTrades,
                            baseline,
                            baselineR)
                    .ifPresent(lessons::add);
        }

        InsightGroup noStop = figures.breaches().get(PerformanceBreach.NO_STOP_LOSS);
        if (noStop != null && noStop.trades() >= minTrades && noStop.netPnl().signum() < 0) {
            lessons.add(new PerformanceLesson(
                    PerformanceLessonCode.NO_STOP_LOSS,
                    noStop.trades(),
                    null,
                    null,
                    null,
                    null,
                    scaled(noStop.netPnl().negate())));
        }

        InsightLeak beyond = figures.lossBeyondStop();
        if (beyond.trades() >= minTrades && beyond.amount().signum() > 0) {
            lessons.add(new PerformanceLesson(
                    PerformanceLessonCode.LOSS_BEYOND_STOP,
                    beyond.trades(),
                    null,
                    null,
                    null,
                    scaled(beyond.r()),
                    scaled(beyond.amount())));
        }

        lessons.sort(Comparator.comparing(PerformanceLesson::impactAmount)
                .reversed()
                .thenComparing(PerformanceLesson::code));
        return List.copyOf(lessons);
    }

    /** The lesson of a group measured in R against the baseline, when it holds enough trades and cost something. */
    private static Optional<PerformanceLesson> measured(
            PerformanceLessonCode code,
            InsightGroup group,
            int minTrades,
            InsightBaseline baseline,
            BigDecimal baselineR) {
        if (group == null || group.tradesWithR() < minTrades || group.expectancyR() == null) {
            return Optional.empty();
        }
        BigDecimal impactAmount = baselineR.multiply(group.riskWithR()).subtract(group.netPnlWithR());
        BigDecimal impactR = baselineR.subtract(group.expectancyR()).multiply(BigDecimal.valueOf(group.tradesWithR()));
        if (impactAmount.signum() <= 0 || impactR.signum() <= 0) {
            return Optional.empty();
        }
        return Optional.of(new PerformanceLesson(
                code,
                group.tradesWithR(),
                group.expectancyR(),
                baseline,
                baselineR,
                scaled(impactR),
                scaled(impactAmount)));
    }

    private static BigDecimal scaled(BigDecimal value) {
        return value.setScale(SCALE, RoundingMode.HALF_UP);
    }
}

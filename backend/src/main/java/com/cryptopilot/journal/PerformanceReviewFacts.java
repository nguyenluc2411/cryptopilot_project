package com.cryptopilot.journal;

import com.cryptopilot.journal.model.enums.InsightDimension;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Every figure of the performance insights, whatever the Trader's plan, as aggregates only: no trade, pair, note or id,
 * so they can go to the LLM Provider with a review (BR-51). A mean of nothing is {@code null}. The caller gates the use
 * it makes of them ({@code AI_PERFORMANCE_CONTEXT}).
 *
 * <p>Rule: D-169 (5), D-173 (3); UC-25; BR-42, BR-51, BR-69, BR-70.
 *
 * @param trades the closed trades counted
 * @param tradesWithR the trades with a stop loss to measure R against
 * @param enoughTrades whether {@code trades} reaches {@code PERFORMANCE_MIN_TRADES}
 * @param winRate {@code wins / (wins + losses)}
 * @param averageWinR the mean realized R of the wins
 * @param averageLossR the mean realized R of the losses
 * @param expectancyR the mean realized R
 * @param totalNetPnl the sum of the net P/L
 * @param lateEntryAmount the cost of the late entries
 * @param lossBeyondStopAmount the losses beyond the planned risk
 * @param givebackAmount the open profit given back before a manual close
 * @param fees the sum of the fees
 * @param funding the sum of the signed funding, + received
 * @param asPlanned the trades with no breach
 * @param offPlan the trades with at least one breach
 * @param breaches the trades of each breach
 * @param lessons the lessons, the costliest first
 * @param minTrades {@code PERFORMANCE_MIN_TRADES}, the sample that makes the edge verdict
 * @param lessonMinTrades {@code PERFORMANCE_LESSON_MIN_TRADES}, the smallest group a lesson or an edge group rests on
 * @param afterLoss the trades opened soon after a loss against the others, or {@code null}
 * @param previous the period of the same length just before, or {@code null} when the filters have no start
 * @param edges the edge groups of at least {@code lessonMinTrades} trades
 */
public record PerformanceReviewFacts(
        long trades,
        long tradesWithR,
        boolean enoughTrades,
        BigDecimal winRate,
        BigDecimal averageWinR,
        BigDecimal averageLossR,
        BigDecimal expectancyR,
        BigDecimal totalNetPnl,
        BigDecimal lateEntryAmount,
        BigDecimal lossBeyondStopAmount,
        BigDecimal givebackAmount,
        BigDecimal fees,
        BigDecimal funding,
        Group asPlanned,
        Group offPlan,
        Map<PerformanceBreach, Group> breaches,
        List<Lesson> lessons,
        int minTrades,
        int lessonMinTrades,
        AfterLoss afterLoss,
        Previous previous,
        List<Edge> edges) {

    public PerformanceReviewFacts {
        breaches = Map.copyOf(breaches);
        lessons = List.copyOf(lessons);
        edges = List.copyOf(edges);
    }

    /**
     * The trades opened soon after a loss against the others (D-172 (1)).
     *
     * @param windowMinutes how soon after a losing exit an entry counts
     * @param soonAfterLoss the trades opened within the window
     * @param otherTrades the other trades
     * @param riskRatio their mean risk against the others', or {@code null}
     */
    public record AfterLoss(int windowMinutes, Group soonAfterLoss, Group otherTrades, BigDecimal riskRatio) {}

    /**
     * The edge of the period of the same length just before (D-169 (1)).
     *
     * @param trades its closed trades
     * @param winRate its win rate, or {@code null}
     * @param expectancyR its mean realized R, or {@code null}
     */
    public record Previous(long trades, BigDecimal winRate, BigDecimal expectancyR) {}

    /**
     * One edge group (D-172 (2)(3)).
     *
     * @param dimension what the trades are split by
     * @param key the group, as the insights name it: {@code 60-79}, {@code LONG}, {@code 1h}, {@code 08-12}
     * @param figures its figures
     */
    public record Edge(InsightDimension dimension, String key, Group figures) {}

    /**
     * The figures of one group of trades.
     *
     * @param trades the trades of the group
     * @param winRate their win rate, or {@code null}
     * @param expectancyR their mean realized R, or {@code null}
     * @param netPnl their net P/L
     */
    public record Group(long trades, BigDecimal winRate, BigDecimal expectancyR, BigDecimal netPnl) {}

    /**
     * One lesson with its figures.
     *
     * @param code the rule it comes from
     * @param trades the trades of its group
     * @param impactAmount what the group cost, above 0
     * @param impactR what it cost in R, or {@code null}
     */
    public record Lesson(PerformanceLessonCode code, long trades, BigDecimal impactAmount, BigDecimal impactR) {}
}

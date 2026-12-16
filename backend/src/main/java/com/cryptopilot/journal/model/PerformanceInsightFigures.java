package com.cryptopilot.journal.model;

import com.cryptopilot.journal.model.enums.PerformanceBreach;
import java.math.BigDecimal;
import java.util.Map;

/**
 * Every figure of the performance insights, read in one statement so they describe the same trades.
 *
 * <p>Rule: D-169; UC-25; BR-42, BR-69, BR-70.
 *
 * @param all every trade counted
 * @param averageWinR the mean realized R of the wins with R
 * @param averageLossR the mean realized R of the losses with R, negative
 * @param lateEntry the fills worse than the planned entry
 * @param lossBeyondStop the losses deeper than the planned risk, beyond what the late entry explains
 * @param givebackBeforeManualClose the open profit handed back before a manual close
 * @param totalFees the sum of the fees
 * @param totalFunding the sum of the signed funding, + received
 * @param asPlanned the trades with no breach
 * @param offPlan the trades with at least one breach
 * @param breaches the trades of each breach, every breach present
 * @param afterLoss the trades entered soon after a loss against the others (D-172)
 */
public record PerformanceInsightFigures(
        InsightGroup all,
        BigDecimal averageWinR,
        BigDecimal averageLossR,
        InsightLeak lateEntry,
        InsightLeak lossBeyondStop,
        InsightLeak givebackBeforeManualClose,
        BigDecimal totalFees,
        BigDecimal totalFunding,
        InsightGroup asPlanned,
        InsightGroup offPlan,
        Map<PerformanceBreach, InsightGroup> breaches,
        AfterLossFigures afterLoss) {

    public PerformanceInsightFigures {
        breaches = Map.copyOf(breaches);
    }
}

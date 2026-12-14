package com.cryptopilot.ai.service.impl;

import com.cryptopilot.journal.PerformanceReviewFacts;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Names each figure of a performance review with the code the review cites it by (D-169 (5)). Only aggregates go out:
 * counts, rates, R and amounts, never a trade, a pair or a note (BR-51). R and amounts are cut to two decimals and rates
 * become percentages with one, which is all a review quotes; a figure that does not exist (a mean of nothing) is left
 * out rather than sent as zero.
 *
 * <p>Rule: BR-51; D-169 (5).
 */
final class ReviewFacts {

    private ReviewFacts() {}

    static Map<String, Object> of(PerformanceReviewFacts facts) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("TRADES", facts.trades());
        out.put("TRADES_WITH_R", facts.tradesWithR());
        out.put("ENOUGH_TRADES", facts.enoughTrades());
        percent(out, "WIN_RATE_PCT", facts.winRate());
        two(out, "AVERAGE_WIN_R", facts.averageWinR());
        two(out, "AVERAGE_LOSS_R", facts.averageLossR());
        two(out, "EXPECTANCY_R", facts.expectancyR());
        two(out, "NET_PNL", facts.totalNetPnl());
        two(out, "LEAK_LATE_ENTRY_AMOUNT", facts.lateEntryAmount());
        two(out, "LEAK_LOSS_BEYOND_STOP_AMOUNT", facts.lossBeyondStopAmount());
        two(out, "LEAK_GIVEBACK_BEFORE_MANUAL_CLOSE_AMOUNT", facts.givebackAmount());
        two(out, "FEES", facts.fees());
        two(out, "FUNDING", facts.funding());
        group(out, "AS_PLANNED", facts.asPlanned());
        group(out, "OFF_PLAN", facts.offPlan());
        for (PerformanceBreach breach : PerformanceBreach.values()) {
            PerformanceReviewFacts.Group figures = facts.breaches().get(breach);
            if (figures != null) {
                group(out, "BREACH_" + breach.name(), figures);
            }
        }
        for (PerformanceReviewFacts.Lesson lesson : facts.lessons()) {
            String prefix = "LESSON_" + lesson.code().name();
            out.put(prefix + "_TRADES", lesson.trades());
            two(out, prefix + "_AMOUNT", lesson.impactAmount());
            two(out, prefix + "_R", lesson.impactR());
        }
        return out;
    }

    private static void group(Map<String, Object> out, String prefix, PerformanceReviewFacts.Group group) {
        out.put(prefix + "_TRADES", group.trades());
        if (group.trades() == 0) {
            return;
        }
        percent(out, prefix + "_WIN_RATE_PCT", group.winRate());
        two(out, prefix + "_EXPECTANCY_R", group.expectancyR());
        two(out, prefix + "_NET_PNL", group.netPnl());
    }

    private static void two(Map<String, Object> out, String code, BigDecimal value) {
        if (value != null) {
            out.put(code, value.setScale(2, RoundingMode.HALF_UP).toPlainString());
        }
    }

    private static void percent(Map<String, Object> out, String code, BigDecimal ratio) {
        if (ratio != null) {
            out.put(
                    code,
                    ratio.movePointRight(2).setScale(1, RoundingMode.HALF_UP).toPlainString());
        }
    }
}

package com.cryptopilot.ai.service.impl;

import com.cryptopilot.journal.PerformanceReviewFacts;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Names each figure of a performance review with the code the review cites it by (D-169 (5), D-173 (3)). Only
 * aggregates go out: counts, rates, R and amounts, never a trade, a pair or a note (BR-51). R and amounts are cut to two
 * decimals and rates become percentages with one, which is all a review quotes; a figure that does not exist (a mean
 * of nothing) is left out rather than sent as zero.
 *
 * <p>Rule: BR-51; D-169 (5), D-173.
 */
final class ReviewFacts {

    private ReviewFacts() {}

    static Map<String, Object> of(PerformanceReviewFacts facts) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("TRADES", facts.trades());
        out.put("TRADES_WITH_R", facts.tradesWithR());
        out.put("ENOUGH_TRADES", facts.enoughTrades());
        out.put("MIN_TRADES", facts.minTrades());
        out.put("LESSON_MIN_TRADES", facts.lessonMinTrades());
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
        PerformanceReviewFacts.AfterLoss afterLoss = facts.afterLoss();
        if (afterLoss != null) {
            out.put("AFTER_LOSS_WINDOW_MINUTES", afterLoss.windowMinutes());
            group(out, "AFTER_LOSS", afterLoss.soonAfterLoss());
            group(out, "NOT_AFTER_LOSS", afterLoss.otherTrades());
            two(out, "AFTER_LOSS_RISK_RATIO", afterLoss.riskRatio());
        }
        PerformanceReviewFacts.Previous previous = facts.previous();
        if (previous != null) {
            out.put("PREVIOUS_TRADES", previous.trades());
            if (previous.trades() > 0) {
                percent(out, "PREVIOUS_WIN_RATE_PCT", previous.winRate());
                two(out, "PREVIOUS_EXPECTANCY_R", previous.expectancyR());
            }
        }
        for (PerformanceReviewFacts.Edge edge : facts.edges()) {
            group(out, "EDGE_" + edge.dimension().name() + "_" + codePart(edge.key()), edge.figures());
        }
        return out;
    }

    /**
     * The hash of the figures, the same for the same figures in any order: a review written from them is read back
     * instead of being written again (D-173 (2)). It identifies the figures without keeping them (BR-51).
     */
    static String hash(Map<String, Object> facts) {
        StringBuilder canonical = new StringBuilder();
        new TreeMap<>(facts)
                .forEach((code, value) ->
                        canonical.append(code).append('=').append(value).append('\n'));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }

    /** An edge group's key as part of a code: {@code 60-79} → {@code 60_79}, {@code 1h} → {@code 1H}. */
    static String codePart(String key) {
        return key.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_");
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

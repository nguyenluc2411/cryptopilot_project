package com.cryptopilot.journal.model;

import java.math.BigDecimal;

/**
 * The figures of one group of the performance insights: all trades, the trades as planned, those off plan, or those of
 * one breach. A mean of nothing, or a division by zero, is {@code null}.
 *
 * <p>Rule: D-169; UC-25; BR-42, BR-70.
 *
 * @param trades the closed trades of the group
 * @param wins trades with a net P/L above 0
 * @param losses trades with a net P/L below 0
 * @param winRate {@code wins / (wins + losses)}, {@code null} without a win or a loss
 * @param netPnl the sum of the net P/L, 0 without trades
 * @param tradesWithR the trades with a risk to measure R against
 * @param expectancyR the mean realized R of those trades
 * @param riskWithR the sum of the risk of those trades
 * @param netPnlWithR the sum of the net P/L of those trades
 */
public record InsightGroup(
        long trades,
        long wins,
        long losses,
        BigDecimal winRate,
        BigDecimal netPnl,
        long tradesWithR,
        BigDecimal expectancyR,
        BigDecimal riskWithR,
        BigDecimal netPnlWithR) {}

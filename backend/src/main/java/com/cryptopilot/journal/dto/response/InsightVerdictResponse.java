package com.cryptopilot.journal.dto.response;

import java.math.BigDecimal;

/**
 * Whether the Trader has an edge: the expectancy in R split into how often and how much the trades win and lose, and
 * whether there are enough trades to judge. Shown on every plan.
 *
 * <p>Rule: D-169 (1)(4); UC-25; BR-42, BR-70.
 *
 * @param trades the closed trades counted
 * @param tradesWithR the trades with a stop loss to measure R against
 * @param minTrades {@code PERFORMANCE_MIN_TRADES}
 * @param enoughTrades whether {@code trades} reaches {@code minTrades}
 * @param winRate {@code wins / (wins + losses)}, {@code null} without a win or a loss
 * @param averageWinR the mean realized R of the wins with R
 * @param averageLossR the mean realized R of the losses with R, negative
 * @param expectancyR the mean realized R, what a trade earns on average per unit of risk
 * @param totalNetPnl the sum of the net P/L
 */
public record InsightVerdictResponse(
        long trades,
        long tradesWithR,
        int minTrades,
        boolean enoughTrades,
        BigDecimal winRate,
        BigDecimal averageWinR,
        BigDecimal averageLossR,
        BigDecimal expectancyR,
        BigDecimal totalNetPnl) {}

package com.cryptopilot.journal.dto.response;

import java.math.BigDecimal;

/**
 * The figures of one group of trades in the as-planned comparison.
 *
 * <p>Rule: D-169 (3); UC-25; BR-42, BR-70.
 *
 * @param trades the trades of the group
 * @param wins trades with a net P/L above 0
 * @param losses trades with a net P/L below 0
 * @param winRate {@code wins / (wins + losses)}, {@code null} without a win or a loss
 * @param netPnl the sum of the net P/L
 * @param tradesWithR the trades with R
 * @param expectancyR the mean realized R, {@code null} without a trade with R
 */
public record InsightGroupResponse(
        long trades,
        long wins,
        long losses,
        BigDecimal winRate,
        BigDecimal netPnl,
        long tradesWithR,
        BigDecimal expectancyR) {}

package com.cryptopilot.journal.model;

import java.math.BigDecimal;

/**
 * The trades entered soon after a loss, against the others, and the risk each side took.
 *
 * <p>Rule: D-169 (3), D-172.
 *
 * @param soonAfterLoss the trades entered within the window after one of the Trader's losing trades closed
 * @param otherTrades the other trades
 * @param averageRiskAfterLoss the mean risk, in the quote currency, of the first group's trades with a risk
 * @param averageRiskOtherwise the mean risk of the second group's trades with a risk
 */
public record AfterLossFigures(
        InsightGroup soonAfterLoss,
        InsightGroup otherTrades,
        BigDecimal averageRiskAfterLoss,
        BigDecimal averageRiskOtherwise) {}

package com.cryptopilot.journal.dto.response;

import java.math.BigDecimal;

/**
 * How the Trader trades right after a loss: the trades entered soon after one of their losing trades closed, against
 * the others, and whether they took a larger risk on them.
 *
 * <p>Rule: D-169 (3), D-172; UC-25; BR-42.
 *
 * @param windowMinutes {@code PERFORMANCE_AFTER_LOSS_MINUTES}: how soon after a loss an entry counts
 * @param soonAfterLoss the trades entered within the window
 * @param otherTrades the other trades
 * @param averageRiskAfterLoss the mean risk in the quote currency of the first group, {@code null} without a risk
 * @param averageRiskOtherwise the mean risk of the second group, {@code null} without a risk
 * @param riskRatio {@code averageRiskAfterLoss / averageRiskOtherwise}, above 1 when more was risked after a loss;
 *     {@code null} when either is missing
 */
public record InsightAfterLossResponse(
        int windowMinutes,
        InsightGroupResponse soonAfterLoss,
        InsightGroupResponse otherTrades,
        BigDecimal averageRiskAfterLoss,
        BigDecimal averageRiskOtherwise,
        BigDecimal riskRatio) {}

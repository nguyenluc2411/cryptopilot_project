package com.cryptopilot.trading;

import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.EntryType;
import com.cryptopilot.trading.model.enums.MarginMode;
import com.cryptopilot.trading.model.enums.PlanStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * What a Trader's plan shows to other members when its owner shares it in a community post: its levels and its risk
 * panel as ratios and percentages. The capital, the quantity, the notional, the margin, every money amount sized from
 * them and the free-text note are left out on purpose, so a shared plan tells nothing about the size of the account.
 *
 * <p>Rule: UC-27; D-165 (2); A-69.
 *
 * @param planId the plan
 * @param pairId the pair
 * @param market the market
 * @param direction LONG or SHORT
 * @param entryType MARKET, LIMIT or STOP
 * @param entryPrice the planned entry price
 * @param stopLoss the stop loss
 * @param takeProfit the take profit
 * @param invalidationPrice the price past which the setup no longer holds, or {@code null}
 * @param riskPercent the share of the capital risked, in percent
 * @param leverage the leverage on Futures, {@code null} on Spot
 * @param marginMode the margin mode on Futures, {@code null} on Spot
 * @param analysisTimeframe the timeframe the plan was made on
 * @param setupScoreAtPlan the setup score when the plan was saved, or {@code null}
 * @param setupScorePreset the preset of that score, or {@code null}
 * @param riskRewardRatio reward / risk, or {@code null} when not computed
 * @param netRiskReward the risk/reward after fees, or {@code null}
 * @param status the plan's status now
 * @param activatedAt when the plan was first activated, or {@code null} if never
 */
public record SharedPlan(
        UUID planId,
        UUID pairId,
        MarketType market,
        Direction direction,
        EntryType entryType,
        BigDecimal entryPrice,
        BigDecimal stopLoss,
        BigDecimal takeProfit,
        BigDecimal invalidationPrice,
        BigDecimal riskPercent,
        Integer leverage,
        MarginMode marginMode,
        String analysisTimeframe,
        BigDecimal setupScoreAtPlan,
        String setupScorePreset,
        BigDecimal riskRewardRatio,
        BigDecimal netRiskReward,
        PlanStatus status,
        Instant activatedAt) {

    public SharedPlan {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(pairId, "pairId");
        Objects.requireNonNull(market, "market");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(status, "status");
    }
}

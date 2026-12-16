package com.cryptopilot.community.dto.response;

import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.EntryType;
import com.cryptopilot.trading.model.enums.MarginMode;
import com.cryptopilot.trading.model.enums.PlanStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The plan a post shares (D-165): its card as it was when the post was published, and its outcome now. No capital,
 * quantity, notional, margin or amount is part of it.
 *
 * <p>Rule: UC-26, UC-27; D-165; A-69.
 *
 * @param planId the plan; only its author can open it
 * @param symbol the pair's symbol when it was shared
 * @param market SPOT or FUTURES
 * @param direction LONG or SHORT
 * @param entryType MARKET, LIMIT or STOP
 * @param entryPrice the planned entry
 * @param stopLoss the stop loss
 * @param takeProfit the take profit
 * @param invalidationPrice the invalidation price, or {@code null}
 * @param riskPercent the share of the capital risked, in percent
 * @param leverage the leverage on Futures, {@code null} on Spot
 * @param marginMode the margin mode on Futures, {@code null} on Spot
 * @param analysisTimeframe the timeframe the plan was made on
 * @param setupScoreAtPlan the setup score when the plan was saved, or {@code null}
 * @param setupScorePreset the preset of that score, or {@code null}
 * @param riskRewardRatio reward / risk, or {@code null}
 * @param netRiskReward the risk/reward after fees, or {@code null}
 * @param statusAtShare the plan's status when it was shared
 * @param activatedAt when the plan was first activated, or {@code null}
 * @param sharedAt when the post was published
 * @param outcome how the plan stands now
 */
public record SharedPlanResponse(
        UUID planId,
        String symbol,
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
        PlanStatus statusAtShare,
        Instant activatedAt,
        Instant sharedAt,
        SharedPlanOutcomeResponse outcome) {}

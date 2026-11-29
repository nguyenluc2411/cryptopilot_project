package com.cryptopilot.paper.event;

import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.trading.model.enums.Direction;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A plan's entry filled on the demo account, but its stop loss could not be placed: the price had already reached it,
 * or the levels no longer fit the pair's filters. Published inside the fill's transaction, which commits; the Trader
 * is told (MSG59) and sets the levels on the plan detail.
 *
 * <p>Rule: BR-35; D-117; RF-33.
 *
 * @param planId the plan
 * @param userId the Trader
 * @param market SPOT or FUTURES
 * @param direction LONG or SHORT
 * @param symbol the pair's symbol, or {@code null} when it could not be read
 * @param stopLossReached whether the price had already reached the stop loss, else the levels did not fit the pair
 * @param at when the entry filled
 */
public record PlanEntryUnprotected(
        UUID planId,
        UUID userId,
        MarketType market,
        Direction direction,
        String symbol,
        boolean stopLossReached,
        Instant at) {

    public PlanEntryUnprotected {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(market, "market");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(at, "at");
    }
}

package com.cryptopilot.trading;

import com.cryptopilot.trading.model.enums.PositionStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Where the positions of filled plans are kept. The {@code trading} module declares it and the module that owns the
 * journal implements it, so the dependency points from the journal to here, never back. Unlike the optional ports of
 * other modules, a bean must exist: a fill never commits without its journal record.
 *
 * <p>Rule: BR-34, BR-35, BR-62, BR-29; UC-20; D-63, D-97, D-119.
 */
public interface TradeJournal {

    /** The position of the plan, or empty when the plan never filled. */
    Optional<RecordedPosition> positionOf(UUID planId);

    /** The position status of each plan that has a record; plans without one are absent from the map. */
    Map<UUID, PositionStatus> positionStatuses(Collection<UUID> planIds);

    /**
     * Changes the stop loss and take profit of an OPEN position with a compare-and-set on its status and version,
     * inside the caller's transaction, and records the change in the position's history: of a change and an exit that
     * read the same version, exactly one changes the row (D-119 (5)).
     *
     * <p>Rule: BR-35; UC-21; D-119 (5), D-124.
     *
     * @return the position at its new version; empty when it was no longer OPEN at that version
     */
    Optional<OpenTrade> changeSimulatedLevels(SimulatedLevelChange change);

    /** The OPEN simulated positions of one user, with their current levels: the open risk of BR-29 (D-124). */
    List<OpenTrade> openSimulatedTrades(UUID userId);

    /** The current and original levels of the plan's position and the history of their changes (D-124). */
    Optional<PositionLevels> levelsOf(UUID planId);

    /**
     * Adds the learning data of the plan's entry fill to the record the paper fill has just opened, in the fill's
     * transaction (BR-70): the deviation from the planned entry, the risk, the setup scores and the indicators.
     *
     * @return the record's id; empty when the plan has no record
     */
    Optional<UUID> recordFillLearning(UUID planId, SimulatedFillLearning learning);

    /**
     * Closes the OPEN Spot position of a plan whose rest is below the pair's step, which no order can sell (UC-21):
     * MANUAL, the rest exiting at the exit's price, its result in USDT at the exit's quote rate. Joins the caller's
     * transaction; a position not OPEN is left as it is.
     *
     * @throws com.cryptopilot.common.exception.BusinessException {@code MARKET_PRICE_UNAVAILABLE} when a rest is left
     *     and the exit has no quote rate
     */
    void closeRemainder(UUID positionId, SpotExitPrice exit, Instant at);

    /** The pairs of the Trader's OPEN Spot records that paper buys opened: what a Spot wallet reset closes (D-86). */
    Set<UUID> openSpotPairs(UUID userId);

    /**
     * Closes the Trader's OPEN Spot records that paper buys opened, at each pair's last price, MANUAL, as the Spot
     * wallet goes back to its grant (D-86). Joins the caller's transaction, after its paper lock.
     *
     * <p>Rule: D-86; BR-35; RF-35.
     *
     * @param prices the exit price of every pair {@link #openSpotPairs} named
     * @throws com.cryptopilot.common.exception.BusinessException {@code MARKET_PRICE_UNAVAILABLE} when a pair has
     *     none
     */
    void closeSpotOnReset(UUID userId, Map<UUID, SpotExitPrice> prices, Instant at);
}

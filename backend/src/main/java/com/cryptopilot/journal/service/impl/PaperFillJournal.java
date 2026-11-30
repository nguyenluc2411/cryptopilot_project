package com.cryptopilot.journal.service.impl;

import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.util.Rounding;
import com.cryptopilot.journal.entity.TradingJournal;
import com.cryptopilot.journal.repository.TradingJournalRepository;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.event.PaperFuturesPositionFilled;
import com.cryptopilot.paper.event.PaperSpotFilled;
import com.cryptopilot.trading.PlanOrderTerms;
import com.cryptopilot.trading.SpotExitPrice;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.event.PositionClosed;
import com.cryptopilot.trading.model.enums.CloseReason;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.LiquidityRole;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The journal's side of paper trading (RF-35): every paper fill is recorded in the fill's own transaction, so a fill
 * and its record commit or roll back together.
 *
 * <ul>
 *   <li>Spot: a buy order opens one LONG record, its later fills add to it at their average price. A sale closes the
 *       Trader's open Spot records of the pair, each by the part of the sale it takes: a plan's sale its own record
 *       first, then the demo orders' records, oldest first in each; a sale without a plan the demo orders' records
 *       only, never a plan's. A record with less than one step of the pair left closes at the average of its sales.
 *       Amounts are in USDT, a non-USDT quote converted at the fill's rate (F7).
 *   <li>Futures: one record per position, opened by its first fill and following its entry and largest quantity;
 *       closed with the position's own average close price, realised PnL, fees and funding.
 * </ul>
 *
 * <p>A record whose order carries a plan is SIMULATED with the plan's levels; any other is DEMO_ORDER without levels
 * (no stop loss). A plan has one record: a second order of it records as a demo order. A sale or close of what was
 * bought before the journal followed paper trading (V77), or the grant's coin, finds no record and changes nothing.
 *
 * <p>Rule: BM04 F-06, F-07; BR-35 to BR-38; D-97, D-117; RF-33, RF-35.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PaperFillJournal {

    private static final Logger log = LoggerFactory.getLogger(PaperFillJournal.class);

    private final TradingJournalRepository records;
    private final TradingPlanApi plans;
    private final MarketApi market;
    private final ApplicationEventPublisher events;
    private final EntityManager entities;
    private final Clock clock;

    /** A Spot fill: a buy opens or adds to its order's record; a sale closes open records, its plan's first. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void on(PaperSpotFilled fill) {
        if (fill.buy()) {
            bought(fill);
        } else {
            sold(fill);
        }
    }

    /** A Futures fill: the position's record is opened, follows the position, and closes with it. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void on(PaperFuturesPositionFilled fill) {
        Optional<TradingJournal> found = records.findByPaperPositionId(fill.positionId());
        UUID id;
        if (found.isPresent()) {
            id = found.get().getId();
        } else if (fill.opened()) {
            Optional<PlanOrderTerms> plan = planOf(fill.orderPlanId());
            TradingJournal record = records.saveAndFlush(TradingJournal.openFromPaper(
                    fill.userId(),
                    fill.pairId(),
                    plan.map(PlanOrderTerms::planId).orElse(null),
                    MarketType.FUTURES,
                    fill.longPosition() ? Direction.LONG : Direction.SHORT,
                    fill.leverage(),
                    fill.entryPrice(),
                    fill.maxQuantity(),
                    fill.openedAt() == null ? fill.at() : fill.openedAt(),
                    fill.maker() ? LiquidityRole.MAKER : LiquidityRole.TAKER,
                    Rounding.toAmount(fill.openingFee() == null ? fill.feeAmount() : fill.openingFee()),
                    plan.map(PlanOrderTerms::stopLoss).orElse(null),
                    plan.map(PlanOrderTerms::takeProfit).orElse(null),
                    null,
                    fill.positionId()));
            id = record.getId();
            log.info("RF-35 journal {} opened for Futures position {} ({})", id, fill.positionId(), record.getSource());
        } else {
            return;
        }
        if (fill.open()) {
            // The first fill's fee is the new record's entry fee; each later opening fill adds its own (F8).
            BigDecimal added = found.isPresent() && fill.opened() && fill.openingFee() != null
                    ? fill.openingFee()
                    : BigDecimal.ZERO;
            records.followPosition(id, fill.maxQuantity(), fill.entryPrice(), fill.leverage(), added, clock.instant());
            refreshed(id);
            return;
        }
        int closed = records.closePosition(
                id,
                fill.maxQuantity(),
                fill.entryPrice(),
                fill.closeAvgPrice() == null ? fill.price() : fill.closeAvgPrice(),
                fill.at(),
                futuresReason(fill).name(),
                Rounding.toAmount(fill.realizedPnl()),
                Rounding.toAmount(fill.feeAmount()),
                fill.fundingAmount() == null ? null : Rounding.toAmount(fill.fundingAmount()),
                clock.instant());
        TradingJournal record = refreshed(id);
        if (closed == 1) {
            announceClose(record);
        }
        log.info("RF-35 journal {} closed with Futures position {}", id, fill.positionId());
    }

    private void bought(PaperSpotFilled fill) {
        Optional<TradingJournal> found = records.findByPaperOrderId(fill.orderId());
        if (found.isPresent()) {
            records.addToEntry(
                    found.get().getId(),
                    fill.price(),
                    fill.baseHeld(),
                    filledInUsdt(fill.feeInQuote(), fill, "entry fee"),
                    clock.instant());
            refreshed(found.get().getId());
            return;
        }
        Optional<PlanOrderTerms> plan = planOf(fill.planId());
        TradingJournal record = records.saveAndFlush(TradingJournal.openFromPaper(
                fill.userId(),
                fill.pairId(),
                plan.map(PlanOrderTerms::planId).orElse(null),
                MarketType.SPOT,
                Direction.LONG,
                null,
                fill.price(),
                // The coin the buy left: its fee was taken in it (TR-13), so a sale of all of it closes the record.
                fill.baseHeld(),
                fill.at(),
                fill.maker() ? LiquidityRole.MAKER : LiquidityRole.TAKER,
                filledInUsdt(fill.feeInQuote(), fill, "entry fee"),
                plan.map(PlanOrderTerms::stopLoss).orElse(null),
                plan.map(PlanOrderTerms::takeProfit).orElse(null),
                fill.orderId(),
                null));
        log.info("RF-35 journal {} opened by Spot order {} ({})", record.getId(), fill.orderId(), record.getSource());
    }

    private void sold(PaperSpotFilled fill) {
        BigDecimal left = fill.quantity();
        String reason = spotReason(fill.orderType()).name();
        BigDecimal step = spotStep(fill.pairId());
        for (TradingJournal record : records.findOpenPaperSpot(fill.userId(), fill.pairId(), fill.planId())) {
            if (left.signum() <= 0) {
                break;
            }
            BigDecimal closed = record.getExitQuantity() == null ? BigDecimal.ZERO : record.getExitQuantity();
            BigDecimal open = record.getQuantity().subtract(closed);
            BigDecimal taken = open.min(left);
            if (taken.signum() <= 0) {
                continue;
            }
            BigDecimal share = taken.divide(fill.quantity(), MathContext.DECIMAL64);
            BigDecimal realized = fill.price().subtract(record.getEntryPrice()).multiply(taken);
            Instant now = clock.instant();
            records.addExit(
                    record.getId(),
                    taken,
                    fill.price().multiply(taken),
                    Rounding.toAmount(filledInUsdt(realized, fill, "result")),
                    Rounding.toAmount(filledInUsdt(fill.feeInQuote().multiply(share), fill, "exit fee")),
                    now);
            boolean soldOut = open.subtract(taken).compareTo(step) < 0
                    && records.closeSoldOut(record.getId(), step, fill.at(), reason, now) == 1;
            TradingJournal current = refreshed(record.getId());
            if (soldOut) {
                announceClose(current);
                log.info("RF-35 journal {} closed by Spot order {} ({})", record.getId(), fill.orderId(), reason);
            }
            left = left.subtract(taken);
        }
    }

    /**
     * Closes an OPEN Spot record of a plan whose rest is below the pair's step, so no order can sell it (UC-21): the
     * rest exits at the exit's price with no fee, its result written in USDT at the exit's quote rate, the close is
     * MANUAL and announced as any plan close (MSG23).
     *
     * <p>Rule: BR-35; RF-33, RF-35.
     *
     * @throws BusinessException {@code MARKET_PRICE_UNAVAILABLE} when a rest is left and its quote has no USDT rate
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closeRemainder(UUID id, SpotExitPrice exit, Instant at) {
        TradingJournal record = refreshed(id);
        if (record.getStatus() != com.cryptopilot.trading.model.enums.PositionStatus.OPEN
                || record.getPaperOrderId() == null) {
            return;
        }
        BigDecimal sold = record.getExitQuantity() == null ? BigDecimal.ZERO : record.getExitQuantity();
        BigDecimal rest = record.getQuantity().subtract(sold);
        Instant now = clock.instant();
        if (rest.signum() > 0) {
            BigDecimal realized = exit.price().subtract(record.getEntryPrice()).multiply(rest);
            records.addExit(
                    id,
                    rest,
                    exit.price().multiply(rest),
                    Rounding.toAmount(closedInUsdt(realized, exit, record)),
                    BigDecimal.ZERO,
                    now);
        }
        BigDecimal step = spotStep(record.getPairId());
        if (records.closeSoldOut(id, step, at, CloseReason.MANUAL.name(), now) == 1) {
            announceClose(refreshed(id));
            log.info("RF-35 journal {} closed without an order: {} left below the step {}", id, rest, step);
        }
    }

    /**
     * Closes every OPEN Spot record of the Trader that a paper buy opened, as the Spot wallet goes back to its grant
     * (D-86): the rest exits at the pair's last price with no fee, MANUAL, in the reset's transaction. A plan's record
     * is announced as any plan close is.
     *
     * <p>Rule: D-86; BR-35; RF-35.
     * <p>Reference: Fowler, M. (2002). Patterns of Enterprise Application Architecture, Unit of Work.
     *
     * @param prices the last price of each pair the Trader holds a record of, with its quote's USDT rate
     * @throws BusinessException {@code MARKET_PRICE_UNAVAILABLE} when a pair of a record has no price or its quote no
     *     USDT rate; the reset rolls back
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closeSpotOnReset(UUID userId, Map<UUID, SpotExitPrice> prices, Instant at) {
        for (TradingJournal record : records.findOpenPaperSpotOf(userId)) {
            SpotExitPrice exit = prices.get(record.getPairId());
            if (exit == null) {
                throw new BusinessException(
                        ErrorCode.MARKET_PRICE_UNAVAILABLE,
                        "no last price for pair " + record.getPairId() + " to close journal " + record.getId());
            }
            BigDecimal sold = record.getExitQuantity() == null ? BigDecimal.ZERO : record.getExitQuantity();
            BigDecimal rest = record.getQuantity().subtract(sold);
            Instant now = clock.instant();
            if (rest.signum() > 0) {
                BigDecimal realized =
                        exit.price().subtract(record.getEntryPrice()).multiply(rest);
                records.addExit(
                        record.getId(),
                        rest,
                        exit.price().multiply(rest),
                        Rounding.toAmount(closedInUsdt(realized, exit, record)),
                        BigDecimal.ZERO,
                        now);
            }
            if (records.closeSoldOut(record.getId(), spotStep(record.getPairId()), at, CloseReason.MANUAL.name(), now)
                    == 1) {
                announceClose(refreshed(record.getId()));
                log.info("D-86 journal {} closed by the Spot wallet reset of {}", record.getId(), userId);
            }
        }
    }

    /**
     * {@code amount} of the fill's quote coin in USDT (F7). A fill has already happened on the wallet, so a missing
     * rate never stops it: the journal's USDT column gets 0, never an amount in another coin, and a warning tagged
     * {@code USDT_RATE_MISSING} names the user, pair, order and amount, so such a 0 can be told from a real one in the
     * logs. Marking the record itself would need a column (a known gap, left for a later migration).
     */
    private static BigDecimal filledInUsdt(BigDecimal amount, PaperSpotFilled fill, String what) {
        if (fill.quoteUsdtRate() == null) {
            log.warn(
                    "RF-35 USDT_RATE_MISSING user {} pair {} Spot order {}: its {} of {} in the quote coin is"
                            + " written as 0 USDT, not a real result",
                    fill.userId(),
                    fill.pairId(),
                    fill.orderId(),
                    what,
                    amount);
            return BigDecimal.ZERO;
        }
        return amount.multiply(fill.quoteUsdtRate());
    }

    /**
     * {@code amount} of the exit's quote coin in USDT, for a close the system makes without a fill (a rest below the
     * step, a reset): it can wait for a rate, so without one it is refused rather than written wrong.
     */
    private static BigDecimal closedInUsdt(BigDecimal amount, SpotExitPrice exit, TradingJournal record) {
        if (exit.quoteUsdtRate() == null) {
            throw new BusinessException(
                    ErrorCode.MARKET_PRICE_UNAVAILABLE,
                    "no USDT rate for the quote of pair " + record.getPairId() + " to close journal " + record.getId());
        }
        return amount.multiply(exit.quoteUsdtRate());
    }

    /** The pair's Spot step; without the pair, the smallest amount, so only an exact sale closes a record. */
    private BigDecimal spotStep(UUID pairId) {
        return market.tradablePair(pairId, MarketType.SPOT)
                .map(pair -> pair.filters().stepSize())
                .filter(step -> step.signum() > 0)
                .orElse(BigDecimal.ONE.movePointLeft(Rounding.AMOUNT_SCALE));
    }

    /**
     * The record as the update left it. The updates run inside the paper fill and do not clear the persistence
     * context, which holds the fill's wallet balances still to be written (RF-33); only this record is read again.
     */
    private TradingJournal refreshed(UUID id) {
        TradingJournal record = entities.find(TradingJournal.class, id);
        entities.refresh(record);
        return record;
    }

    /**
     * A plan's position closed on the demo account: announced as any closed plan position is, for MSG23 and the
     * Trader's live position feed (BR-35, BR-38). A demo order's record has no plan and announces nothing.
     */
    private void announceClose(TradingJournal record) {
        if (record.getPlanId() == null) {
            return;
        }
        BigDecimal realized = record.getRealizedPnl() == null ? BigDecimal.ZERO : record.getRealizedPnl();
        BigDecimal fees = record.getFeeAmount() == null ? BigDecimal.ZERO : record.getFeeAmount();
        BigDecimal funding = record.getFundingFeeAmount() == null ? BigDecimal.ZERO : record.getFundingFeeAmount();
        events.publishEvent(new PositionClosed(
                record.getId(),
                record.getPlanId(),
                record.getUserId(),
                record.getMarket(),
                record.getPairId(),
                market.tradablePair(record.getPairId(), record.getMarket())
                        .map(TradablePair::symbol)
                        .orElse(null),
                record.getCloseReason(),
                record.getExitPrice(),
                record.getRealizedPnl(),
                record.getFeeAmount(),
                Rounding.toAmount(realized.subtract(fees).add(funding)),
                record.isFundingIncomplete(),
                record.getExitTime()));
    }

    /** The plan of the order, when it has none recorded yet: a plan results in one trade. */
    private Optional<PlanOrderTerms> planOf(UUID planId) {
        if (planId == null || records.existsByPlanId(planId)) {
            return Optional.empty();
        }
        return plans.terms(planId);
    }

    /** A Spot sale by a stop is a stop loss, by a take profit (an OCO's limit maker included) a take profit. */
    static CloseReason spotReason(String orderType) {
        if (orderType.startsWith("STOP_LOSS")) {
            return CloseReason.STOP_LOSS;
        }
        if (orderType.startsWith("TAKE_PROFIT") || orderType.equals("LIMIT_MAKER")) {
            return CloseReason.TAKE_PROFIT;
        }
        return CloseReason.MANUAL;
    }

    /** A liquidated position is LIQUIDATION; a close by a take profit or stop order names it; any other is MANUAL. */
    static CloseReason futuresReason(PaperFuturesPositionFilled fill) {
        if ("LIQUIDATION".equals(fill.closeReason())) {
            return CloseReason.LIQUIDATION;
        }
        if (fill.orderType().startsWith("TAKE_PROFIT")) {
            return CloseReason.TAKE_PROFIT;
        }
        if (fill.orderType().startsWith("STOP")) {
            return CloseReason.STOP_LOSS;
        }
        return CloseReason.MANUAL;
    }
}

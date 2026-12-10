package com.cryptopilot.paper.service.impl;

import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.exception.FieldValidationException;
import com.cryptopilot.common.exception.ResourceNotFoundException;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.PairCoins;
import com.cryptopilot.market.PairFilters;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.entity.PaperBalance;
import com.cryptopilot.paper.entity.PaperOrder;
import com.cryptopilot.paper.entity.PlanOrderScope;
import com.cryptopilot.paper.event.PlanEntryUnprotected;
import com.cryptopilot.paper.model.PaperAccount;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.model.enums.WalletType;
import com.cryptopilot.paper.repository.PaperBalanceRepository;
import com.cryptopilot.paper.repository.PaperFillRepository;
import com.cryptopilot.paper.repository.PaperOrderRepository;
import com.cryptopilot.trading.PlanOrderTerms;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.model.enums.Direction;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * Gives a plan's filled entry its take profit and stop loss (RF-33, D-117): when the entry fills (both settlements)
 * and when an entry that filled in part is cancelled or expires (the Spot and Futures order paths, the Spot lists).
 * Taken out of {@link PaperPlanServiceImpl}, which places a plan's orders, so the order paths depend on this alone
 * rather than on the whole plan engine.
 *
 * <p>Rule: BR-35, BR-71; D-117; RF-33.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class PlanEntryProtection {

    private static final Logger log = LoggerFactory.getLogger(PlanEntryProtection.class);

    /** The statuses an entry ends in without filling in full. */
    private static final Set<OrderStatus> ENDED = Set.of(OrderStatus.CANCELED, OrderStatus.EXPIRED);

    /** Set while a plan ends its own orders (close, new levels): those place or sell what follows themselves. */
    private static final ThreadLocal<Boolean> ENDING_OWN = new ThreadLocal<>();

    private final TradingPlanApi plans;
    private final PaperOrderRepository orders;
    private final MarketApi market;
    private final PaperBalanceRepository balances;
    private final PaperFillRepository fills;
    /**
     * Provided, not injected: a Spot entry's OCO is placed through the lists, whose placement reaches the Spot
     * settlement, which calls this protection on a fill.
     */
    private final ObjectProvider<PaperOrderLists> spotLists;

    private final FuturesOrderLists futuresLists;
    private final FuturesMargins margins;
    private final ApplicationEventPublisher events;

    /**
     * Runs {@code work} as a plan ending its own orders: an entry it cancels is not protected here, the plan places or
     * sells what follows itself. Nests: the flag of an outer call is restored after.
     */
    static <T> T endingOwn(Supplier<T> work) {
        Boolean before = ENDING_OWN.get();
        ENDING_OWN.set(Boolean.TRUE);
        try {
            return work.get();
        } finally {
            if (before == null) {
                ENDING_OWN.remove();
            } else {
                ENDING_OWN.set(before);
            }
        }
    }

    /**
     * Gives a plan's entry that has just filled its take profit and stop loss when none works yet: a MARKET or STOP
     * entry (a LIMIT entry's wait in its group). Called by both settlements in the fill's transaction, once the wallet
     * or position changed. Every check runs first; only internal, non-transactional code places the orders, so a level
     * no longer valid is skipped, logged and told to the Trader ({@link PlanEntryUnprotected}, MSG59) and the fill
     * always commits. A take profit no longer valid is dropped and the stop loss placed alone.
     *
     * <p>Rule: BR-35, BR-71; D-117; RF-33.
     * <p>Reference: Spring Framework Reference, Transaction Management, rollback rules.
     *
     * @param price the fill's price, the reference when the market has no current price
     */
    void protectFilledEntry(PaperAccount account, PaperOrder entry, BigDecimal price, Instant at) {
        UUID planId = entry.getPlanId();
        if (planId == null || entry.isOpen() || entry.getExecutedQuantity().signum() <= 0) {
            return;
        }
        PlanOrderTerms terms = plans.terms(planId).orElse(null);
        if (terms == null || terms.stopLoss() == null || terms.market() != entry.getMarketType()) {
            return;
        }
        OrderSide entrySide = terms.direction() == Direction.LONG ? OrderSide.BUY : OrderSide.SELL;
        if (entry.getSide() != entrySide || hasExit(planId, entrySide)) {
            return;
        }
        Runnable placement;
        try {
            placement = terms.market() == MarketType.SPOT
                    ? spotExits(account, entry, terms, price, at)
                    : futuresExits(account, entry, terms, price, at);
        } catch (RuntimeException refused) {
            boolean crossed = refused instanceof BusinessException business
                    && business.errorCode() == ErrorCode.PAPER_ORDER_WOULD_TRIGGER;
            log.warn(
                    "RF-33 plan {} entry {} filled without a stop loss: {}", planId, entry.getId(), refused.toString());
            events.publishEvent(new PlanEntryUnprotected(
                    planId,
                    account.userId(),
                    terms.market(),
                    terms.direction(),
                    market.tradablePair(entry.getPairId(), terms.market())
                            .map(TradablePair::symbol)
                            .orElse(null),
                    crossed,
                    at));
            return;
        }
        PlanOrderScope.within(planId, () -> {
            placement.run();
            return null;
        });
        log.info("RF-33 plan {} entry {} filled: its take profit and stop loss placed", planId, entry.getId());
    }

    /**
     * A plan's entry that filled in part and then was cancelled or expired: the coin bought or the position opened
     * gets its stop loss (and take profit) as a filled entry does, sized from what actually filled. Called by the
     * cancel and expiry paths once the order and its group ended; fail-soft as {@link #protectFilledEntry}, so the
     * cancel always commits. A plan ending its own orders is left to place what follows itself.
     *
     * <p>Rule: BR-35, BR-71; RF-33.
     * <p>Reference: Gray, J. & Reuter, A. (1993). Transaction Processing: Concepts and Techniques, §7.11.
     */
    void entryEnded(PaperAccount account, PaperOrder entry, Instant at) {
        if (Boolean.TRUE.equals(ENDING_OWN.get())
                || entry.getPlanId() == null
                || !ENDED.contains(entry.getOrderStatus())
                || entry.getExecutedQuantity().signum() <= 0) {
            return;
        }
        BigDecimal price = entry.getAvgPrice() == null ? entry.getLimitPrice() : entry.getAvgPrice();
        if (price == null) {
            return;
        }
        log.info(
                "RF-33 plan {} entry {} ended {} after {} filled: protecting what filled",
                entry.getPlanId(),
                entry.getId(),
                entry.getOrderStatus(),
                entry.getExecutedQuantity());
        protectFilledEntry(account, entry, price, at);
    }

    /** Whether the plan has an order on the closing side that works or waits. */
    private boolean hasExit(UUID planId, OrderSide entrySide) {
        return orders.findByPlanIdOrderByCreatedAtAsc(planId).stream()
                .anyMatch(order ->
                        PaperPlanServiceImpl.LIVE.contains(order.getOrderStatus()) && order.getSide() != entrySide);
    }

    /** The checked Spot exits of a filled buy, sized from the coin its fills left (TR-13), as a placement to run. */
    private Runnable spotExits(
            PaperAccount account, PaperOrder entry, PlanOrderTerms terms, BigDecimal price, Instant at) {
        TradablePair pair = market.tradablePair(entry.getPairId(), MarketType.SPOT)
                .orElseThrow(() -> new ResourceNotFoundException("CryptoPair", entry.getPairId()));
        PairCoins coins = market.pairCoins(pair.pairId())
                .orElseThrow(() -> new ResourceNotFoundException("CryptoPair", pair.pairId()));
        BigDecimal quantity = pair.filters().floorQuantity(fills.baseHeldBy(entry.getId()));
        BigDecimal free = balances.findByUserIdAndWalletTypeAndCoinId(
                        account.userId(), WalletType.SPOT, coins.base().coinId())
                .map(PaperBalance::getFreeAmount)
                .orElse(BigDecimal.ZERO);
        if (free.compareTo(quantity) < 0) {
            throw new BusinessException(
                    ErrorCode.PAPER_INSUFFICIENT_BALANCE,
                    "only " + free + " " + pair.symbol() + " free for exits of " + quantity,
                    pair.symbol());
        }
        BigDecimal reference =
                market.currentLastPrice(MarketType.SPOT, pair.symbol()).orElse(price);
        BigDecimal takeProfit = requireSpotExits(pair, terms, quantity, reference, true);
        return () -> spotLists.getObject().protect(account, pair, coins, quantity, takeProfit, terms.stopLoss(), at);
    }

    /**
     * Checks the Spot stop loss and take profit sale of {@code quantity} against the pair's filters and
     * {@code reference}: the stop below it, the take profit above it, both on the tick and worth the minimum notional,
     * the take profit within PERCENT_PRICE. A stop already reached is {@code PAPER_ORDER_WOULD_TRIGGER}.
     *
     * @param dropTakeProfit whether a take profit that fails is dropped rather than refused
     * @return the take profit to place, or {@code null}
     */
    static BigDecimal requireSpotExits(
            TradablePair pair,
            PlanOrderTerms terms,
            BigDecimal quantity,
            BigDecimal reference,
            boolean dropTakeProfit) {
        PairFilters filters = pair.filters();
        BigDecimal stopLoss = terms.stopLoss();
        if (stopLoss == null) {
            return null;
        }
        SpotFilters.requirePrice(filters, stopLoss, "stopLoss");
        if (stopLoss.compareTo(reference) >= 0) {
            throw new BusinessException(
                    ErrorCode.PAPER_ORDER_WOULD_TRIGGER,
                    "stop loss " + stopLoss + " of plan " + terms.planId() + " is reached at " + reference);
        }
        SpotFilters.requireQuantity(filters, quantity, "quantity");
        SpotFilters.requireNotional(filters, stopLoss.multiply(quantity), false, "quantity");
        BigDecimal takeProfit = terms.takeProfit();
        if (takeProfit == null) {
            return null;
        }
        try {
            SpotFilters.requirePrice(filters, takeProfit, "takeProfit");
            if (takeProfit.compareTo(reference) <= 0) {
                throw new FieldValidationException(
                        "take profit " + takeProfit + " is reached at " + reference, Map.of("takeProfit", "MSG15"));
            }
            SpotFilters.requirePercentPrice(filters, OrderSide.SELL, takeProfit, reference, "takeProfit");
            SpotFilters.requireNotional(filters, takeProfit.multiply(quantity), false, "quantity");
            return takeProfit;
        } catch (BusinessException refused) {
            if (!dropTakeProfit) {
                throw refused;
            }
            log.info("RF-33 plan {}: take profit dropped, {}", terms.planId(), refused.getMessage());
            return null;
        }
    }

    /**
     * The checked Futures exits of a filled opening order, as a placement to run: closing conditional orders on the
     * mark price, the stop loss on the losing side of the current mark (else the last price, else the fill).
     */
    private Runnable futuresExits(
            PaperAccount account, PaperOrder entry, PlanOrderTerms terms, BigDecimal price, Instant at) {
        TradablePair pair = market.tradablePair(entry.getPairId(), MarketType.FUTURES)
                .orElseThrow(() -> new ResourceNotFoundException("CryptoPair", entry.getPairId()));
        BigDecimal reference = margins.freshMark(pair.symbol())
                .or(() -> market.currentLastPrice(MarketType.FUTURES, pair.symbol()))
                .orElse(price);
        boolean longPosition = terms.direction() == Direction.LONG;
        BigDecimal stopLoss = terms.stopLoss();
        SpotFilters.requirePrice(pair.filters(), stopLoss, "stopLoss");
        int stopSide = stopLoss.compareTo(reference);
        if (longPosition ? stopSide >= 0 : stopSide <= 0) {
            throw new BusinessException(
                    ErrorCode.PAPER_ORDER_WOULD_TRIGGER,
                    "stop loss " + stopLoss + " of plan " + terms.planId() + " is reached at " + reference);
        }
        BigDecimal takeProfit = terms.takeProfit();
        if (takeProfit != null) {
            int profitSide = takeProfit.compareTo(reference);
            boolean fits = (longPosition ? profitSide > 0 : profitSide < 0)
                    && pair.filters().roundPrice(takeProfit).compareTo(takeProfit) == 0;
            if (!fits) {
                log.info("RF-33 plan {}: take profit {} dropped at {}", terms.planId(), takeProfit, reference);
                takeProfit = null;
            }
        }
        BigDecimal kept = takeProfit;
        return () -> futuresLists.protect(account, entry, kept, stopLoss, at);
    }
}

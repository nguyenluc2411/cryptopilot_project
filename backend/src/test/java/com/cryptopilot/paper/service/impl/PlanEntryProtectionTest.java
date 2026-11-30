package com.cryptopilot.paper.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.PairFilters;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.entity.PaperOrder;
import com.cryptopilot.paper.event.PlanEntryUnprotected;
import com.cryptopilot.paper.model.PaperAccount;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.repository.PaperBalanceRepository;
import com.cryptopilot.paper.repository.PaperFillRepository;
import com.cryptopilot.paper.repository.PaperOrderRepository;
import com.cryptopilot.trading.PlanOrderTerms;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.EntryType;
import com.cryptopilot.trading.model.enums.MarginMode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

/**
 * When a plan's filled entry gets its take profit and stop loss, and when it does not (RF-33, BR-71): the entries
 * left alone, a partly filled entry that ended, a plan ending its own orders, the Spot checks that drop or refuse a
 * take profit, and the Futures levels of a SHORT.
 *
 * <p>Rule: BR-35, BR-71; D-117; RF-33.
 */
class PlanEntryProtectionTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID PLAN = UUID.randomUUID();
    private static final UUID PAIR = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-11-29T10:00:00Z");
    private static final PaperAccount ACCOUNT = new PaperAccount(USER, AT);
    private static final PairFilters FILTERS =
            new PairFilters(new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("5"));

    private final TradingPlanApi plans = mock(TradingPlanApi.class);
    private final PaperOrderRepository orders = mock(PaperOrderRepository.class);
    private final MarketApi market = mock(MarketApi.class);
    private final FuturesOrderLists futuresLists = mock(FuturesOrderLists.class);
    private final FuturesMargins margins = mock(FuturesMargins.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<PaperOrderLists> spotLists = mock(ObjectProvider.class);

    private final PlanEntryProtection protection = new PlanEntryProtection(
            plans,
            orders,
            market,
            mock(PaperBalanceRepository.class),
            mock(PaperFillRepository.class),
            spotLists,
            futuresLists,
            margins,
            events);

    @BeforeEach
    void pair() {
        when(market.tradablePair(PAIR, MarketType.FUTURES))
                .thenReturn(Optional.of(new TradablePair(PAIR, "ETHUSDT", MarketType.FUTURES, FILTERS, true)));
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN)).thenReturn(List.of());
        when(margins.freshMark("ETHUSDT")).thenReturn(Optional.of(new BigDecimal("100")));
    }

    /** An entry that is not a plan's, still works, filled nothing, or whose plan has no stop loss is left alone. */
    @Test
    void RF33_entriesWithNothingToProtect_areLeftAlone() {
        PaperOrder noPlan = entry(MarketType.FUTURES, OrderSide.BUY);
        when(noPlan.getPlanId()).thenReturn(null);
        PaperOrder working = entry(MarketType.FUTURES, OrderSide.BUY);
        when(working.isOpen()).thenReturn(true);
        PaperOrder unfilled = entry(MarketType.FUTURES, OrderSide.BUY);
        when(unfilled.getExecutedQuantity()).thenReturn(BigDecimal.ZERO);
        for (PaperOrder entry : List.of(noPlan, working, unfilled)) {
            protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);
        }
        when(plans.terms(PLAN)).thenReturn(Optional.empty());
        protection.protectFilledEntry(ACCOUNT, entry(MarketType.FUTURES, OrderSide.BUY), new BigDecimal("100"), AT);
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.LONG, null, "110")));
        protection.protectFilledEntry(ACCOUNT, entry(MarketType.FUTURES, OrderSide.BUY), new BigDecimal("100"), AT);

        verify(futuresLists, never()).protect(any(), any(), any(), any(), any());
        verify(events, never()).publishEvent(any());
    }

    /** An entry of the other market or side, or a plan that already has an exit, places nothing more. */
    @Test
    void RF33_anEntryOfAnotherMarketOrSide_orAPlanWithAnExit_placesNothing() {
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.LONG, "95", "110")));
        protection.protectFilledEntry(ACCOUNT, entry(MarketType.SPOT, OrderSide.BUY), new BigDecimal("100"), AT);
        protection.protectFilledEntry(ACCOUNT, entry(MarketType.FUTURES, OrderSide.SELL), new BigDecimal("100"), AT);
        PaperOrder exit = mock(PaperOrder.class);
        when(exit.getOrderStatus()).thenReturn(OrderStatus.NEW);
        when(exit.getSide()).thenReturn(OrderSide.SELL);
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN)).thenReturn(List.of(exit));
        protection.protectFilledEntry(ACCOUNT, entry(MarketType.FUTURES, OrderSide.BUY), new BigDecimal("100"), AT);

        verify(futuresLists, never()).protect(any(), any(), any(), any(), any());
    }

    /** A SHORT gets its stop loss above the mark and a take profit below it on the tick. */
    @Test
    void RF33_aFilledShort_getsItsLevelsOnTheRightSides() {
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.SHORT, "105", "90")));
        PaperOrder entry = entry(MarketType.FUTURES, OrderSide.SELL);

        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);

        verify(futuresLists).protect(ACCOUNT, entry, new BigDecimal("90"), new BigDecimal("105"), AT);
    }

    /** A take profit on the wrong side of the mark or off the tick is dropped; the stop loss is placed alone. */
    @Test
    void RF33_aFuturesTakeProfitThatNoLongerFits_isDropped() {
        PaperOrder entry = entry(MarketType.FUTURES, OrderSide.SELL);
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.SHORT, "105", "101")));
        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.SHORT, "105", "90.005")));
        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);

        verify(futuresLists, org.mockito.Mockito.times(2))
                .protect(eq(ACCOUNT), eq(entry), isNull(), eq(new BigDecimal("105")), eq(AT));
    }

    /** A SHORT's stop loss already reached is told to the Trader as crossed (MSG59); nothing is placed. */
    @Test
    void BR71_aShortsStopAlreadyReached_isToldAsCrossed() {
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.SHORT, "99", "90")));

        protection.protectFilledEntry(ACCOUNT, entry(MarketType.FUTURES, OrderSide.SELL), new BigDecimal("100"), AT);

        assertThat(told().stopLossReached()).isTrue();
        verify(futuresLists, never()).protect(any(), any(), any(), any(), any());
    }

    /** A pair no longer enabled is told to the Trader, not crossed, and the fill goes on. */
    @Test
    void BR71_aPairNoLongerEnabled_isToldNotCrossed() {
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.SPOT, Direction.LONG, "95", "110")));
        when(market.tradablePair(PAIR, MarketType.SPOT)).thenReturn(Optional.empty());

        protection.protectFilledEntry(ACCOUNT, entry(MarketType.SPOT, OrderSide.BUY), new BigDecimal("100"), AT);

        assertThat(told().stopLossReached()).isFalse();
    }

    /**
     * F4: an entry that ended after filling in part is protected at its average price, else at its limit; one that
     * filled in full, filled nothing or has no price is left, and so is every order a plan ends itself.
     */
    @Test
    void F4_aPartlyFilledEntryThatEnded_isProtected_unlessThePlanEndsItsOwnOrders() {
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, Direction.LONG, "95", "110")));
        PaperOrder atLimit = ended(OrderStatus.CANCELED, null, "100");
        protection.entryEnded(ACCOUNT, atLimit, AT);
        verify(futuresLists).protect(ACCOUNT, atLimit, new BigDecimal("110"), new BigDecimal("95"), AT);

        PaperOrder filled = ended(OrderStatus.FILLED, "100", null);
        PaperOrder unpriced = ended(OrderStatus.EXPIRED, null, null);
        PaperOrder nothing = ended(OrderStatus.CANCELED, "100", null);
        when(nothing.getExecutedQuantity()).thenReturn(BigDecimal.ZERO);
        PaperOrder noPlan = ended(OrderStatus.CANCELED, "100", null);
        when(noPlan.getPlanId()).thenReturn(null);
        for (PaperOrder entry : List.of(filled, unpriced, nothing, noPlan)) {
            protection.entryEnded(ACCOUNT, entry, AT);
            verify(futuresLists, never()).protect(eq(ACCOUNT), eq(entry), any(), any(), any());
        }

        PaperOrder own = ended(OrderStatus.CANCELED, "100", null);
        PlanEntryProtection.endingOwn(() -> {
            // Nested: the inner call restores the outer flag, so the outer one still holds.
            PlanEntryProtection.endingOwn(() -> null);
            protection.entryEnded(ACCOUNT, own, AT);
            return null;
        });
        verify(futuresLists, never()).protect(eq(ACCOUNT), eq(own), any(), any(), any());
    }

    /** BR-71: the Spot checks: no stop loss or no take profit leaves nothing to check; a reached take profit fails. */
    @Test
    void BR71_theSpotChecks_dropOrRefuseATakeProfitAlreadyReached() {
        TradablePair pair = new TradablePair(PAIR, "ETHUSDT", MarketType.SPOT, FILTERS, true);
        BigDecimal reference = new BigDecimal("100");
        BigDecimal quantity = BigDecimal.ONE;

        assertThat(PlanEntryProtection.requireSpotExits(
                        pair, terms(MarketType.SPOT, Direction.LONG, null, "110"), quantity, reference, false))
                .isNull();
        assertThat(PlanEntryProtection.requireSpotExits(
                        pair, terms(MarketType.SPOT, Direction.LONG, "95", null), quantity, reference, false))
                .isNull();
        assertThat(PlanEntryProtection.requireSpotExits(
                        pair, terms(MarketType.SPOT, Direction.LONG, "95", "99"), quantity, reference, true))
                .isNull();
        assertThatThrownBy(() -> PlanEntryProtection.requireSpotExits(
                        pair, terms(MarketType.SPOT, Direction.LONG, "95", "99"), quantity, reference, false))
                .isInstanceOf(BusinessException.class);
    }

    private PlanEntryUnprotected told() {
        ArgumentCaptor<PlanEntryUnprotected> event = ArgumentCaptor.forClass(PlanEntryUnprotected.class);
        verify(events).publishEvent(event.capture());
        return event.getValue();
    }

    private static PaperOrder entry(MarketType marketType, OrderSide side) {
        PaperOrder order = mock(PaperOrder.class);
        when(order.getId()).thenReturn(UUID.randomUUID());
        when(order.getPlanId()).thenReturn(PLAN);
        when(order.getPairId()).thenReturn(PAIR);
        when(order.getMarketType()).thenReturn(marketType);
        when(order.getSide()).thenReturn(side);
        when(order.isOpen()).thenReturn(false);
        when(order.getExecutedQuantity()).thenReturn(new BigDecimal("2"));
        return order;
    }

    private static PaperOrder ended(OrderStatus status, String average, String limit) {
        PaperOrder order = entry(MarketType.FUTURES, OrderSide.BUY);
        when(order.getOrderStatus()).thenReturn(status);
        when(order.getAvgPrice()).thenReturn(average == null ? null : new BigDecimal(average));
        when(order.getLimitPrice()).thenReturn(limit == null ? null : new BigDecimal(limit));
        return order;
    }

    private static PlanOrderTerms terms(
            MarketType marketType, Direction direction, String stopLoss, String takeProfit) {
        return new PlanOrderTerms(
                PLAN,
                USER,
                PAIR,
                marketType,
                direction,
                EntryType.MARKET,
                new BigDecimal("100"),
                stopLoss == null ? null : new BigDecimal(stopLoss),
                takeProfit == null ? null : new BigDecimal(takeProfit),
                new BigDecimal("2"),
                marketType == MarketType.FUTURES ? 5 : null,
                marketType == MarketType.FUTURES ? MarginMode.ISOLATED : null);
    }
}

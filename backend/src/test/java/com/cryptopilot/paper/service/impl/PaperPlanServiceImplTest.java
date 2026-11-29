package com.cryptopilot.paper.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.cryptopilot.common.lock.UserLock;
import com.cryptopilot.market.CoinListing;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.PairCoins;
import com.cryptopilot.market.PairFilters;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.config.PaperOrderProperties;
import com.cryptopilot.paper.entity.PaperBalance;
import com.cryptopilot.paper.entity.PaperOrder;
import com.cryptopilot.paper.event.PlanEntryUnprotected;
import com.cryptopilot.paper.model.PaperAccount;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.model.enums.WalletType;
import com.cryptopilot.paper.repository.FuturesPositionRepository;
import com.cryptopilot.paper.repository.PaperBalanceRepository;
import com.cryptopilot.paper.repository.PaperFillRepository;
import com.cryptopilot.paper.repository.PaperOrderRepository;
import com.cryptopilot.paper.service.FuturesAccountService;
import com.cryptopilot.paper.service.FuturesAlgoService;
import com.cryptopilot.paper.service.FuturesConfigService;
import com.cryptopilot.paper.service.FuturesOrderService;
import com.cryptopilot.paper.service.PaperOrderService;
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
 * F4: a plan's entry that has just filled gets its take profit and stop loss once, from checks that throw nothing out
 * of the fill: a stop loss already reached or levels off the pair's filters skip the placement and tell the Trader
 * (MSG59); a take profit no longer valid is dropped and the stop loss placed alone.
 *
 * <p>Rule: BR-35, BR-71; D-117; RF-33.
 */
class PaperPlanServiceImplTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID PLAN = UUID.randomUUID();
    private static final UUID PAIR = UUID.randomUUID();
    private static final UUID BASE = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-11-28T10:00:00Z");
    private static final PaperAccount ACCOUNT = new PaperAccount(USER, AT);
    private static final PairFilters FILTERS =
            new PairFilters(new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("5"));

    private final PaperOrderRepository orders = mock(PaperOrderRepository.class);
    private final MarketApi market = mock(MarketApi.class);
    private final TradingPlanApi plans = mock(TradingPlanApi.class);
    private final PaperBalanceRepository balances = mock(PaperBalanceRepository.class);
    private final FuturesPositionRepository positions = mock(FuturesPositionRepository.class);
    private final PaperFillRepository fills = mock(PaperFillRepository.class);
    private final PaperOrderLists spotLists = mock(PaperOrderLists.class);
    private final FuturesOrderLists futuresLists = mock(FuturesOrderLists.class);
    private final FuturesMargins margins = mock(FuturesMargins.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final PaperOrderService spot = mock(PaperOrderService.class);
    private final FuturesOrderService futures = mock(FuturesOrderService.class);
    private final FuturesAlgoService algos = mock(FuturesAlgoService.class);

    private final PaperPlanServiceImpl service = new PaperPlanServiceImpl(
            spot,
            futures,
            algos,
            mock(FuturesConfigService.class),
            orders,
            mock(PaperOrderProperties.class),
            market,
            mock(QuoteUsdtRate.class),
            plans,
            mock(FuturesAccountService.class),
            balances,
            positions,
            mock(UserLock.class),
            mock(SpotOrderLimits.class));

    @SuppressWarnings("unchecked")
    private final ObjectProvider<PaperOrderLists> spotListsProvider = mock(ObjectProvider.class);

    private final PlanEntryProtection protection = new PlanEntryProtection(
            plans, orders, market, balances, fills, spotListsProvider, futuresLists, margins, events);

    @BeforeEach
    void pairs() {
        when(spotListsProvider.getObject()).thenReturn(spotLists);
        when(market.tradablePair(PAIR, MarketType.SPOT))
                .thenReturn(Optional.of(new TradablePair(PAIR, "ETHUSDT", MarketType.SPOT, FILTERS, true)));
        when(market.tradablePair(PAIR, MarketType.FUTURES))
                .thenReturn(Optional.of(new TradablePair(PAIR, "ETHUSDT", MarketType.FUTURES, FILTERS, true)));
        when(market.pairCoins(PAIR))
                .thenReturn(Optional.of(new PairCoins(
                        PAIR,
                        new CoinListing(BASE, "ETH", "Ethereum"),
                        new CoinListing(UUID.randomUUID(), "USDT", "Tether"))));
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN)).thenReturn(List.of());
    }

    @Test
    void F4_aSpotEntry_getsAnOcoOfWhatItsFillsLeft_floorredToTheStep() {
        PaperOrder entry = filled(MarketType.SPOT, OrderSide.BUY);
        spotTerms(Direction.LONG, "95", "110");
        held("1.9985", "1.9985");
        when(market.currentLastPrice(MarketType.SPOT, "ETHUSDT")).thenReturn(Optional.of(new BigDecimal("100")));

        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);

        verify(spotLists)
                .protect(
                        eq(ACCOUNT),
                        any(),
                        any(),
                        eq(new BigDecimal("1.998")),
                        eq(new BigDecimal("110")),
                        eq(new BigDecimal("95")),
                        eq(AT));
        verifyNoInteractions(events);
    }

    @Test
    void F4_aTakeProfitAlreadyReached_isDropped_andTheStopLossPlacedAlone() {
        PaperOrder entry = filled(MarketType.SPOT, OrderSide.BUY);
        spotTerms(Direction.LONG, "95", "110");
        held("2", "2");
        when(market.currentLastPrice(MarketType.SPOT, "ETHUSDT")).thenReturn(Optional.of(new BigDecimal("111")));

        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);

        verify(spotLists)
                .protect(
                        eq(ACCOUNT),
                        any(),
                        any(),
                        eq(new BigDecimal("2.000")),
                        isNull(),
                        eq(new BigDecimal("95")),
                        eq(AT));
    }

    @Test
    void F4_aSpotStopLossAlreadyReached_placesNothing_andTellsTheTrader() {
        PaperOrder entry = filled(MarketType.SPOT, OrderSide.BUY);
        spotTerms(Direction.LONG, "95", "110");
        held("2", "2");
        when(market.currentLastPrice(MarketType.SPOT, "ETHUSDT")).thenReturn(Optional.empty());

        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("94"), AT);

        verify(spotLists, never()).protect(any(), any(), any(), any(), any(), any(), any());
        assertThat(told().stopLossReached()).isTrue();
    }

    @Test
    void F4_aStopLossOffTheTick_orTooLittleCoin_placesNothing_andTellsTheTrader() {
        PaperOrder entry = filled(MarketType.SPOT, OrderSide.BUY);
        spotTerms(Direction.LONG, "95.005", "110");
        held("2", "2");
        when(market.currentLastPrice(MarketType.SPOT, "ETHUSDT")).thenReturn(Optional.of(new BigDecimal("100")));
        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);
        assertThat(told().stopLossReached()).isFalse();

        spotTerms(Direction.LONG, "95", "110");
        held("2", "1");
        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);

        verify(spotLists, never()).protect(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void F4_aFuturesShortEntry_getsItsClosingOrders_onTheLosingSideOfTheMark() {
        PaperOrder entry = filled(MarketType.FUTURES, OrderSide.SELL);
        terms(MarketType.FUTURES, Direction.SHORT, "105", "90");
        when(margins.freshMark("ETHUSDT")).thenReturn(Optional.of(new BigDecimal("100")));

        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);

        verify(futuresLists).protect(ACCOUNT, entry, new BigDecimal("90"), new BigDecimal("105"), AT);
    }

    @Test
    void F4_aFuturesTakeProfitPassed_isDropped_andAStopLossPassed_tellsTheTrader() {
        PaperOrder entry = filled(MarketType.FUTURES, OrderSide.BUY);
        terms(MarketType.FUTURES, Direction.LONG, "95", "110");
        when(margins.freshMark("ETHUSDT")).thenReturn(Optional.empty());
        when(market.currentLastPrice(MarketType.FUTURES, "ETHUSDT")).thenReturn(Optional.of(new BigDecimal("111")));
        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("100"), AT);
        verify(futuresLists).protect(ACCOUNT, entry, null, new BigDecimal("95"), AT);

        when(market.currentLastPrice(MarketType.FUTURES, "ETHUSDT")).thenReturn(Optional.empty());
        protection.protectFilledEntry(ACCOUNT, entry, new BigDecimal("94"), AT);
        assertThat(told().stopLossReached()).isTrue();
    }

    @Test
    void F4_nothingIsPlaced_forAnOrderThatIsNotAFilledEntryWithoutExits() {
        PaperOrder working = filled(MarketType.SPOT, OrderSide.BUY);
        when(working.isOpen()).thenReturn(true);
        protection.protectFilledEntry(ACCOUNT, working, BigDecimal.ONE, AT);

        PaperOrder noPlan = filled(MarketType.SPOT, OrderSide.BUY);
        when(noPlan.getPlanId()).thenReturn(null);
        protection.protectFilledEntry(ACCOUNT, noPlan, BigDecimal.ONE, AT);

        PaperOrder sale = filled(MarketType.SPOT, OrderSide.SELL);
        spotTerms(Direction.LONG, "95", "110");
        protection.protectFilledEntry(ACCOUNT, sale, BigDecimal.ONE, AT);

        PaperOrder entry = filled(MarketType.SPOT, OrderSide.BUY);
        PaperOrder exit = mock(PaperOrder.class);
        when(exit.getOrderStatus()).thenReturn(OrderStatus.PENDING_NEW);
        when(exit.getSide()).thenReturn(OrderSide.SELL);
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN)).thenReturn(List.of(exit));
        protection.protectFilledEntry(ACCOUNT, entry, BigDecimal.ONE, AT);

        when(plans.terms(PLAN)).thenReturn(Optional.empty());
        protection.protectFilledEntry(ACCOUNT, entry, BigDecimal.ONE, AT);

        verifyNoInteractions(spotLists, futuresLists, events);
    }

    @Test
    void F3_theFuturesPair_isHeld_byAnOpenPositionOrALiveOrder() {
        when(positions.findByUserIdAndPairIdAndPositionStatus(eq(USER), eq(PAIR), any()))
                .thenReturn(List.of());
        when(orders.countByUserIdAndPairIdAndMarketTypeAndOrderStatusIn(
                        eq(USER), eq(PAIR), eq(MarketType.FUTURES), any()))
                .thenReturn(0L, 1L);

        assertThat(service.holdsFuturesPair(USER, PAIR)).isFalse();
        assertThat(service.holdsFuturesPair(USER, PAIR)).isTrue();
    }

    /**
     * F6: a cancel reads each order again under the lock and skips one that ended meanwhile, so no cancel service
     * refuses it and the caller's transaction stays usable; a Spot group goes as one, a Futures order by its kind.
     */
    @Test
    void F6_aCancel_skipsOrdersThatEnded_andCancelsEachKindByItsService() {
        UUID list = UUID.randomUUID();
        PaperOrder single = live(MarketType.SPOT, null, true, false);
        PaperOrder leg = live(MarketType.SPOT, list, false, true);
        PaperOrder ended = live(MarketType.FUTURES, null, true, false);
        PaperOrder conditional = live(MarketType.FUTURES, null, true, false);
        when(conditional.isConditional()).thenReturn(true);
        PaperOrder regular = live(MarketType.FUTURES, null, true, false);
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN))
                .thenReturn(List.of(single, leg, ended, conditional, regular));
        when(orders.findById(ended.getId())).thenReturn(Optional.empty());

        service.cancel(USER, PLAN);

        verify(spot).cancel(USER, single.getId());
        verify(spot).cancelList(USER, list);
        verify(algos).cancel(USER, "ETHUSDT", conditional.getId(), null);
        verify(futures).cancel(USER, "ETHUSDT", regular.getId(), null);
        verify(futures, never()).cancel(USER, "ETHUSDT", ended.getId(), null);
    }

    @Test
    void F6_aGroupWhoseLegsAllEnded_isNotCancelledAgain() {
        UUID list = UUID.randomUUID();
        PaperOrder leg = live(MarketType.SPOT, list, true, false);
        PaperOrder done = live(MarketType.SPOT, list, false, false);
        when(done.getOrderStatus()).thenReturn(OrderStatus.FILLED);
        List<PaperOrder> before = List.of(leg);
        List<PaperOrder> after = List.of(done);
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN)).thenReturn(before).thenReturn(after);
        when(orders.findById(leg.getId())).thenReturn(Optional.of(done));

        service.cancel(USER, PLAN);

        verify(spot, never()).cancelList(any(), any());
    }

    private PaperOrder live(MarketType marketType, UUID listId, boolean open, boolean pending) {
        PaperOrder order = mock(PaperOrder.class);
        UUID id = UUID.randomUUID();
        when(order.getId()).thenReturn(id);
        when(order.getPlanId()).thenReturn(PLAN);
        when(order.getPairId()).thenReturn(PAIR);
        when(order.getMarketType()).thenReturn(marketType);
        when(order.getListId()).thenReturn(listId);
        when(order.getOrderStatus()).thenReturn(pending ? OrderStatus.PENDING_NEW : OrderStatus.NEW);
        when(order.isOpen()).thenReturn(open);
        when(order.isPending()).thenReturn(pending);
        when(orders.findById(id)).thenReturn(Optional.of(order));
        return order;
    }

    private PlanEntryUnprotected told() {
        ArgumentCaptor<PlanEntryUnprotected> event = ArgumentCaptor.forClass(PlanEntryUnprotected.class);
        verify(events, org.mockito.Mockito.atLeastOnce()).publishEvent(event.capture());
        return event.getValue();
    }

    private void held(String baseHeld, String free) {
        when(fills.baseHeldBy(any())).thenReturn(new BigDecimal(baseHeld));
        PaperBalance balance = mock(PaperBalance.class);
        when(balance.getFreeAmount()).thenReturn(new BigDecimal(free));
        when(balances.findByUserIdAndWalletTypeAndCoinId(USER, WalletType.SPOT, BASE))
                .thenReturn(Optional.of(balance));
    }

    private void spotTerms(Direction direction, String stopLoss, String takeProfit) {
        terms(MarketType.SPOT, direction, stopLoss, takeProfit);
    }

    private void terms(MarketType marketType, Direction direction, String stopLoss, String takeProfit) {
        when(plans.terms(PLAN))
                .thenReturn(Optional.of(new PlanOrderTerms(
                        PLAN,
                        USER,
                        PAIR,
                        marketType,
                        direction,
                        EntryType.STOP,
                        new BigDecimal("100"),
                        new BigDecimal(stopLoss),
                        new BigDecimal(takeProfit),
                        new BigDecimal("2"),
                        marketType == MarketType.FUTURES ? 5 : null,
                        marketType == MarketType.FUTURES ? MarginMode.ISOLATED : null)));
    }

    private static PaperOrder filled(MarketType marketType, OrderSide side) {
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
}

package com.cryptopilot.paper.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.exception.ResourceNotFoundException;
import com.cryptopilot.common.lock.UserLock;
import com.cryptopilot.market.CoinListing;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.PairCoins;
import com.cryptopilot.market.PairFilters;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.config.PaperOrderProperties;
import com.cryptopilot.paper.dto.response.FuturesCommissionRateResponse;
import com.cryptopilot.paper.dto.response.FuturesPositionRiskResponse;
import com.cryptopilot.paper.dto.response.FuturesSymbolConfigResponse;
import com.cryptopilot.paper.dto.response.OrderResponse;
import com.cryptopilot.paper.entity.FuturesPosition;
import com.cryptopilot.paper.entity.PaperBalance;
import com.cryptopilot.paper.model.UsdtRate;
import com.cryptopilot.paper.model.enums.MarginType;
import com.cryptopilot.paper.model.enums.OrderListType;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.model.enums.OrderType;
import com.cryptopilot.paper.model.enums.WalletType;
import com.cryptopilot.paper.repository.FuturesPositionRepository;
import com.cryptopilot.paper.repository.PaperBalanceRepository;
import com.cryptopilot.paper.repository.PaperOrderRepository;
import com.cryptopilot.paper.service.FuturesAccountService;
import com.cryptopilot.paper.service.FuturesAlgoService;
import com.cryptopilot.paper.service.FuturesConfigService;
import com.cryptopilot.paper.service.FuturesOrderService;
import com.cryptopilot.paper.service.PaperOrderService;
import com.cryptopilot.trading.OpenTrade;
import com.cryptopilot.trading.PlanOrderPlacer.PlanExitQuote;
import com.cryptopilot.trading.PlanOrderTerms;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.EntryType;
import com.cryptopilot.trading.model.enums.MarginMode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * How a plan is carried out with paper orders (RF-33, D-117): the orders each entry type places on Spot and Futures,
 * the margin and leverage set first, the new levels of an open position (D-124), the close and its quote (UC-21) and
 * the liquidation price shown on the plan.
 *
 * <p>Rule: BR-33, BR-68, BR-71; D-117, D-124; RF-33; UC-21.
 */
class PaperPlanOrdersTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID PLAN = UUID.randomUUID();
    private static final UUID PAIR = UUID.randomUUID();
    private static final UUID BASE = UUID.randomUUID();
    private static final PairFilters FILTERS =
            new PairFilters(new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("5"));

    private final PaperOrderService spot = mock(PaperOrderService.class, RETURNS_DEEP_STUBS);
    private final FuturesOrderService futures = mock(FuturesOrderService.class, RETURNS_DEEP_STUBS);
    private final FuturesAlgoService algos = mock(FuturesAlgoService.class, RETURNS_DEEP_STUBS);
    private final FuturesConfigService configs = mock(FuturesConfigService.class);
    private final PaperOrderRepository orders = mock(PaperOrderRepository.class);
    private final PaperOrderProperties fees = mock(PaperOrderProperties.class);
    private final MarketApi market = mock(MarketApi.class);
    private final QuoteUsdtRate usdtRates = mock(QuoteUsdtRate.class);
    private final TradingPlanApi plans = mock(TradingPlanApi.class);
    private final FuturesAccountService accounts = mock(FuturesAccountService.class);
    private final PaperBalanceRepository balances = mock(PaperBalanceRepository.class);
    private final FuturesPositionRepository positions = mock(FuturesPositionRepository.class);
    private final SpotOrderLimits limits = mock(SpotOrderLimits.class);

    private final PaperPlanServiceImpl service = new PaperPlanServiceImpl(
            spot,
            futures,
            algos,
            configs,
            orders,
            fees,
            market,
            usdtRates,
            plans,
            accounts,
            balances,
            positions,
            mock(UserLock.class),
            limits);

    @BeforeEach
    void pair() {
        for (MarketType marketType : MarketType.values()) {
            when(market.tradablePair(PAIR, marketType))
                    .thenReturn(Optional.of(new TradablePair(PAIR, "ETHUSDT", marketType, FILTERS, true)));
        }
        when(market.pairCoins(PAIR))
                .thenReturn(Optional.of(new PairCoins(
                        PAIR,
                        new CoinListing(BASE, "ETH", "Ethereum"),
                        new CoinListing(UUID.randomUUID(), "USDT", "Tether"))));
        when(market.currentLastPrice(any(), eq("ETHUSDT"))).thenReturn(Optional.of(new BigDecimal("100")));
        when(orders.findByPlanIdOrderByCreatedAtAsc(PLAN)).thenReturn(List.of());
        when(fees.spotMakerFeeRate()).thenReturn(new BigDecimal("0.001"));
        when(fees.spotTakerFeeRate()).thenReturn(new BigDecimal("0.001"));
        when(spot.place(any(), any()).order().status()).thenReturn(OrderStatus.NEW);
        when(futures.place(any(), any()).status()).thenReturn(OrderStatus.NEW);
        OrderResponse listed = mock(OrderResponse.class);
        when(listed.orderId()).thenReturn(UUID.randomUUID());
        when(listed.status()).thenReturn(OrderStatus.NEW);
        when(spot.placeList(any(), any()).list().orders()).thenReturn(List.of(listed));
    }

    /** BR-68: a plan with an order still working is not placed twice. */
    @Test
    void BR68_aPlanWithAWorkingOrder_isNotPlacedAgain() {
        when(orders.existsByPlanIdAndOrderStatusIn(eq(PLAN), any())).thenReturn(true);

        assertThatThrownBy(() -> service.place(terms(MarketType.SPOT, EntryType.MARKET, "95", "110")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.PLAN_ALREADY_APPLIED);
    }

    /** A plan of a pair that is no longer enabled is not placed. */
    @Test
    void RF33_aPlanOfAPairNoLongerEnabled_isNotFound() {
        when(market.tradablePair(PAIR, MarketType.SPOT)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.place(terms(MarketType.SPOT, EntryType.MARKET, "95", "110")))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    /** A Spot LIMIT entry with a take profit is an OTOCO; without one an OTO with the stop loss alone. */
    @Test
    void RF33_aSpotLimitEntry_isAnOtocoWithATakeProfit_andAnOtoWithout() {
        service.place(terms(MarketType.SPOT, EntryType.LIMIT, "95", "110"));
        service.place(terms(MarketType.SPOT, EntryType.LIMIT, "95", null));

        verify(spot).placeList(eq(USER), argThat(list -> list != null && list.type() == OrderListType.OTOCO));
        verify(spot).placeList(eq(USER), argThat(list -> list != null && list.type() == OrderListType.OTO));
    }

    /** F4: a Spot STOP entry asks room for itself and the exits its fill places, then a STOP_LOSS buy. */
    @Test
    void F4_aSpotStopEntry_asksRoomForItsExits_andPlacesAStopBuy() {
        service.place(terms(MarketType.SPOT, EntryType.STOP, "95", "110"));
        service.place(terms(MarketType.SPOT, EntryType.STOP, "95", null));

        verify(limits).requireRoom(USER, PAIR, FILTERS, 3, 2);
        verify(limits).requireRoom(USER, PAIR, FILTERS, 2, 2);
        verify(spot, times(2)).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.STOP_LOSS));
    }

    /** BR-71: a Spot MARKET entry checks its exits first, then buys at the market. */
    @Test
    void BR71_aSpotMarketEntry_isAMarketBuy() {
        service.place(terms(MarketType.SPOT, EntryType.MARKET, "95", "110"));

        verify(spot).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.MARKET));
    }

    /**
     * D-117: a Futures entry sets isolated margin and the plan's leverage first, only where they differ; a STOP entry
     * is a STOP_MARKET conditional order.
     */
    @Test
    void D117_aFuturesStopEntry_setsMarginAndLeverage_thenAConditionalOrder() {
        when(configs.symbolConfigs(USER, "ETHUSDT")).thenReturn(List.of());

        service.place(terms(MarketType.FUTURES, EntryType.STOP, "95", "110"));

        verify(configs).changeMarginType(eq(USER), any());
        verify(configs).changeLeverage(eq(USER), any());
        verify(algos).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.STOP_MARKET));
    }

    /** D-117: margin and leverage already as the plan wants are left; a LIMIT entry carries its levels. */
    @Test
    void D117_aFuturesLimitEntry_leavesSettingsThatAlreadyMatch() {
        FuturesSymbolConfigResponse config = mock(FuturesSymbolConfigResponse.class);
        when(config.marginType()).thenReturn(MarginType.ISOLATED);
        when(config.leverage()).thenReturn(5);
        when(configs.symbolConfigs(USER, "ETHUSDT")).thenReturn(List.of(config));

        service.place(terms(MarketType.FUTURES, EntryType.LIMIT, "95", "110"));
        service.place(terms(MarketType.FUTURES, EntryType.MARKET, "95", "110"));

        verify(configs, never()).changeMarginType(any(), any());
        verify(configs, never()).changeLeverage(any(), any());
        verify(futures).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.LIMIT));
        verify(futures).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.MARKET));
    }

    /** D-124: new Spot levels are an OCO with both, a stop loss alone, a take profit alone, or nothing. */
    @Test
    void D124_newSpotLevels_areTheOrdersOfTheLevelsGiven() {
        held("2");
        OpenTrade trade = trade(MarketType.SPOT, Direction.LONG);

        service.replaceLevels(USER, trade, new BigDecimal("95"), new BigDecimal("110"));
        service.replaceLevels(USER, trade, new BigDecimal("95"), null);
        service.replaceLevels(USER, trade, null, new BigDecimal("110"));
        service.replaceLevels(USER, trade, null, null);

        verify(spot).placeList(eq(USER), argThat(list -> list != null && list.type() == OrderListType.OCO));
        verify(spot).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.STOP_LOSS));
        verify(spot).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.LIMIT_MAKER));
    }

    /** D-124: with nothing left to sell no Spot level is placed. */
    @Test
    void D124_newSpotLevelsOfNothingHeld_placeNothing() {
        held("0");

        service.replaceLevels(USER, trade(MarketType.SPOT, Direction.LONG), new BigDecimal("95"), null);

        verify(spot, never()).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.STOP_LOSS));
    }

    /** D-124: new Futures levels are closing conditional orders on the closing side, one per level given. */
    @Test
    void D124_newFuturesLevels_closeOnTheClosingSide() {
        service.replaceLevels(USER, trade(MarketType.FUTURES, Direction.SHORT), new BigDecimal("105"), null);
        service.replaceLevels(USER, trade(MarketType.FUTURES, Direction.LONG), null, new BigDecimal("110"));

        verify(algos)
                .place(
                        eq(USER),
                        argThat(order -> order != null
                                && order.type() == OrderType.STOP_MARKET
                                && order.side() == OrderSide.BUY));
        verify(algos)
                .place(
                        eq(USER),
                        argThat(order -> order != null
                                && order.type() == OrderType.TAKE_PROFIT_MARKET
                                && order.side() == OrderSide.SELL));
    }

    /** The liquidation price of the plan's open Futures position; none for Spot or a price of 0. */
    @Test
    void D124_theLiquidationPrice_isThatOfTheOpenFuturesPosition() {
        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.FUTURES, EntryType.MARKET, "95", "110")));
        FuturesPositionRiskResponse flat = risk("0", "0");
        FuturesPositionRiskResponse open = risk("2", "80");
        FuturesPositionRiskResponse unpriced = risk("2", "0");
        when(accounts.positionRisk(USER, "ETHUSDT"))
                .thenReturn(List.of(flat, open))
                .thenReturn(List.of(unpriced));

        assertThat(service.liquidationPrice(USER, PLAN)).contains(new BigDecimal("80"));
        assertThat(service.liquidationPrice(USER, PLAN)).isEmpty();

        when(plans.terms(PLAN)).thenReturn(Optional.of(terms(MarketType.SPOT, EntryType.MARKET, "95", "110")));
        assertThat(service.liquidationPrice(USER, PLAN)).isEmpty();
    }

    /** UC-21: a Futures close is quoted on the open position, with its commission and the funding so far. */
    @Test
    void UC21_aFuturesClose_isQuotedOnTheOpenPosition() {
        FuturesPositionRiskResponse shortPosition = risk("-2", "120");
        when(accounts.positionRisk(USER, "ETHUSDT")).thenReturn(List.of(shortPosition));
        FuturesCommissionRateResponse rate = mock(FuturesCommissionRateResponse.class);
        when(rate.takerCommissionRate()).thenReturn(new BigDecimal("0.0005"));
        when(configs.commissionRate(USER, "ETHUSDT")).thenReturn(rate);
        FuturesPosition position = mock(FuturesPosition.class);
        when(position.getFundingAmount()).thenReturn(new BigDecimal("-0.3"));
        when(positions.findByUserIdAndPairIdAndPositionStatus(eq(USER), eq(PAIR), any()))
                .thenReturn(List.of(position));

        PlanExitQuote quote = service.quoteClose(USER, trade(MarketType.FUTURES, Direction.SHORT));

        assertThat(quote.quantity()).isEqualByComparingTo("2");
        assertThat(quote.exitFee()).isEqualByComparingTo("0.1");
        assertThat(quote.fundingSoFar()).isEqualByComparingTo("-0.3");
        assertThat(quote.quoteUsdtRate()).isEqualByComparingTo("1");
    }

    /** UC-21: a Spot close is quoted with the quote's USDT rate; without a price it is refused. */
    @Test
    void UC21_aSpotClose_isQuotedWithTheQuoteRate_andNeedsAPrice() {
        held("2");
        when(usdtRates.current(any())).thenReturn(UsdtRate.ONE);

        PlanExitQuote quote = service.quoteClose(USER, trade(MarketType.SPOT, Direction.LONG));

        assertThat(quote.exitFee()).isEqualByComparingTo("0.2");
        assertThat(quote.quoteUsdtRate()).isEqualByComparingTo("1");

        when(market.currentLastPrice(MarketType.SPOT, "ETHUSDT")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.quoteClose(USER, trade(MarketType.SPOT, Direction.LONG)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.MARKET_PRICE_UNAVAILABLE);
    }

    /** UC-21: a Futures close without an open position is refused; with one it reduces at the market. */
    @Test
    void UC21_aFuturesClose_reducesTheOpenPosition_orIsRefusedWithoutOne() {
        FuturesPositionRiskResponse open = risk("2", "80");
        FuturesPositionRiskResponse flat = risk("0", "0");
        when(accounts.positionRisk(USER, "ETHUSDT")).thenReturn(List.of(open)).thenReturn(List.of(flat));

        assertThat(service.close(USER, trade(MarketType.FUTURES, Direction.LONG)))
                .isTrue();
        verify(futures)
                .place(
                        eq(USER),
                        argThat(order ->
                                order != null && order.type() == OrderType.MARKET && order.side() == OrderSide.SELL));

        assertThatThrownBy(() -> service.close(USER, trade(MarketType.FUTURES, Direction.LONG)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.TRADING_PLAN_STATUS_TRANSITION_INVALID);
    }

    /** F1: a Spot close of less than one step places no order; a pair no longer enabled is not found. */
    @Test
    void F1_aSpotCloseBelowTheStep_placesNoOrder() {
        held("0.0004");

        assertThat(service.close(USER, trade(MarketType.SPOT, Direction.LONG))).isFalse();
        verify(spot, never()).place(eq(USER), argThat(order -> order != null && order.type() == OrderType.MARKET));

        when(market.tradablePair(PAIR, MarketType.SPOT)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.close(USER, trade(MarketType.SPOT, Direction.LONG)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    private void held(String free) {
        PaperBalance balance = mock(PaperBalance.class);
        when(balance.getFreeAmount()).thenReturn(new BigDecimal(free));
        when(balance.getLockedAmount()).thenReturn(BigDecimal.ZERO);
        when(balances.findByUserIdAndWalletTypeAndCoinId(USER, WalletType.SPOT, BASE))
                .thenReturn(Optional.of(balance));
    }

    private static FuturesPositionRiskResponse risk(String amount, String liquidation) {
        FuturesPositionRiskResponse risk = mock(FuturesPositionRiskResponse.class);
        when(risk.positionAmt()).thenReturn(new BigDecimal(amount));
        when(risk.liquidationPrice()).thenReturn(new BigDecimal(liquidation));
        return risk;
    }

    private static OpenTrade trade(MarketType marketType, Direction direction) {
        OpenTrade trade = mock(OpenTrade.class);
        when(trade.planId()).thenReturn(PLAN);
        when(trade.pairId()).thenReturn(PAIR);
        when(trade.market()).thenReturn(marketType);
        when(trade.direction()).thenReturn(direction);
        when(trade.quantity()).thenReturn(new BigDecimal("2"));
        return trade;
    }

    private static PlanOrderTerms terms(
            MarketType marketType, EntryType entryType, String stopLoss, String takeProfit) {
        return new PlanOrderTerms(
                PLAN,
                USER,
                PAIR,
                marketType,
                Direction.LONG,
                entryType,
                new BigDecimal("100"),
                stopLoss == null ? null : new BigDecimal(stopLoss),
                takeProfit == null ? null : new BigDecimal(takeProfit),
                new BigDecimal("2"),
                marketType == MarketType.FUTURES ? 5 : null,
                marketType == MarketType.FUTURES ? MarginMode.ISOLATED : null);
    }
}

package com.cryptopilot.journal.service.impl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.journal.entity.TradingJournal;
import com.cryptopilot.journal.repository.TradingJournalRepository;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.event.PaperFuturesPositionFilled;
import com.cryptopilot.paper.event.PaperSpotFilled;
import com.cryptopilot.trading.SpotExitPrice;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.event.PositionClosed;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.LiquidityRole;
import com.cryptopilot.trading.model.enums.PositionStatus;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The journal's figures of paper fills: a non-USDT quote is written in USDT (F7), every opening fill of a Futures
 * position adds its commission to the record's entry fee (F8), and the system's closes (a reset, a rest below the
 * step, a Futures close) announce only what a plan's record closed.
 *
 * <p>Rule: RF-35; BR-37.
 */
class PaperFillJournalTest {

    private static final Instant AT = Instant.parse("2026-11-29T08:00:00Z");

    private final TradingJournalRepository records = mock(TradingJournalRepository.class);
    private final MarketApi market = mock(MarketApi.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final TradingPlanApi plans = mock(TradingPlanApi.class);
    private final UUID user = UUID.randomUUID();
    private final UUID pair = UUID.randomUUID();
    private PaperFillJournal journal;

    @BeforeEach
    void journal() {
        journal = new PaperFillJournal(records, plans, market, events, entities, Clock.fixed(AT, ZoneOffset.UTC));
        when(market.tradablePair(any(), any())).thenReturn(Optional.empty());
    }

    /** F7: an ETHBTC sale's result and fee are written in USDT at the fill's BTC rate. */
    @Test
    void F7_aSaleOnABtcQuotedPair_writesItsResultAndFeeInUsdt() {
        TradingJournal bought = spotRecord("0.05", "1");
        when(records.findOpenPaperSpot(user, pair, null)).thenReturn(List.of(bought));
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(bought);

        journal.on(spotSale("0.06", "1", "0.00006", "60000"));

        // (0.06 - 0.05) x 1 BTC = 0.01 BTC = 600 USDT; fee 0.00006 BTC = 3.6 USDT.
        verify(records)
                .addExit(
                        any(),
                        argThat(quantity -> quantity.compareTo(BigDecimal.ONE) == 0),
                        argThat(notional -> notional.compareTo(new BigDecimal("0.06")) == 0),
                        argThat(realized -> realized.compareTo(new BigDecimal("600")) == 0),
                        argThat(fee -> fee.compareTo(new BigDecimal("3.6")) == 0),
                        eq(AT));
    }

    /**
     * F7: a fill has already happened on the wallet, so a missing rate never stops it; the USDT columns get 0, never
     * an amount in BTC.
     */
    @Test
    void F7_aFillWithoutARate_writesZeroUsdt_notTheQuoteAmount() {
        TradingJournal bought = spotRecord("0.05", "1");
        when(records.findOpenPaperSpot(user, pair, null)).thenReturn(List.of(bought));
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(bought);

        journal.on(spotSale("0.06", "1", "0.00006", null));

        verify(records)
                .addExit(
                        any(),
                        any(),
                        any(),
                        argThat(realized -> realized.signum() == 0),
                        argThat(fee -> fee.signum() == 0),
                        eq(AT));
    }

    /**
     * F7, one ETHBTC record through its life, BTC at 60,000 USDT: a buy of 1 ETH at 0.05 with a fee of 0.00005 BTC
     * opens it with an entry fee of 3 USDT; a sale of 0.4 at 0.06 (fee 0.000024 BTC) writes 0.004 BTC = 240 USDT and
     * 1.44 USDT; the rest of 0.6 closed below the step at 0.055 writes 0.003 BTC = 180 USDT.
     */
    @Test
    void F7_anEthBtcRecord_isWrittenInUsdt_fromItsBuyToItsRemainder() {
        when(records.findByPaperOrderId(any())).thenReturn(Optional.empty());
        when(records.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        journal.on(spotBuy("0.05", "1", "0.00005", "60000"));

        verify(records).saveAndFlush(argThat(saved -> saved.getEntryFee().compareTo(new BigDecimal("3")) == 0));

        TradingJournal record = spotRecord("0.05", "1");
        when(records.findOpenPaperSpot(user, pair, null)).thenReturn(List.of(record));
        when(entities.find(TradingJournal.class, record.getId())).thenReturn(record);

        journal.on(spotSale("0.06", "0.4", "0.000024", "60000"));

        verify(records)
                .addExit(
                        eq(record.getId()),
                        argThat(quantity -> quantity.compareTo(new BigDecimal("0.4")) == 0),
                        any(),
                        argThat(realized -> realized.compareTo(new BigDecimal("240")) == 0),
                        argThat(fee -> fee.compareTo(new BigDecimal("1.44")) == 0),
                        eq(AT));

        ReflectionTestUtils.setField(record, "exitQuantity", new BigDecimal("0.4"));
        journal.closeRemainder(record.getId(), new SpotExitPrice(new BigDecimal("0.055"), new BigDecimal("60000")), AT);

        verify(records)
                .addExit(
                        eq(record.getId()),
                        argThat(quantity -> quantity.compareTo(new BigDecimal("0.6")) == 0),
                        any(),
                        argThat(realized -> realized.compareTo(new BigDecimal("180")) == 0),
                        argThat(fee -> fee.signum() == 0),
                        eq(AT));
    }

    /** F7: a reset closes an ETHBTC record in USDT: (0.055 − 0.05) × 1 BTC at 60,000 = 300 USDT. */
    @Test
    void F7_aResetClosesAnEthBtcRecord_inUsdt() {
        TradingJournal record = spotRecord("0.05", "1");
        when(records.findOpenPaperSpotOf(user)).thenReturn(List.of(record));

        journal.closeSpotOnReset(
                user, Map.of(pair, new SpotExitPrice(new BigDecimal("0.055"), new BigDecimal("60000"))), AT);

        verify(records)
                .addExit(
                        eq(record.getId()),
                        any(),
                        any(),
                        argThat(realized -> realized.compareTo(new BigDecimal("300")) == 0),
                        any(),
                        eq(AT));
    }

    /** F7: a close the system makes without a fill (a rest, a reset) is refused without the quote's rate. */
    @Test
    void F7_aRemainderOrAResetWithoutARate_isRefused() {
        TradingJournal record = spotRecord("0.05", "1");
        when(entities.find(TradingJournal.class, record.getId())).thenReturn(record);
        when(records.findOpenPaperSpotOf(user)).thenReturn(List.of(record));
        SpotExitPrice noRate = new SpotExitPrice(new BigDecimal("0.055"), null);

        assertThatThrownBy(() -> journal.closeRemainder(record.getId(), noRate, AT))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.MARKET_PRICE_UNAVAILABLE);
        assertThatThrownBy(() -> journal.closeSpotOnReset(user, Map.of(pair, noRate), AT))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.MARKET_PRICE_UNAVAILABLE);
        verify(records, never()).addExit(any(), any(), any(), any(), any(), any());
    }

    /** F8: a fill that adds to an open Futures position adds its own commission to the record's entry fee. */
    @Test
    void F8_aFillAddingToAPosition_addsItsCommissionToTheEntryFee() {
        UUID position = UUID.randomUUID();
        TradingJournal record = futuresRecord(position);
        when(records.findByPaperPositionId(position)).thenReturn(Optional.of(record));
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(record);

        journal.on(futuresOpening(position, "3", "0.15", "0.05"));

        verify(records)
                .followPosition(
                        any(),
                        argThat(quantity -> quantity.compareTo(new BigDecimal("3")) == 0),
                        any(),
                        anyInt(),
                        argThat(added -> added.compareTo(new BigDecimal("0.05")) == 0),
                        eq(AT));
    }

    /** F8: the first fill opens the record with its own commission and adds nothing more. */
    @Test
    void F8_theFirstFill_opensTheRecordWithItsCommission_andAddsNothing() {
        UUID position = UUID.randomUUID();
        TradingJournal record = futuresRecord(position);
        when(records.findByPaperPositionId(position)).thenReturn(Optional.empty());
        when(records.saveAndFlush(any())).thenReturn(record);
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(record);

        journal.on(futuresOpening(position, "1", "0.05", "0.05"));

        verify(records).saveAndFlush(argThat(saved -> saved.getEntryFee().compareTo(new BigDecimal("0.05")) == 0));
        verify(records).followPosition(any(), any(), any(), anyInt(), argThat(added -> added.signum() == 0), eq(AT));
    }

    /** F3: a Spot reset closes each open record at its pair's price and announces the plan's close only. */
    @Test
    void F3_aResetClosesEachOpenRecord_andAnnouncesAPlansClose() {
        TradingJournal demo = spotRecord("100", "1");
        TradingJournal planned = spotRecord("100", "2");
        ReflectionTestUtils.setField(planned, "planId", UUID.randomUUID());
        TradingJournal soldOut = spotRecord("100", "1");
        ReflectionTestUtils.setField(soldOut, "exitQuantity", BigDecimal.ONE);
        when(records.findOpenPaperSpotOf(user)).thenReturn(List.of(demo, planned, soldOut));
        when(records.closeSoldOut(eq(demo.getId()), any(), any(), any(), any())).thenReturn(1);
        when(records.closeSoldOut(eq(planned.getId()), any(), any(), any(), any()))
                .thenReturn(1);
        when(entities.find(TradingJournal.class, demo.getId())).thenReturn(demo);
        when(entities.find(TradingJournal.class, planned.getId())).thenReturn(planned);

        journal.closeSpotOnReset(user, Map.of(pair, new SpotExitPrice(new BigDecimal("110"), BigDecimal.ONE)), AT);

        verify(records)
                .addExit(
                        eq(planned.getId()),
                        argThat(quantity -> quantity.compareTo(new BigDecimal("2")) == 0),
                        any(),
                        argThat(realized -> realized.compareTo(new BigDecimal("20")) == 0),
                        argThat(fee -> fee.signum() == 0),
                        eq(AT));
        verify(records, never()).addExit(eq(soldOut.getId()), any(), any(), any(), any(), any());
        verify(events, times(1)).publishEvent(any(PositionClosed.class));
    }

    /** F3: a pair of an open record with no price stops the reset. */
    @Test
    void F3_aRecordWhosePairHasNoPrice_stopsTheReset() {
        when(records.findOpenPaperSpotOf(user)).thenReturn(List.of(spotRecord("100", "1")));

        assertThatThrownBy(() -> journal.closeSpotOnReset(user, Map.of(), AT))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.MARKET_PRICE_UNAVAILABLE);
    }

    /** UC-21: only an OPEN Spot record of a paper buy is closed below the step; a closed or Futures one is left. */
    @Test
    void UC21_closeRemainder_leavesAClosedOrUnlinkedRecord() {
        TradingJournal closed = spotRecord("100", "1");
        ReflectionTestUtils.setField(closed, "status", PositionStatus.CLOSED);
        TradingJournal unlinked = futuresRecord(UUID.randomUUID());
        for (TradingJournal record : List.of(closed, unlinked)) {
            when(entities.find(TradingJournal.class, record.getId())).thenReturn(record);
            journal.closeRemainder(record.getId(), new SpotExitPrice(BigDecimal.TEN, BigDecimal.ONE), AT);
        }

        verify(records, never()).closeSoldOut(any(), any(), any(), any(), any());
    }

    /** UC-21: a record already sold to its last step closes without a new exit; a lost close announces nothing. */
    @Test
    void UC21_closeRemainder_withNothingLeft_addsNoExit_andALostCloseAnnouncesNothing() {
        TradingJournal record = spotRecord("100", "1");
        ReflectionTestUtils.setField(record, "exitQuantity", BigDecimal.ONE);
        when(entities.find(TradingJournal.class, record.getId())).thenReturn(record);

        journal.closeRemainder(record.getId(), new SpotExitPrice(BigDecimal.TEN, BigDecimal.ONE), AT);

        verify(records, never()).addExit(any(), any(), any(), any(), any(), any());
        verify(events, never()).publishEvent(any());
    }

    /** RF-35: a Futures close without its close average or funding uses the fill's price; a lost close is silent. */
    @Test
    void RF35_aFuturesCloseWithoutItsAverage_usesTheFillPrice() {
        UUID position = UUID.randomUUID();
        TradingJournal record = futuresRecord(position);
        when(records.findByPaperPositionId(position)).thenReturn(Optional.of(record));
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(record);

        journal.on(futuresClose(position, "TAKE_PROFIT_MARKET", null, null, null));

        verify(records)
                .closePosition(
                        any(),
                        any(),
                        any(),
                        argThat(exit -> exit.compareTo(new BigDecimal("100")) == 0),
                        eq(AT),
                        eq("TAKE_PROFIT"),
                        any(),
                        any(),
                        isNull(),
                        eq(AT));
        verify(events, never()).publishEvent(any());
    }

    /** RF-35: a plan's Futures position closed by a liquidation announces the close with its own figures. */
    @Test
    void RF35_aPlansLiquidatedPosition_announcesItsClose() {
        UUID position = UUID.randomUUID();
        TradingJournal record = futuresRecord(position);
        ReflectionTestUtils.setField(record, "planId", UUID.randomUUID());
        when(records.findByPaperPositionId(position)).thenReturn(Optional.of(record));
        when(records.closePosition(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(record);

        journal.on(futuresClose(position, "MARKET", "90", "-0.5", "LIQUIDATION"));

        verify(records)
                .closePosition(
                        any(),
                        any(),
                        any(),
                        argThat(exit -> exit.compareTo(new BigDecimal("90")) == 0),
                        any(),
                        eq("LIQUIDATION"),
                        any(),
                        any(),
                        argThat(funding -> funding.compareTo(new BigDecimal("-0.5")) == 0),
                        any());
        verify(events).publishEvent(any(PositionClosed.class));
    }

    /** RF-35: a fill of a position the journal never followed, that did not open it, records nothing. */
    @Test
    void RF35_aReducingFillOfAnUnfollowedPosition_recordsNothing() {
        UUID position = UUID.randomUUID();
        when(records.findByPaperPositionId(position)).thenReturn(Optional.empty());

        journal.on(futuresClose(position, "STOP_MARKET", null, null, null));

        verify(records, never()).saveAndFlush(any());
        verify(records, never()).closePosition(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** RF-35: without its opening fee, a new Futures record takes the position's fees so far and its fill time. */
    @Test
    void RF35_aNewFuturesRecordWithoutItsOpeningFee_takesTheFeesSoFar() {
        UUID position = UUID.randomUUID();
        TradingJournal record = futuresRecord(position);
        when(records.findByPaperPositionId(position)).thenReturn(Optional.empty());
        when(records.saveAndFlush(any())).thenReturn(record);
        when(entities.find(eq(TradingJournal.class), any())).thenReturn(record);

        journal.on(new PaperFuturesPositionFilled(
                user,
                position,
                pair,
                UUID.randomUUID(),
                null,
                "MARKET",
                true,
                new BigDecimal("100"),
                true,
                false,
                5,
                new BigDecimal("100"),
                BigDecimal.ONE,
                true,
                null,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal("0.07"),
                null,
                BigDecimal.ZERO,
                null,
                null,
                AT));

        verify(records)
                .saveAndFlush(argThat(saved -> saved.getEntryFee().compareTo(new BigDecimal("0.07")) == 0
                        && saved.getDirection() == Direction.SHORT
                        && saved.getEntryTime().equals(AT)));
    }

    /** RF-35: a second order of a plan that already has its record is recorded as a demo order. */
    @Test
    void RF35_aSecondBuyOfAPlanWithARecord_isADemoOrder() {
        UUID plan = UUID.randomUUID();
        when(records.findByPaperOrderId(any())).thenReturn(Optional.empty());
        when(records.existsByPlanId(plan)).thenReturn(true);
        when(records.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        journal.on(new PaperSpotFilled(
                user,
                UUID.randomUUID(),
                plan,
                pair,
                true,
                "MARKET",
                false,
                new BigDecimal("100"),
                BigDecimal.ONE,
                new BigDecimal("0.1"),
                new BigDecimal("0.999"),
                BigDecimal.ONE,
                AT));

        verify(records).saveAndFlush(argThat(saved -> saved.getPlanId() == null));
        verify(plans, never()).terms(any());
    }

    /** RF-35: a record already sold out is passed over by a later sale. */
    @Test
    void RF35_aSoldOutRecord_isPassedOverByASale() {
        TradingJournal soldOut = spotRecord("100", "1");
        ReflectionTestUtils.setField(soldOut, "exitQuantity", BigDecimal.ONE);
        when(records.findOpenPaperSpot(user, pair, null)).thenReturn(List.of(soldOut));

        journal.on(spotSale("110", "1", "0.11", "1"));

        verify(records, never()).addExit(any(), any(), any(), any(), any(), any());
    }

    private TradingJournal spotRecord(String entry, String quantity) {
        return TradingJournal.openFromPaper(
                user,
                pair,
                null,
                MarketType.SPOT,
                Direction.LONG,
                null,
                new BigDecimal(entry),
                new BigDecimal(quantity),
                AT.minusSeconds(60),
                LiquidityRole.TAKER,
                BigDecimal.ZERO,
                null,
                null,
                UUID.randomUUID(),
                null);
    }

    private TradingJournal futuresRecord(UUID position) {
        return TradingJournal.openFromPaper(
                user,
                pair,
                null,
                MarketType.FUTURES,
                Direction.LONG,
                5,
                new BigDecimal("100"),
                BigDecimal.ONE,
                AT.minusSeconds(60),
                LiquidityRole.TAKER,
                new BigDecimal("0.05"),
                null,
                null,
                null,
                position);
    }

    private PaperSpotFilled spotBuy(String price, String quantity, String fee, String rate) {
        return new PaperSpotFilled(
                user,
                UUID.randomUUID(),
                null,
                pair,
                true,
                "MARKET",
                false,
                new BigDecimal(price),
                new BigDecimal(quantity),
                new BigDecimal(fee),
                new BigDecimal(quantity),
                rate == null ? null : new BigDecimal(rate),
                AT);
    }

    private PaperSpotFilled spotSale(String price, String quantity, String fee, String rate) {
        return new PaperSpotFilled(
                user,
                UUID.randomUUID(),
                null,
                pair,
                false,
                "MARKET",
                false,
                new BigDecimal(price),
                new BigDecimal(quantity),
                new BigDecimal(fee),
                new BigDecimal(quantity),
                rate == null ? null : new BigDecimal(rate),
                AT);
    }

    private PaperFuturesPositionFilled futuresClose(
            UUID position, String orderType, String closeAverage, String funding, String closeReason) {
        return new PaperFuturesPositionFilled(
                user,
                position,
                pair,
                UUID.randomUUID(),
                null,
                orderType,
                false,
                new BigDecimal("100"),
                false,
                true,
                5,
                new BigDecimal("100"),
                BigDecimal.ONE,
                false,
                closeAverage == null ? null : new BigDecimal(closeAverage),
                BigDecimal.ONE,
                BigDecimal.ONE,
                new BigDecimal("0.1"),
                null,
                funding == null ? null : new BigDecimal(funding),
                closeReason,
                AT.minusSeconds(60),
                AT);
    }

    private PaperFuturesPositionFilled futuresOpening(
            UUID position, String maxQuantity, String feeSoFar, String openingFee) {
        return new PaperFuturesPositionFilled(
                user,
                position,
                pair,
                UUID.randomUUID(),
                null,
                "MARKET",
                false,
                new BigDecimal("100"),
                true,
                true,
                5,
                new BigDecimal("100"),
                new BigDecimal(maxQuantity),
                true,
                null,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal(feeSoFar),
                new BigDecimal(openingFee),
                BigDecimal.ZERO,
                null,
                AT.minusSeconds(60),
                AT);
    }
}

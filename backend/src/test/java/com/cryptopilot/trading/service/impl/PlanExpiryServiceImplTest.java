package com.cryptopilot.trading.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.MarketHealth;
import com.cryptopilot.market.PairFilters;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.trading.PlanOrderPlacer;
import com.cryptopilot.trading.entity.TradingPlan;
import com.cryptopilot.trading.event.TradingPlanExpired;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.repository.TradingPlanRepository;
import com.cryptopilot.trading.service.ReplayLockService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * NSF-09: due plans are expired by compare-and-set and announced; a pair under replay keeps its plans (D-79).
 *
 * <p>Rule: NSF-09, BR-32; D-79.
 */
class PlanExpiryServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-10-25T09:00:00.123456789Z");
    private static final Instant STORED_NOW = Instant.parse("2026-10-25T09:00:00.123456Z");
    private static final UUID PAIR = UUID.randomUUID();
    private static final UUID REPLAYING_PAIR = UUID.randomUUID();

    private final TradingPlanRepository plans = mock(TradingPlanRepository.class);
    private final ReplayLockService replays = mock(ReplayLockService.class);
    private final MarketApi market = mock(MarketApi.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final MarketHealth health = mock(MarketHealth.class);
    private final PlanOrderPlacer placer = mock(PlanOrderPlacer.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<PlanOrderPlacer> placerProvider = mock(ObjectProvider.class);

    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private final PlanExpiryServiceImpl expiry = new PlanExpiryServiceImpl(
            plans, replays, market, health, events, Clock.fixed(NOW, ZoneOffset.UTC), placerProvider, transactions);

    @BeforeEach
    void marketsOpen() {
        when(health.tradingOpen(any())).thenReturn(true);
        when(placerProvider.getObject()).thenReturn(placer);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    /**
     * Each plan expires in a transaction of its own: of three due plans, the middle one's cancel fails, its transaction
     * rolls back and the other two still expire. The paper lock is taken before each plan's row (NSF-07).
     */
    @Test
    void NSF09_aFailingPlan_rollsBackAlone_andTheBatchGoesOn() {
        TradingPlan first = plan(PAIR);
        TradingPlan failing = plan(PAIR);
        TradingPlan last = plan(PAIR);
        when(plans.findExpiring(any(), any())).thenReturn(List.of(first, failing, last));
        when(plans.expireIfActive(any(), any())).thenReturn(1);
        UUID failingOwner = failing.getUserId();
        UUID failingId = failing.getId();
        doThrow(new IllegalStateException("cancel failed")).when(placer).cancel(failingOwner, failingId);

        assertThat(expiry.expireDue(10, 1)).isEqualTo(2);

        verify(transactions, times(3)).getTransaction(any());
        verify(transactions, times(2)).commit(any());
        verify(transactions).rollback(any());
        verify(events, times(2)).publishEvent(any(TradingPlanExpired.class));
        InOrder lockFirst = inOrder(placer, plans);
        lockFirst.verify(placer).lockAccount(last.getUserId());
        lockFirst.verify(plans).expireIfActive(eq(last.getId()), any());
    }

    /**
     * PR #120 review (4): more failing plans than a page holds never keep the later plans from expiring. Pages of 2:
     * the first page is two failing plans, the next (read after the second) a third failing plan and a good one, the
     * last (after that good one) one more good plan, shorter than a page, which ends the run.
     */
    @Test
    void NSF09_failingPlansAtTheHead_neverHoldTheLaterPlansBack() {
        TradingPlan failing1 = plan(PAIR);
        TradingPlan failing2 = plan(PAIR);
        TradingPlan failing3 = plan(PAIR);
        TradingPlan good1 = plan(PAIR);
        TradingPlan good2 = plan(PAIR);
        when(plans.findExpiring(STORED_NOW, Limit.of(2))).thenReturn(List.of(failing1, failing2));
        when(plans.findExpiringAfter(STORED_NOW, failing2.getExpiresAt(), failing2.getId(), Limit.of(2)))
                .thenReturn(List.of(failing3, good1));
        when(plans.findExpiringAfter(STORED_NOW, good1.getExpiresAt(), good1.getId(), Limit.of(2)))
                .thenReturn(List.of(good2));
        when(plans.expireIfActive(any(), any())).thenReturn(1);
        for (TradingPlan failing : List.of(failing1, failing2, failing3)) {
            UUID owner = failing.getUserId();
            UUID id = failing.getId();
            doThrow(new IllegalStateException("cancel failed")).when(placer).cancel(owner, id);
        }

        assertThat(expiry.expireDue(2, 10)).isEqualTo(2);

        verify(plans).expireIfActive(good1.getId(), STORED_NOW);
        verify(plans).expireIfActive(good2.getId(), STORED_NOW);
        verify(transactions, times(3)).rollback(any());
        verify(events, times(2)).publishEvent(any(TradingPlanExpired.class));
    }

    /** PR #120 review (4): the page cap ends a run even while every page is full; the rest waits for the next run. */
    @Test
    void NSF09_aRun_stopsAtItsPageCap() {
        TradingPlan first = plan(PAIR);
        when(plans.findExpiring(STORED_NOW, Limit.of(1))).thenReturn(List.of(first));
        when(plans.expireIfActive(any(), any())).thenReturn(1);

        assertThat(expiry.expireDue(1, 1)).isEqualTo(1);

        verify(plans, never()).findExpiringAfter(any(), any(), any(), any());
    }

    /** D-159 (I5): a due plan of a paused market waits; the replay after the pause may still fill it in time. */
    @Test
    void D159_aDuePlanOfAPausedMarket_isLeftForALaterRun() {
        TradingPlan due = plan(PAIR);
        when(plans.findExpiring(STORED_NOW, Limit.of(10))).thenReturn(List.of(due));
        when(health.tradingOpen(MarketType.FUTURES)).thenReturn(false);

        assertThat(expiry.expireDue(10, 1)).isZero();
        verify(plans, never()).expireIfActive(any(), any());
        verifyNoInteractions(events);
    }

    @Test
    void NSF09_aDuePlan_isExpired_andAnnounced() {
        TradingPlan due = plan(PAIR);
        when(plans.findExpiring(STORED_NOW, Limit.of(10))).thenReturn(List.of(due));
        when(plans.expireIfActive(due.getId(), STORED_NOW)).thenReturn(1);
        when(market.tradablePair(PAIR, MarketType.FUTURES))
                .thenReturn(Optional.of(new TradablePair(
                        PAIR,
                        "BTCUSDT",
                        MarketType.FUTURES,
                        new PairFilters(new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("5")))));

        assertThat(expiry.expireDue(10, 1)).isEqualTo(1);

        verify(events)
                .publishEvent(new TradingPlanExpired(
                        due.getId(),
                        due.getUserId(),
                        MarketType.FUTURES,
                        PAIR,
                        Direction.SHORT,
                        "BTCUSDT",
                        STORED_NOW));
        verify(placer).cancel(due.getUserId(), due.getId());
    }

    /** D-79: a replay of the pair may still fill the plan from a candle before its expiry: it waits. */
    @Test
    void D79_aPlanOfAPairUnderReplay_isNotExpiredYet() {
        TradingPlan waiting = plan(REPLAYING_PAIR);
        when(plans.findExpiring(any(), any())).thenReturn(List.of(waiting));
        when(replays.isReplaying(MarketType.FUTURES, REPLAYING_PAIR)).thenReturn(true);

        assertThat(expiry.expireDue(10, 1)).isZero();

        verify(plans, never()).expireIfActive(any(), any());
        verifyNoInteractions(events);
    }

    /** A plan filled, cancelled or invalidated first: the compare-and-set changes nothing and nothing is announced. */
    @Test
    void NSF09_aPlanDecidedFirst_isNotExpired_andTheEventStaysUnsent() {
        TradingPlan decided = plan(PAIR);
        when(plans.findExpiring(any(), any())).thenReturn(List.of(decided));
        when(plans.expireIfActive(eq(decided.getId()), any())).thenReturn(0);

        assertThat(expiry.expireDue(10, 1)).isZero();

        verifyNoInteractions(events);
        verify(placer, never()).cancel(any(), any());
    }

    /** A pair whose symbol cannot be read still expires its plan; the event names no symbol. */
    @Test
    void NSF09_aPairWithoutASymbol_stillExpiresItsPlan() {
        TradingPlan due = plan(PAIR);
        when(plans.findExpiring(any(), any())).thenReturn(List.of(due));
        when(plans.expireIfActive(eq(due.getId()), any())).thenReturn(1);
        when(market.tradablePair(PAIR, MarketType.FUTURES)).thenReturn(Optional.empty());

        expiry.expireDue(10, 1);

        verify(events)
                .publishEvent(new TradingPlanExpired(
                        due.getId(), due.getUserId(), MarketType.FUTURES, PAIR, Direction.SHORT, null, STORED_NOW));
    }

    private static TradingPlan plan(UUID pair) {
        TradingPlan plan = mock(TradingPlan.class);
        when(plan.getId()).thenReturn(UUID.randomUUID());
        when(plan.getUserId()).thenReturn(UUID.randomUUID());
        when(plan.getMarket()).thenReturn(MarketType.FUTURES);
        when(plan.getPairId()).thenReturn(pair);
        when(plan.getDirection()).thenReturn(Direction.SHORT);
        when(plan.getExpiresAt()).thenReturn(NOW.minusSeconds(60));
        return plan;
    }
}

package com.cryptopilot.trading.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.support.PlanNotifications;
import com.cryptopilot.support.TestcontainersConfig;
import com.cryptopilot.trading.PlanOrderPlacer;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.calculator.warning.PlanFixture;
import com.cryptopilot.trading.entity.TradingPlan;
import com.cryptopilot.trading.event.TradingPlanActivated;
import com.cryptopilot.trading.exception.IllegalPlanStateException;
import com.cryptopilot.trading.job.MatchingWorker;
import com.cryptopilot.trading.model.Invalidation;
import com.cryptopilot.trading.model.PlanDetails;
import com.cryptopilot.trading.model.PriceRange;
import com.cryptopilot.trading.model.TrackedEntry;
import com.cryptopilot.trading.model.enums.AnalysisTimeframe;
import com.cryptopilot.trading.model.enums.EntryType;
import com.cryptopilot.trading.model.enums.InvalidationReason;
import com.cryptopilot.trading.model.enums.PlanStatus;
import com.cryptopilot.trading.repository.TradingPlanRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The compare-and-set fill and invalidation against the real schema: a fill, an invalidation, a cancel and an expiry
 * of the same ACTIVE plan race, and exactly one of them changes it. Each test commits its own writes;
 * {@link #removeRows()} deletes them.
 *
 * <p>Rule: NSF-07, BR-32, BR-68, UC-19; TECHNICAL_DESIGN 5.5 and 7.7; D-111 (M3).
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class MatchingRaceTest {

    /** The administrator V3 seeded; any account will do as the plan's owner. */
    private static final UUID SEEDED_ACCOUNT = UUID.fromString("019b76da-a800-7000-8000-000000000001");

    private static final Instant NOW = Instant.parse("2026-10-03T08:00:00Z");
    private static final Instant FILLED_AT = NOW.plusSeconds(60);
    private static final PlanDetails LIMIT = new PlanDetails(
            EntryType.LIMIT, NOW.plus(Duration.ofDays(7)), null, null, null, AnalysisTimeframe.ONE_HOUR);
    private static final PlanDetails STOP =
            new PlanDetails(EntryType.STOP, NOW.plus(Duration.ofDays(7)), null, null, null, AnalysisTimeframe.ONE_HOUR);
    private static final PlanDetails MARKET =
            new PlanDetails(EntryType.MARKET, null, null, null, null, AnalysisTimeframe.ONE_HOUR);

    @Autowired
    private MatchingService matching;

    @Autowired
    private TradingPlanService tradingPlans;

    @Autowired
    private TradingPlanApi planApi;

    @Autowired
    private PlanOrderPlacer placer;

    @Autowired
    private TradingPlanRepository plans;

    @Autowired
    private MatchingWorker worker;

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    private UUID pair;
    private UUID baseCoin;
    private UUID quoteCoin;

    @BeforeEach
    void insertPair() {
        OffsetDateTime at = NOW.atOffset(ZoneOffset.UTC);
        String suffix = Long.toString(System.nanoTime() % 1_000_000_000L);
        baseCoin = UUID.randomUUID();
        quoteCoin = UUID.randomUUID();
        pair = UUID.randomUUID();
        for (Object[] coin : new Object[][] {{baseCoin, "MRB" + suffix}, {quoteCoin, "MRQ" + suffix}}) {
            jdbc.sql("insert into coin (coin_id, symbol, coin_name, created_at, updated_at) values (?, ?, ?, ?, ?)")
                    .params(coin[0], coin[1], coin[1], at, at)
                    .update();
        }
        jdbc.sql("""
                        insert into crypto_pair (pair_id, base_coin_id, quote_coin_id, symbol, pair_status,
                                                 spot_exchange_status, created_at, updated_at)
                        values (?, ?, ?, ?, 'INACTIVE', 'TRADING', ?, ?)""").params(pair, baseCoin, quoteCoin, "MR" + suffix, at, at).update();
    }

    @AfterEach
    void removeRows() {
        PlanNotifications.removeOfPair(jdbc, pair);
        jdbc.sql("delete from trading_journal where pair_id = ?").param(pair).update();
        jdbc.sql("delete from trading_plan where pair_id = ?").param(pair).update();
        jdbc.sql("delete from crypto_pair where pair_id = ?").param(pair).update();
        jdbc.sql("delete from coin where coin_id in (?, ?)")
                .params(baseCoin, quoteCoin)
                .update();
    }

    @Test
    void NSF07_RF33_anActivePlan_isExecutedOnceByItsPaperFill_withItsFillInstantAndANewVersion() {
        UUID id = activePlan(LIMIT);
        long version = plan(id).getVersion();

        assertThat(filled(id, FILLED_AT)).isTrue();
        assertThat(filled(id, FILLED_AT.plusSeconds(60)))
                .as("a second fill finds nothing ACTIVE")
                .isFalse();

        TradingPlan filled = plan(id);
        assertThat(filled.getStatus()).isEqualTo(PlanStatus.EXECUTED);
        assertThat(filled.getExecutedAt()).isEqualTo(FILLED_AT);
        assertThat(filled.getFillPrice())
                .as("Q1: the candle fill's price, stored")
                .isEqualByComparingTo("100");
        assertThat(filled.getVersion()).isEqualTo(version + 1);
    }

    @Test
    void NSF07_aDraftOrACancelledPlan_isNeverFilled() {
        UUID draft = inTransaction(() -> plans.save(draft(LIMIT))).getId();
        UUID cancelled = activePlan(LIMIT);
        tradingPlans.cancel(SEEDED_ACCOUNT, cancelled);

        assertThat(filled(draft, FILLED_AT)).isFalse();
        assertThat(filled(cancelled, FILLED_AT)).isFalse();
        assertThat(plan(draft).getStatus()).isEqualTo(PlanStatus.DRAFT);
        assertThat(plan(cancelled).getStatus()).isEqualTo(PlanStatus.CANCELLED);
    }

    @Test
    void NSF07_theBooksStart_fromTheActiveLimitAndStopPlans() {
        UUID limit = activePlan(LIMIT);
        UUID stop = activePlan(STOP);
        UUID market = activePlan(MARKET);
        UUID draft = inTransaction(() -> plans.save(draft(LIMIT))).getId();

        assertThat(matching.activeEntries())
                .extracting(TrackedEntry::planId)
                .contains(limit, stop)
                .doesNotContain(market, draft);
        assertThat(matching.activeEntries())
                .filteredOn(entry -> entry.planId().equals(limit))
                .singleElement()
                .satisfies(entry -> {
                    assertThat(entry.pairId()).isEqualTo(pair);
                    assertThat(entry.entryPrice()).isEqualByComparingTo("100");
                    assertThat(entry.activatedAt()).isEqualTo(NOW);
                });
    }

    @Test
    void BR68_anActivePlan_isInvalidatedOnce_withItsReasonAndInstant() {
        UUID id = activePlan(STOP);

        assertThat(matching.invalidate(invalidation(id))).isTrue();
        assertThat(matching.invalidate(invalidation(id)))
                .as("a second invalidation finds nothing ACTIVE")
                .isFalse();
        assertThat(filled(id, FILLED_AT)).as("nor does a fill").isFalse();

        TradingPlan invalidated = plan(id);
        assertThat(invalidated.getStatus()).isEqualTo(PlanStatus.INVALIDATED);
        assertThat(invalidated.getInvalidatedAt()).isEqualTo(FILLED_AT);
        assertThat(invalidated.getInvalidationReason()).isEqualTo(InvalidationReason.STOP_LOSS_REACHED);
        assertThat(invalidated.getExecutedAt()).isNull();
    }

    /** D-111 M3: a fill and an invalidation of the same plan, say one of them a late retry, never both land. */
    @RepeatedTest(20)
    void BR68_aFillAndAnInvalidationOfTheSamePlan_haveExactlyOneWinner() throws Exception {
        UUID id = activePlan(STOP);
        Invalidation invalidation = invalidation(id);

        List<Boolean> won = race(() -> filled(id, FILLED_AT), () -> matching.invalidate(invalidation));

        assertThat(won).containsExactlyInAnyOrder(true, false);
        TradingPlan after = plan(id);
        if (won.getFirst()) {
            assertThat(after.getStatus()).isEqualTo(PlanStatus.EXECUTED);
            assertThat(after.getInvalidatedAt()).isNull();
        } else {
            assertThat(after.getStatus()).isEqualTo(PlanStatus.INVALIDATED);
            assertThat(after.getExecutedAt()).isNull();
        }
    }

    /** A cancel and an invalidation: the loser is a cancel refused with MSG43 or an invalidation that changes nothing. */
    @RepeatedTest(20)
    void BR68_aCancelAndAnInvalidationOfTheSamePlan_haveExactlyOneWinner() throws Exception {
        UUID id = activePlan(LIMIT);
        Invalidation invalidation = invalidation(id);

        List<Boolean> won = race(() -> matching.invalidate(invalidation), () -> {
            try {
                tradingPlans.cancel(SEEDED_ACCOUNT, id);
                return true;
            } catch (IllegalPlanStateException lost) {
                assertThat(lost.errorCode().messageCode()).isEqualTo("MSG43");
                assertThat(lost.status()).isEqualTo(PlanStatus.INVALIDATED);
                return false;
            }
        });

        assertThat(won).containsExactlyInAnyOrder(true, false);
        assertThat(plan(id).getStatus()).isEqualTo(won.getFirst() ? PlanStatus.INVALIDATED : PlanStatus.CANCELLED);
    }

    /**
     * An expiry (NSF-09; its sweep is T-046) loads the plan under its row lock and saves it EXPIRED, as a cancel does;
     * against an invalidation exactly one of them changes the plan.
     */
    @RepeatedTest(20)
    void BR68_anExpiryAndAnInvalidationOfTheSamePlan_haveExactlyOneWinner() throws Exception {
        UUID id = activePlan(LIMIT);
        Invalidation invalidation = invalidation(id);
        Instant afterExpiry = NOW.plus(Duration.ofDays(8));

        List<Boolean> won = race(() -> matching.invalidate(invalidation), () -> {
            try {
                return inTransaction(() -> {
                    TradingPlan plan = plans.findForUpdate(id, SEEDED_ACCOUNT).orElseThrow();
                    plan.expire(afterExpiry);
                    plans.save(plan);
                    return true;
                });
            } catch (IllegalPlanStateException lost) {
                assertThat(lost.status()).isEqualTo(PlanStatus.INVALIDATED);
                return false;
            }
        });

        assertThat(won).containsExactlyInAnyOrder(true, false);
        TradingPlan after = plan(id);
        if (won.getFirst()) {
            assertThat(after.getStatus()).isEqualTo(PlanStatus.INVALIDATED);
            assertThat(after.getExpiredAt()).isNull();
        } else {
            assertThat(after.getStatus()).isEqualTo(PlanStatus.EXPIRED);
            assertThat(after.getInvalidatedAt()).isNull();
        }
    }

    @RepeatedTest(20)
    void NSF07_aCancelAndAFillOfTheSamePlan_haveExactlyOneWinner_andTheLosingCancelIsMsg43() throws Exception {
        UUID id = activePlan(LIMIT);
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<Boolean> fill = () -> {
            together.await();
            return filled(id, FILLED_AT);
        };
        Callable<IllegalPlanStateException> cancel = () -> {
            together.await();
            try {
                tradingPlans.cancel(SEEDED_ACCOUNT, id);
                return null;
            } catch (IllegalPlanStateException lost) {
                return lost;
            }
        };

        boolean filled;
        IllegalPlanStateException refused;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> filling = pool.submit(fill);
            Future<IllegalPlanStateException> cancelling = pool.submit(cancel);
            filled = filling.get();
            refused = cancelling.get();
        }

        TradingPlan after = plan(id);
        if (filled) {
            assertThat(refused).as("the cancel lost to the fill").isNotNull();
            assertThat(refused.errorCode()).isEqualTo(ErrorCode.TRADING_PLAN_STATUS_TRANSITION_INVALID);
            assertThat(refused.errorCode().messageCode()).isEqualTo("MSG43");
            assertThat(refused.status()).isEqualTo(PlanStatus.EXECUTED);
            assertThat(after.getStatus()).isEqualTo(PlanStatus.EXECUTED);
            assertThat(after.getCancelledAt()).isNull();
        } else {
            assertThat(refused).as("the fill lost to the cancel").isNull();
            assertThat(after.getStatus()).isEqualTo(PlanStatus.CANCELLED);
            assertThat(after.getExecutedAt()).isNull();
        }
    }

    /**
     * NSF-07 with the locks a paper fill really holds: the fill takes the Trader's paper lock and then the plan's row,
     * while the cancel starts at once. Both take them in that order, so neither waits on the other in a cycle: no
     * deadlock (40P01) in any run, exactly one wins, and a losing cancel is MSG43.
     *
     * <p>Reference: Gray, J. &amp; Reuter, A. (1993). <i>Transaction Processing: Concepts and Techniques</i>, §7.11.
     */
    @RepeatedTest(30)
    void NSF07_aCancelAndAPaperFillHoldingThePaperLock_neverDeadlock_andTheLosingCancelIsMsg43() throws Exception {
        UUID id = activePlan(LIMIT);
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<Boolean> fill = () -> {
            together.await();
            return inTransaction(() -> {
                placer.lockAccount(SEEDED_ACCOUNT);
                pause(Duration.ofMillis(40));
                return planApi.entryFilled(id, UUID.randomUUID(), true, new BigDecimal("100"), true, FILLED_AT);
            });
        };
        Callable<RuntimeException> cancel = () -> {
            together.await();
            pause(Duration.ofMillis(10));
            try {
                tradingPlans.cancel(SEEDED_ACCOUNT, id);
                return null;
            } catch (RuntimeException lost) {
                return lost;
            }
        };

        boolean filled;
        RuntimeException refused;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> filling = pool.submit(fill);
            Future<RuntimeException> cancelling = pool.submit(cancel);
            filled = filling.get();
            refused = cancelling.get();
        }

        TradingPlan after = plan(id);
        if (filled) {
            assertThat(refused)
                    .as("the cancel lost to the fill, as MSG43 and not a deadlock")
                    .isInstanceOf(IllegalPlanStateException.class);
            assertThat(((IllegalPlanStateException) refused).errorCode().messageCode())
                    .isEqualTo("MSG43");
            assertThat(after.getStatus()).isEqualTo(PlanStatus.EXECUTED);
        } else {
            assertThat(refused).as("the fill lost to the cancel").isNull();
            assertThat(after.getStatus()).isEqualTo(PlanStatus.CANCELLED);
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The engine works on a worker thread, so the test waits for its decision with a bound instead of polling the wall
     * clock: a LIMIT plan activated after the start is invalidated by a range that reaches its take profit (BR-68).
     *
     * <p>Reference: Freeman, S., &amp; Pryce, N. (2009). <i>Growing Object-Oriented Software, Guided by Tests</i>.
     * Addison-Wesley, ch. 27 (testing asynchronous code); Luo, Q., Hariri, F., Eloussi, L., &amp; Marinov, D. (2014).
     * An Empirical Analysis of Flaky Tests. FSE 2014.
     */
    @Test
    void BR68_aLimitPlanActivatedAfterStart_isInvalidatedByARangeThatReachesItsTakeProfit() {
        UUID id = activePlan(LIMIT);
        inTransaction(() -> {
            events.publishEvent(activated(id));
            return null;
        });

        // The listener queued the entry on commit, so this range reaches its partition after it.
        assertThat(worker.submit(new PriceRange(
                        MarketType.FUTURES,
                        pair,
                        plan(id).getTakeProfit(),
                        plan(id).getTakeProfit().add(BigDecimal.ONE),
                        FILLED_AT)))
                .isTrue();

        await("plan invalidated")
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(20))
                .until(() -> plan(id).getStatus() == PlanStatus.INVALIDATED);
        assertThat(plan(id).getInvalidatedAt()).isEqualTo(FILLED_AT);
    }

    private TradingPlanActivated activated(UUID id) {
        TradingPlan plan = plan(id);
        return new TradingPlanActivated(
                id,
                plan.getUserId(),
                plan.getMarket(),
                pair,
                plan.getDirection(),
                plan.getEntryType(),
                plan.getEntryPrice(),
                plan.getStopLoss(),
                plan.getTakeProfit(),
                plan.getInvalidationPrice(),
                plan.getActivatedAt());
    }

    /** Runs both together, released at once by a barrier, and answers whether each changed the plan, in order. */
    private static List<Boolean> race(Callable<Boolean> first, Callable<Boolean> second) throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> one = pool.submit(() -> {
                together.await();
                return first.call();
            });
            Future<Boolean> two = pool.submit(() -> {
                together.await();
                return second.call();
            });
            return List.of(one.get(), two.get());
        }
    }

    /** The stop loss of a STOP plan, or the take profit of a LIMIT plan, reached at {@link #FILLED_AT}. */
    private Invalidation invalidation(UUID id) {
        TradingPlan plan = plan(id);
        TrackedEntry entry = new TrackedEntry(
                id,
                SEEDED_ACCOUNT,
                plan.getMarket(),
                pair,
                plan.getDirection(),
                plan.getEntryType(),
                plan.getEntryPrice(),
                plan.getStopLoss(),
                plan.getTakeProfit(),
                plan.getInvalidationPrice(),
                NOW);
        InvalidationReason reason = plan.getEntryType() == EntryType.STOP
                ? InvalidationReason.STOP_LOSS_REACHED
                : InvalidationReason.TAKE_PROFIT_REACHED;
        return new Invalidation(entry, reason, FILLED_AT);
    }

    /**
     * The plan's paper entry order filling at 100 as a maker at {@code at}, in a transaction of its own, as a paper
     * fill reports it (RF-33): whether it made the plan EXECUTED.
     */
    private boolean filled(UUID id, Instant at) {
        return inTransaction(() -> planApi.entryFilled(id, UUID.randomUUID(), true, new BigDecimal("100"), true, at));
    }

    private UUID activePlan(PlanDetails details) {
        return inTransaction(() -> {
                    TradingPlan plan = draft(details);
                    plan.activate(PlanFixture.futuresLong().build(), List.of(), NOW);
                    return plans.save(plan);
                })
                .getId();
    }

    private TradingPlan draft(PlanDetails details) {
        return TradingPlan.draft(SEEDED_ACCOUNT, pair, PlanFixture.futuresLong().build(), details, List.of());
    }

    private TradingPlan plan(UUID id) {
        return inTransaction(() -> plans.findById(id).orElseThrow());
    }

    private <T> T inTransaction(Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(status -> work.get());
    }
}

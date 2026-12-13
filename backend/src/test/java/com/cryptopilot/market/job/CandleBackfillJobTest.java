package com.cryptopilot.market.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cryptopilot.market.client.BinanceClientProperties;
import com.cryptopilot.market.client.BinanceRestClient;
import com.cryptopilot.market.client.InMemoryBinanceBans;
import com.cryptopilot.market.client.StubExchange;
import com.cryptopilot.market.client.StubExchange.Answer;
import com.cryptopilot.market.config.CandleBackfillProperties;
import com.cryptopilot.market.event.GapDetected;
import com.cryptopilot.market.event.MarketStreamReconnected;
import com.cryptopilot.market.event.PairMarketEnabled;
import com.cryptopilot.market.event.PairRegistered;
import com.cryptopilot.market.event.SymbolsSynchronised;
import com.cryptopilot.market.job.CandleBackfillJob.Outcome;
import com.cryptopilot.market.model.BackfillRun;
import com.cryptopilot.market.model.GapFill;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.market.repository.CryptoPairRepository;
import com.cryptopilot.market.repository.OhlcvRepository;
import com.cryptopilot.market.service.CandleBackfillService;
import com.cryptopilot.market.service.DroppedGapService;
import com.cryptopilot.market.service.SyntheticKlines;
import com.cryptopilot.market.service.impl.CandleBackfillServiceImpl;
import com.cryptopilot.support.MutableTestClock;
import com.cryptopilot.support.TestcontainersConfig;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * The NSF-02 job: each outcome of a backfill run and each refusal of the exchange leads to its scheduling
 * outcome — a continuation handed to the scheduler for an instant, or nothing until the next run — and the
 * scheduler's thread is never held.
 *
 * <p>Rule: NSF-02; TECHNICAL_DESIGN 7.1.2 (the caller contract); D-41.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class CandleBackfillJobTest {

    private static final Instant NOW = Instant.parse("2026-09-24T10:07:30Z");
    private static final String KLINES = "/api/v3/klines";

    @Autowired
    private CryptoPairRepository pairs;

    @Autowired
    private OhlcvRepository candles;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private JdbcClient sql;

    @Autowired
    private DroppedGapService droppedGaps;

    private final MutableTestClock clock = new MutableTestClock(NOW);
    private final SyntheticKlines exchangeKlines = new SyntheticKlines(NOW);
    private final List<Scheduled> scheduled = new ArrayList<>();
    private final List<Boolean> cancelled = new ArrayList<>();

    private StubExchange exchange;
    private BinanceRestClient client;

    @BeforeEach
    void startTheStandIn() throws Exception {
        exchange = new StubExchange();
        exchange.respond(KLINES, exchangeKlines::answer);
        client = clientFor(exchange.baseUrl(), 5);
        tradingPair();
    }

    @AfterEach
    void stopEverything() {
        client.close();
        exchange.close();
        sql.sql("delete from ohlcv").update();
        sql.sql("delete from dropped_backfill_gap").update();
        sql.sql("delete from crypto_pair").update();
        sql.sql("delete from coin").update();
    }

    @Test
    void NSF02_aFinishedRun_isCompletedAndSchedulesNothing() {
        assertThat(job(true).run(MarketType.SPOT)).isEqualTo(Outcome.COMPLETED);
        assertThat(scheduled).isEmpty();
    }

    /** Paused at the weight share: continued at the next minute, without holding the thread. */
    @Test
    void NSF02_aPausedRun_isContinuedAtTheNextMinute() {
        exchangeKlines.usedWeight(3000);

        assertThat(job(true).run(MarketType.SPOT)).isEqualTo(Outcome.CONTINUATION_SCHEDULED);

        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.at())
                .isEqualTo(Instant.parse("2026-09-24T10:08:00Z")));
    }

    /** RATE_LIMITED and BANNED: continued at the exchange's retryAt. */
    @Test
    void NSF02_aRateLimitOrABan_isContinuedAtRetryAt() {
        exchange.on(KLINES, Answer.status(429).withHeader("Retry-After", "30"));
        assertThat(job(true).run(MarketType.SPOT)).isEqualTo(Outcome.CONTINUATION_SCHEDULED);

        client.close();
        client = clientFor(exchange.baseUrl(), 5);
        exchange.on(KLINES, Answer.status(418).withHeader("Retry-After", "7200"));
        assertThat(job(true).run(MarketType.SPOT)).isEqualTo(Outcome.CONTINUATION_SCHEDULED);

        assertThat(scheduled).extracting(Scheduled::at).containsExactly(NOW.plusSeconds(30), NOW.plusSeconds(7200));
    }

    /** UNAVAILABLE waits for the next run; the open circuit that follows is continued at its end. */
    @Test
    void NSF02_anOutageWaits_andAnOpenCircuitIsContinuedAtItsEnd() {
        client.close();
        client = clientFor(exchange.baseUrl(), 1);
        exchange.on(KLINES, Answer.status(503));
        CandleBackfillJob job = job(true);

        assertThat(job.run(MarketType.SPOT)).isEqualTo(Outcome.WAIT_FOR_NEXT_RUN);
        assertThat(scheduled).isEmpty();
        assertThat(job.run(MarketType.SPOT)).isEqualTo(Outcome.CONTINUATION_SCHEDULED);
        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.at())
                .isEqualTo(NOW.plusSeconds(30)));
    }

    /** A newer continuation replaces the pending one of that market. */
    @Test
    void NSF02_aNewContinuation_replacesThePendingOne() {
        exchangeKlines.usedWeight(3000);
        CandleBackfillJob job = job(true);

        job.run(MarketType.SPOT);
        job.run(MarketType.SPOT);

        assertThat(scheduled).hasSize(2);
        assertThat(cancelled).containsExactly(true);
    }

    /** An unexpected failure waits for the next run rather than escaping into the scheduler. */
    @Test
    void NSF02_anUnexpectedFailure_waitsForTheNextRun() {
        CandleBackfillJob broken =
                new CandleBackfillJob(null, droppedGaps, recordingScheduler(), properties(true), clock);

        assertThat(broken.run(MarketType.SPOT)).isEqualTo(Outcome.WAIT_FOR_NEXT_RUN);
    }

    /**
     * A queued gap whose fill keeps failing with an error that is not the exchange's (a write the database refuses)
     * must not hold up the market's backfill run after run.
     */
    @Test
    void NSF02_aGapThatAlwaysFails_doesNotBlockTheBackfill() {
        CandleBackfillService backfill = mock(CandleBackfillService.class);
        GapDetected gap = gap(Instant.parse("2026-09-23T00:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));
        when(backfill.fillGap(gap)).thenThrow(new DataIntegrityViolationException("candle refused"));
        when(backfill.backfill(MarketType.SPOT))
                .thenReturn(new BackfillRun(MarketType.SPOT, 0, 0, Optional.empty(), List.of()));
        CandleBackfillJob job =
                new CandleBackfillJob(backfill, droppedGaps, recordingScheduler(), properties(true), clock);
        job.onGapDetected(gap);

        job.run(MarketType.SPOT);
        job.run(MarketType.SPOT);

        verify(backfill, atLeastOnce()).backfill(MarketType.SPOT);
        assertThat(job.queuedGaps(MarketType.SPOT))
                .as("kept for another attempt")
                .containsExactly(gap);

        job.run(MarketType.SPOT);

        assertThat(job.queuedGaps(MarketType.SPOT))
                .as("dropped after %d failures", CandleBackfillJob.MAX_GAP_ATTEMPTS)
                .isEmpty();
    }

    /**
     * A gap dropped after its third failure is stored with its range, how many times it failed, a one-line summary of
     * the last error and when it was dropped, so the drop can be queried and not only read from the log.
     */
    @Test
    void NSF02_aGapDroppedAfterThreeFailures_isStoredWithItsFields() {
        CandleBackfillService backfill = completingBackfill();
        GapDetected gap = gap(Instant.parse("2026-09-23T00:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));
        when(backfill.fillGap(gap))
                .thenThrow(new DataIntegrityViolationException("candle refused\n  Detail: Key (open_time) exists"));
        CandleBackfillJob job = jobOver(backfill);
        job.onGapDetected(gap);

        job.run(MarketType.SPOT);
        job.run(MarketType.SPOT);
        assertThat(droppedGaps.droppedGaps(MarketType.SPOT))
                .as("not dropped before the last attempt")
                .isEmpty();
        clock.set(NOW.plusSeconds(7200));
        job.run(MarketType.SPOT);

        assertThat(droppedGaps.droppedGaps(MarketType.SPOT)).singleElement().satisfies(dropped -> {
            assertThat(dropped.gap()).isEqualTo(gap);
            assertThat(dropped.failureCount()).isEqualTo(CandleBackfillJob.MAX_GAP_ATTEMPTS);
            assertThat(dropped.lastError()).isEqualTo("DataIntegrityViolationException: candle refused");
            assertThat(dropped.droppedAt()).isEqualTo(NOW.plusSeconds(7200));
        });
        assertThat(droppedGaps.droppedGaps(MarketType.FUTURES)).isEmpty();
    }

    /**
     * A dropped gap is not retried on its own: reported again by the stream, or found again (or a part of it) by the
     * start-up scan, it is not queued, and its fill is never attempted again.
     */
    @Test
    void NSF02_aDroppedGap_isNotRetried() {
        CandleBackfillService backfill = completingBackfill();
        GapDetected gap = gap(Instant.parse("2026-09-23T00:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));
        GapDetected inside = gap(Instant.parse("2026-09-23T02:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));
        when(backfill.fillGap(gap)).thenThrow(new IllegalStateException("cannot be written"));
        when(backfill.storedGaps()).thenReturn(List.of(inside));
        CandleBackfillJob job = jobOver(backfill);
        job.onGapDetected(gap);
        for (int attempt = 0; attempt < CandleBackfillJob.MAX_GAP_ATTEMPTS; attempt++) {
            job.run(MarketType.SPOT);
        }

        job.onGapDetected(gap);
        CandleBackfillJob restarted = jobOver(backfill);

        assertThat(job.queuedGaps(MarketType.SPOT))
                .as("reported again by the stream")
                .isEmpty();
        assertThat(restarted.scanForStoredGaps()).as("found again at start-up").isZero();
        assertThat(restarted.queuedGaps(MarketType.SPOT)).isEmpty();
        job.run(MarketType.SPOT);
        restarted.run(MarketType.SPOT);
        verify(backfill, times(CandleBackfillJob.MAX_GAP_ATTEMPTS)).fillGap(gap);
        verify(backfill, never()).fillGap(inside);
    }

    /** The gaps queued behind a dropped one are filled in the run that drops it, and so are the series. */
    @Test
    void NSF02_otherGaps_continueToBackfillAfterADrop() {
        CandleBackfillService backfill = completingBackfill();
        GapDetected broken = gap(Instant.parse("2026-09-23T00:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));
        GapDetected healthy = gap(Instant.parse("2026-09-22T00:00:00Z"), Instant.parse("2026-09-22T05:00:00Z"));
        when(backfill.fillGap(broken)).thenThrow(new IllegalStateException("cannot be written"));
        when(backfill.fillGap(healthy)).thenReturn(new GapFill(6, Optional.empty(), Optional.empty()));
        CandleBackfillJob job = jobOver(backfill);
        job.onGapDetected(broken);
        job.onGapDetected(healthy);

        for (int attempt = 0; attempt < CandleBackfillJob.MAX_GAP_ATTEMPTS; attempt++) {
            assertThat(job.run(MarketType.SPOT)).isEqualTo(Outcome.COMPLETED);
        }

        verify(backfill).fillGap(healthy);
        verify(backfill, times(CandleBackfillJob.MAX_GAP_ATTEMPTS)).backfill(MarketType.SPOT);
        assertThat(job.queuedGaps(MarketType.SPOT)).isEmpty();
        assertThat(droppedGaps.droppedGaps(MarketType.SPOT))
                .extracting(dropped -> dropped.gap())
                .containsExactly(broken);
    }

    /** After a symbol synchronisation of a market, that market's backfill is scheduled at once. */
    @Test
    void NSF02_aSymbolSynchronisation_triggersThatMarketsBackfill() {
        job(true).onSymbolsSynchronised(new SymbolsSynchronised(MarketType.FUTURES));

        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.at())
                .isEqualTo(NOW));
    }

    /** Inside a transaction: the backfill is scheduled once it commits, never when it rolls back. */
    @Test
    void UC45_aPairTurnedOn_waitsForTheCommit_andARollbackSchedulesNothing() {
        PairMarketEnabled enabled = new PairMarketEnabled(UUID.randomUUID(), "TRXUSDT", MarketType.SPOT);
        CandleBackfillJob job = job(true);

        TransactionSynchronizationManager.initSynchronization();
        try {
            job.onPairMarketEnabled(enabled);
            assertThat(scheduled).isEmpty();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(scheduled).as("rolled back").isEmpty();

        TransactionSynchronizationManager.initSynchronization();
        try {
            job.onPairMarketEnabled(enabled);
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(scheduled).as("committed").hasSize(1);
    }

    /** Enabled, the hourly cron is registered; runAll backfills both markets. */
    @Test
    void NSF02_start_registersTheHourlyCron() {
        CandleBackfillJob job = job(true);

        job.start();
        job.runAll();

        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.trigger())
                .isInstanceOfSatisfying(CronTrigger.class, cron -> assertThat(cron.getExpression())
                        .isEqualTo("0 1 * * * *")));
        assertThat(exchange.hits(KLINES)).isPositive();
    }

    /** Disabled, as without the dev or prod profile, nothing is scheduled, not even after a synchronisation. */
    @Test
    void NSF02_aDisabledJob_schedulesNothing() {
        CandleBackfillJob job = job(false);

        job.start();
        job.onSymbolsSynchronised(new SymbolsSynchronised(MarketType.SPOT));

        assertThat(scheduled).isEmpty();
    }

    /** NSF-03 reports a gap: it is queued, its market is run now, and the gap is filled before the catch-up. */
    @Test
    void NSF03_aDetectedGap_isQueuedAndFilledByTheNextRun() {
        CandleBackfillJob job = job(true);
        GapDetected gap = gap(Instant.parse("2026-09-23T00:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));

        job.onGapDetected(gap);

        assertThat(job.queuedGaps(MarketType.SPOT)).containsExactly(gap);
        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.at())
                .isEqualTo(NOW));
        assertThat(job.run(MarketType.SPOT)).isEqualTo(Outcome.COMPLETED);
        assertThat(job.queuedGaps(MarketType.SPOT)).isEmpty();
        assertThat(sql.sql("select count(*) from ohlcv where timeframe = '1h' and open_time between ? and ?")
                        .params(
                                Timestamp.from(Instant.parse("2026-09-23T00:00:00Z")),
                                Timestamp.from(Instant.parse("2026-09-23T05:00:00Z")))
                        .query(Long.class)
                        .single())
                .isEqualTo(6);
        assertThat(exchange.requests().getFirst().getQuery()).contains("endTime=");
    }

    /** Stopped by the weight share inside a gap: what is left stays queued, and the run continues next minute. */
    @Test
    void NSF03_aGapStoppedAtTheWeightShare_staysQueuedShortened() {
        exchangeKlines.usedWeight(3000);
        CandleBackfillJob job = job(true);
        job.onGapDetected(gap(Instant.parse("2026-09-01T00:00:00Z"), Instant.parse("2026-09-23T00:00:00Z")));

        assertThat(job.run(MarketType.SPOT)).isEqualTo(Outcome.CONTINUATION_SCHEDULED);

        assertThat(job.queuedGaps(MarketType.SPOT)).singleElement().satisfies(rest -> {
            assertThat(rest.from())
                    .isEqualTo(Instant.parse("2026-09-01T00:00:00Z").plus(Duration.ofHours(50)));
            assertThat(rest.to()).isEqualTo(Instant.parse("2026-09-23T00:00:00Z"));
        });
        assertThat(scheduled).extracting(Scheduled::at).last().isEqualTo(Instant.parse("2026-09-24T10:08:00Z"));
    }

    /** Refused by the exchange: the gap is kept whole and the run continues at retryAt. */
    @Test
    void NSF03_aRefusedGap_isKept() {
        exchange.on(KLINES, Answer.status(429).withHeader("Retry-After", "30"));
        CandleBackfillJob job = job(true);
        GapDetected gap = gap(Instant.parse("2026-09-23T00:00:00Z"), Instant.parse("2026-09-23T05:00:00Z"));
        job.onGapDetected(gap);

        assertThat(job.run(MarketType.SPOT)).isEqualTo(Outcome.CONTINUATION_SCHEDULED);

        assertThat(job.queuedGaps(MarketType.SPOT)).containsExactly(gap);
        assertThat(scheduled).extracting(Scheduled::at).last().isEqualTo(NOW.plusSeconds(30));
    }

    /**
     * A-33: a hole left inside a series before a restart — its gap was only in the memory of the process that
     * stopped — is found by the next process's start-up scan and filled.
     */
    @Test
    void A33_aHoleLeftBeforeARestart_isFoundAndFilledAfterIt() {
        job(true).run(MarketType.SPOT);
        long complete = storedRows();
        sql.sql("delete from ohlcv where timeframe = '1h' and open_time between ? and ?")
                .params(
                        Timestamp.from(Instant.parse("2026-09-23T03:00:00Z")),
                        Timestamp.from(Instant.parse("2026-09-23T07:00:00Z")))
                .update();
        CandleBackfillJob restarted = job(true);

        restarted.start();

        assertThat(restarted.queuedGaps(MarketType.SPOT)).singleElement().satisfies(gap -> {
            assertThat(gap.timeframe()).isEqualTo("1h");
            assertThat(gap.from()).isEqualTo(Instant.parse("2026-09-23T03:00:00Z"));
            assertThat(gap.to()).isEqualTo(Instant.parse("2026-09-23T07:00:00Z"));
        });
        assertThat(scheduled).extracting(Scheduled::at).contains(NOW);
        assertThat(restarted.run(MarketType.SPOT)).isEqualTo(Outcome.COMPLETED);
        assertThat(storedRows()).isEqualTo(complete);
        assertThat(restarted.queuedGaps(MarketType.SPOT)).isEmpty();
    }

    /** A-33: after a clean shutdown nothing is queued; a failing scan is contained. */
    @Test
    void A33_aCleanStart_queuesNothing_andAFailingScanIsContained() {
        job(true).run(MarketType.SPOT);

        assertThat(job(true).scanForStoredGaps()).isZero();
        assertThat(new CandleBackfillJob(null, droppedGaps, recordingScheduler(), properties(true), clock)
                        .scanForStoredGaps())
                .isZero();
    }

    /** A connection back after a loss: that market is brought up to date at once. */
    @Test
    void NSF03_aReconnectedStream_triggersThatMarketsBackfill() {
        job(true).onStreamReconnected(new MarketStreamReconnected(MarketType.FUTURES));

        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.at())
                .isEqualTo(NOW));
    }

    /** A pair an administrator turned on: that market is brought up to date shortly, not at the next hour. */
    @Test
    void UC45_aPairTurnedOn_triggersThatMarketsBackfill_unlessDisabled() {
        PairMarketEnabled enabled = new PairMarketEnabled(UUID.randomUUID(), "TRXUSDT", MarketType.SPOT);
        job(false).onPairMarketEnabled(enabled);
        assertThat(scheduled).isEmpty();

        job(true).onPairMarketEnabled(enabled);

        assertThat(scheduled).singleElement().satisfies(task -> assertThat(task.at())
                .isEqualTo(NOW.plus(CandleBackfillJob.ENABLE_SETTLE)));
    }

    /**
     * A pair an administrator added: each market the exchange trades it on is brought up to date as for a pair turned
     * on, and no other; nothing when the backfill is disabled (D-168).
     */
    @Test
    void UC45_aPairAdded_backfillsTheMarketsTheExchangeTradesItOn_unlessDisabled() {
        job(false)
                .onPairRegistered(
                        new PairRegistered(UUID.randomUUID(), "TRXUSDT", Set.of(MarketType.SPOT, MarketType.FUTURES)));
        assertThat(scheduled).isEmpty();

        job(true)
                .onPairRegistered(
                        new PairRegistered(UUID.randomUUID(), "TRXUSDT", Set.of(MarketType.SPOT, MarketType.FUTURES)));
        assertThat(scheduled).hasSize(2).allSatisfy(task -> assertThat(task.at())
                .isEqualTo(NOW.plus(CandleBackfillJob.ENABLE_SETTLE)));

        scheduled.clear();
        job(true).onPairRegistered(new PairRegistered(UUID.randomUUID(), "SHIBUSDT", Set.of(MarketType.SPOT)));
        assertThat(scheduled).as("Spot only").hasSize(1);

        scheduled.clear();
        job(true).onPairRegistered(new PairRegistered(UUID.randomUUID(), "XYZUSDT", Set.of()));
        assertThat(scheduled).as("traded nowhere").isEmpty();
    }

    /** Inside a transaction: the backfill of an added pair is scheduled once it commits, never when it rolls back. */
    @Test
    void UC45_aPairAdded_waitsForTheCommit_andARollbackSchedulesNothing() {
        PairRegistered added = new PairRegistered(UUID.randomUUID(), "TRXUSDT", Set.of(MarketType.SPOT));
        CandleBackfillJob job = job(true);

        TransactionSynchronizationManager.initSynchronization();
        try {
            job.onPairRegistered(added);
            assertThat(scheduled).isEmpty();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(scheduled).as("rolled back").isEmpty();

        TransactionSynchronizationManager.initSynchronization();
        try {
            job.onPairRegistered(added);
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(scheduled).as("committed").hasSize(1);
    }

    /**
     * Pairs turned on one after the other leave one run pending per market: each newer request replaces the one before,
     * which never started.
     */
    @Test
    void UC45_pairsTurnedOnTogether_leaveOnePendingRunPerMarket() {
        CandleBackfillJob job = job(true);

        for (String symbol : List.of("AEROUSDT", "APEUSDT", "APTUSDT", "ARUSDT", "AXSUSDT")) {
            job.onPairMarketEnabled(new PairMarketEnabled(UUID.randomUUID(), symbol, MarketType.SPOT));
        }

        assertThat(scheduled).hasSize(5);
        assertThat(cancelled).as("all but the last replaced").hasSize(4);
        assertThat(scheduled.getLast().at()).isEqualTo(NOW.plus(CandleBackfillJob.ENABLE_SETTLE));
    }

    /** Disabled, the stream's signals are ignored. */
    @Test
    void NSF03_aDisabledJob_ignoresGapsAndReconnections() {
        CandleBackfillJob job = job(false);

        job.onGapDetected(gap(NOW, NOW));
        job.onStreamReconnected(new MarketStreamReconnected(MarketType.SPOT));

        assertThat(scheduled).isEmpty();
        assertThat(job.queuedGaps(MarketType.SPOT)).isEmpty();
    }

    private static CandleBackfillService completingBackfill() {
        CandleBackfillService backfill = mock(CandleBackfillService.class);
        when(backfill.backfill(MarketType.SPOT))
                .thenReturn(new BackfillRun(MarketType.SPOT, 0, 0, Optional.empty(), List.of()));
        return backfill;
    }

    private CandleBackfillJob jobOver(CandleBackfillService backfill) {
        return new CandleBackfillJob(backfill, droppedGaps, recordingScheduler(), properties(true), clock);
    }

    private long storedRows() {
        return sql.sql("select count(*) from ohlcv").query(Long.class).single();
    }

    private GapDetected gap(Instant from, Instant to) {
        UUID pair = sql.sql("select pair_id from crypto_pair where symbol = 'BTCUSDT'")
                .query(UUID.class)
                .single();
        return new GapDetected(pair, "BTCUSDT", MarketType.SPOT, "1h", from, to);
    }

    private CandleBackfillJob job(boolean enabled) {
        CandleBackfillProperties properties = properties(enabled);
        return new CandleBackfillJob(
                new CandleBackfillServiceImpl(client, pairs, candles, properties, transactions, clock),
                droppedGaps,
                recordingScheduler(),
                properties,
                clock);
    }

    private static CandleBackfillProperties properties(boolean enabled) {
        return new CandleBackfillProperties(
                enabled,
                "0 1 * * * *",
                ZoneOffset.UTC,
                50,
                new CandleBackfillProperties.Depth(
                        Duration.ofDays(1), Duration.ofDays(2), Duration.ofDays(5), Duration.ofDays(10)),
                new CandleBackfillProperties.PageSize(50, 20),
                Duration.ofDays(7));
    }

    private record Scheduled(Runnable task, Instant at, Trigger trigger) {}

    private TaskScheduler recordingScheduler() {
        return (TaskScheduler) Proxy.newProxyInstance(
                TaskScheduler.class.getClassLoader(), new Class<?>[] {TaskScheduler.class}, (proxy, method, args) -> {
                    if (method.getName().equals("schedule") && args[1] instanceof Instant at) {
                        scheduled.add(new Scheduled((Runnable) args[0], at, null));
                        return future();
                    }
                    if (method.getName().equals("schedule") && args[1] instanceof Trigger trigger) {
                        scheduled.add(new Scheduled((Runnable) args[0], null, trigger));
                        return future();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private ScheduledFuture<?> future() {
        return (ScheduledFuture<?>) Proxy.newProxyInstance(
                ScheduledFuture.class.getClassLoader(),
                new Class<?>[] {ScheduledFuture.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("cancel")) {
                        cancelled.add(true);
                        return true;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private void tradingPair() {
        OffsetDateTime at = NOW.atOffset(ZoneOffset.UTC);
        UUID btc = UUID.randomUUID();
        UUID usdt = UUID.randomUUID();
        for (Object[] coin : new Object[][] {{btc, "BTC"}, {usdt, "USDT"}}) {
            sql.sql("insert into coin (coin_id, symbol, coin_name, created_at, updated_at) values (?, ?, ?, ?, ?)")
                    .params(coin[0], coin[1], coin[1], at, at)
                    .update();
        }
        sql.sql("""
                        insert into crypto_pair (pair_id, base_coin_id, quote_coin_id, symbol, pair_status,
                                                 spot_exchange_status, created_at, updated_at)
                        values (?, ?, ?, 'BTCUSDT', 'INACTIVE', 'TRADING', ?, ?)""").params(UUID.randomUUID(), btc, usdt, at, at).update();
    }

    private BinanceRestClient clientFor(URI base, int failureThreshold) {
        return new BinanceRestClient(
                new BinanceClientProperties(
                        new BinanceClientProperties.Venue(base, 6000),
                        new BinanceClientProperties.Venue(base, 2400),
                        Duration.ofMillis(500),
                        Duration.ofSeconds(2),
                        80,
                        Duration.ofMinutes(2),
                        new BinanceClientProperties.Retry(
                                0, Duration.ofMillis(1), 1.0, Duration.ofMillis(1), Duration.ZERO),
                        new BinanceClientProperties.CircuitBreaker(failureThreshold, Duration.ofSeconds(30))),
                clock,
                JsonMapper.builder().build(),
                new InMemoryBinanceBans());
    }
}

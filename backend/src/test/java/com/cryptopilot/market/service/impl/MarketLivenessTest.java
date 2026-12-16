package com.cryptopilot.market.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.market.config.MarketHealthProperties;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.support.MutableTestClock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The stream's signals of a market's health (D-159): the latest live data, and the start of the unbroken run, which a
 * silence of {@code reconnectingAfter} (10 s) restarts.
 *
 * <p>Rule: NSF-03; D-159, D-166.
 */
class MarketLivenessTest {

    private static final Instant START = Instant.parse("2026-11-19T08:00:00Z");

    private final MutableTestClock clock = new MutableTestClock(START);

    private final MarketLiveness liveness = new MarketLiveness(
            new MarketHealthProperties(true, Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(15)),
            clock);

    @Test
    void D159_beforeAnyMessage_bothSignalsReadTheStart() {
        assertThat(liveness.lastLiveAt(MarketType.SPOT)).isEqualTo(START);
        assertThat(liveness.liveSince(MarketType.FUTURES)).isEqualTo(START);
    }

    @Test
    void D159_aRun_goesOnThroughShortSilences_andRestartsAfterABreak() {
        liveness.record(MarketType.FUTURES, START.plusSeconds(5));
        liveness.record(MarketType.FUTURES, START.plusSeconds(14));
        assertThat(liveness.liveSince(MarketType.FUTURES)).isEqualTo(START);
        assertThat(liveness.lastLiveAt(MarketType.FUTURES)).isEqualTo(START.plusSeconds(14));

        liveness.record(MarketType.FUTURES, START.plusSeconds(24));
        assertThat(liveness.liveSince(MarketType.FUTURES))
                .as("10 s apart: a break")
                .isEqualTo(START.plusSeconds(24));

        liveness.record(MarketType.FUTURES, START.plusSeconds(20));
        assertThat(liveness.lastLiveAt(MarketType.FUTURES))
                .as("never moves back")
                .isEqualTo(START.plusSeconds(24));
        assertThat(liveness.lastLiveAt(MarketType.SPOT))
                .as("the other market untouched")
                .isEqualTo(START);
    }

    /**
     * E5: one connection of three silent leaves the market live, its pairs paused once silent pause-after (30 s); the
     * pairs of the connections that deliver are not.
     */
    @Test
    void D159_oneSilentConnectionOfThree_leavesTheMarketLive_andPausesItsPairs() {
        liveness.connections(
                MarketType.SPOT,
                Map.of("SPOT-0", List.of("BTCUSDT"), "SPOT-1", List.of("ETHUSDT"), "SPOT-2", List.of("BNBUSDT")));
        clock.advance(Duration.ofSeconds(40));
        liveness.record(MarketType.SPOT, "SPOT-0", clock.instant());
        liveness.record(MarketType.SPOT, "SPOT-1", clock.instant());

        assertThat(liveness.lastLiveAt(MarketType.SPOT)).isEqualTo(clock.instant());
        assertThat(liveness.silentSymbols(MarketType.SPOT)).containsExactly("BNBUSDT");
        clock.advance(Duration.ofSeconds(5));
        liveness.record(MarketType.SPOT, "SPOT-2", clock.instant());
        assertThat(liveness.silentSymbols(MarketType.SPOT)).isEmpty();
    }

    /**
     * E5: more than pause-ratio (half) of the pairs silent reads as the market silent since the pairs that make the
     * majority were last live, so the monitor pauses it; the share counts pairs, not connections.
     */
    @Test
    void D159_moreThanHalfOfThePairsSilent_readsAsTheMarketSilent() {
        liveness.connections(
                MarketType.FUTURES,
                Map.of("FUTURES-0", List.of("BTCUSDT", "ETHUSDT", "BNBUSDT"), "FUTURES-1", List.of("SOLUSDT")));
        liveness.record(MarketType.FUTURES, "FUTURES-0", START.plusSeconds(5));
        clock.advance(Duration.ofSeconds(40));
        liveness.record(MarketType.FUTURES, "FUTURES-1", clock.instant());

        assertThat(liveness.lastLiveAt(MarketType.FUTURES))
                .as("three of four pairs silent since 5 s")
                .isEqualTo(START.plusSeconds(5));
        assertThat(liveness.silentSymbols(MarketType.FUTURES))
                .containsExactlyInAnyOrder("BTCUSDT", "ETHUSDT", "BNBUSDT");

        liveness.connections(MarketType.SPOT, Map.of("SPOT-0", List.of("BTCUSDT"), "SPOT-1", List.of("ETHUSDT")));
        clock.advance(Duration.ofSeconds(40));
        liveness.record(MarketType.SPOT, "SPOT-1", clock.instant());
        assertThat(liveness.lastLiveAt(MarketType.SPOT))
                .as("one of two is not more than half")
                .isEqualTo(clock.instant());
    }

    /**
     * NSF-03: a connection kept open through a change of the pairs keeps what it has delivered, so a silent one stays
     * silent; a new one, or one whose pairs changed, starts as if it had just delivered.
     */
    @Test
    void D159_aConnectionKeptThroughAChange_keepsItsSilence() {
        liveness.connections(MarketType.SPOT, Map.of("SPOT-0", List.of("BTCUSDT")));
        clock.advance(Duration.ofSeconds(40));
        assertThat(liveness.silentSymbols(MarketType.SPOT)).containsExactly("BTCUSDT");

        liveness.connections(MarketType.SPOT, Map.of("SPOT-0", List.of("BTCUSDT"), "SPOT-1", List.of("ETHUSDT")));
        assertThat(liveness.silentSymbols(MarketType.SPOT))
                .as("kept, still silent")
                .containsExactly("BTCUSDT");

        liveness.connections(
                MarketType.SPOT, Map.of("SPOT-0", List.of("BTCUSDT", "SOLUSDT"), "SPOT-1", List.of("ETHUSDT")));
        assertThat(liveness.silentSymbols(MarketType.SPOT))
                .as("its pairs changed: a new connection")
                .isEmpty();
    }

    /**
     * E5: after a break the market's run restarts once enough pairs deliver again, from when the last of them that
     * makes the share came back; a message of no registered connection (the public book streams) counts for none.
     */
    @Test
    void D159_theRunOfAMarket_restartsWhenEnoughOfItsPairsDeliverAgain() {
        liveness.connections(MarketType.SPOT, Map.of("SPOT-0", List.of("BTCUSDT"), "SPOT-1", List.of("ETHUSDT")));
        clock.advance(Duration.ofSeconds(60));
        liveness.record(MarketType.SPOT, null, clock.instant());
        assertThat(liveness.lastLiveAt(MarketType.SPOT)).isEqualTo(START);

        liveness.record(MarketType.SPOT, "SPOT-0", clock.instant());
        clock.advance(Duration.ofSeconds(3));
        liveness.record(MarketType.SPOT, "SPOT-0", clock.instant());
        liveness.record(MarketType.SPOT, "SPOT-1", clock.instant());

        assertThat(liveness.lastLiveAt(MarketType.SPOT)).isEqualTo(clock.instant());
        assertThat(liveness.liveSince(MarketType.SPOT)).isEqualTo(START.plusSeconds(60));
    }

    /**
     * A connection of a thinly traded pair that the exchange still pings is open, not lost: its pairs are not named
     * silent. A ping counts for that connection only, never for the market's own signals.
     */
    @Test
    void D166_aPingedConnectionWithoutData_isNotSilent_butThePingIsNotMarketData() {
        liveness.connections(MarketType.SPOT, Map.of("SPOT-0", List.of("BTCUSDT"), "SPOT-1", List.of("XIAOMIBUSDT")));
        clock.advance(Duration.ofSeconds(20));
        liveness.heard(MarketType.SPOT, "SPOT-1", clock.instant());
        liveness.record(MarketType.SPOT, "SPOT-0", clock.instant());
        clock.advance(Duration.ofSeconds(20));
        liveness.heard(MarketType.SPOT, "SPOT-1", clock.instant());
        liveness.record(MarketType.SPOT, "SPOT-0", clock.instant());

        assertThat(liveness.silentSymbols(MarketType.SPOT))
                .as("40 s without data, pinged 0 s ago")
                .isEmpty();

        clock.advance(Duration.ofSeconds(30));
        liveness.record(MarketType.SPOT, "SPOT-0", clock.instant());
        assertThat(liveness.silentSymbols(MarketType.SPOT))
                .as("no ping and no data for pause-after: lost")
                .containsExactly("XIAOMIBUSDT");
    }

    @Test
    void D166_pingsAlone_neverKeepTheMarketLive() {
        liveness.connections(MarketType.FUTURES, Map.of("FUTURES-0", List.of("BTCUSDT")));
        clock.advance(Duration.ofSeconds(40));
        liveness.heard(MarketType.FUTURES, "FUTURES-0", clock.instant());
        liveness.heard(MarketType.FUTURES, null, clock.instant());
        liveness.heard(MarketType.FUTURES, "UNKNOWN", clock.instant());

        assertThat(liveness.silentSymbols(MarketType.FUTURES)).isEmpty();
        assertThat(liveness.lastLiveAt(MarketType.FUTURES))
                .as("a feed that answers pings but sends no data is still paused")
                .isEqualTo(START);
        assertThat(liveness.liveSince(MarketType.FUTURES)).isEqualTo(START);
    }
}

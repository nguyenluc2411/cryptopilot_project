package com.cryptopilot.community.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.community.dto.response.SharedPlanOutcomeResponse;
import com.cryptopilot.community.model.enums.PostSentiment;
import com.cryptopilot.community.model.enums.SharedPlanState;
import com.cryptopilot.community.model.enums.SharedWhen;
import com.cryptopilot.journal.PlanOutcome;
import com.cryptopilot.trading.model.enums.CloseReason;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.PlanStatus;
import com.cryptopilot.trading.model.enums.PositionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Where a shared plan stands and when it was shared, from the plan's status and its journal record (D-165 (3)).
 *
 * <p>Rule: BR-42; D-165.
 */
class SharedPlansTest {

    private static final Instant FILLED = Instant.parse("2026-12-10T10:00:00Z");
    private static final Instant CLOSED = Instant.parse("2026-12-10T12:00:00Z");

    @ParameterizedTest
    @CsvSource({
        "DRAFT, WAITING",
        "ACTIVE, WAITING",
        "EXECUTED, OPEN",
        "CANCELLED, CANCELLED",
        "EXPIRED, EXPIRED",
        "INVALIDATED, INVALIDATED"
    })
    void D165_withoutAJournalRecord_thePlansStatusDecides(PlanStatus status, SharedPlanState expected) {
        SharedPlanOutcomeResponse outcome = SharedPlans.outcome(status, null, FILLED);

        assertThat(outcome.state()).isEqualTo(expected);
        assertThat(outcome.sharedWhen()).isEqualTo(SharedWhen.BEFORE_FILL);
        assertThat(outcome.closeReason()).isNull();
        assertThat(outcome.realizedR()).isNull();
        assertThat(outcome.filledAt()).isNull();
    }

    @Test
    void D165_anOpenTrade_isOpen_withoutAResult_andShowsItsFlags() {
        PlanOutcome open =
                new PlanOutcome(UUID.randomUUID(), PositionStatus.OPEN, null, FILLED, null, null, true, 0, false);

        SharedPlanOutcomeResponse outcome = SharedPlans.outcome(PlanStatus.EXECUTED, open, FILLED.plusSeconds(60));

        assertThat(outcome.state()).isEqualTo(SharedPlanState.OPEN);
        assertThat(outcome.realizedR()).isNull();
        assertThat(outcome.stopWidened()).isTrue();
        assertThat(outcome.levelsChanged()).isFalse();
        assertThat(outcome.sharedWhen()).isEqualTo(SharedWhen.WHILE_OPEN);
        assertThat(outcome.filledAt()).isEqualTo(FILLED);
        assertThat(outcome.closedAt()).isNull();
    }

    @Test
    void D165_aClosedTrade_showsItsReason_andItsRInTwoDecimals() {
        PlanOutcome closed = new PlanOutcome(
                UUID.randomUUID(),
                PositionStatus.CLOSED,
                CloseReason.TAKE_PROFIT,
                FILLED,
                CLOSED,
                new BigDecimal("2.10500000"),
                false,
                1,
                false);

        SharedPlanOutcomeResponse outcome = SharedPlans.outcome(PlanStatus.EXECUTED, closed, FILLED.minusSeconds(1));

        assertThat(outcome.state()).isEqualTo(SharedPlanState.CLOSED);
        assertThat(outcome.closeReason()).isEqualTo(CloseReason.TAKE_PROFIT);
        assertThat(outcome.realizedR()).isEqualByComparingTo("2.11").hasScaleOf(2);
        assertThat(outcome.levelsChanged()).isTrue();
        assertThat(outcome.sharedWhen()).isEqualTo(SharedWhen.BEFORE_FILL);
        assertThat(outcome.closedAt()).isEqualTo(CLOSED);
    }

    @Test
    void D165_aClosedTradeWithoutAPlannedRisk_hasNoR() {
        PlanOutcome closed = new PlanOutcome(
                UUID.randomUUID(), PositionStatus.CLOSED, CloseReason.MANUAL, FILLED, CLOSED, null, false, 0, false);

        assertThat(SharedPlans.outcome(PlanStatus.EXECUTED, closed, CLOSED).realizedR())
                .isNull();
    }

    @Test
    void D165_sharedWhen_isBeforeTheFill_untilTheFillItself() {
        assertThat(SharedPlans.sharedWhen(FILLED.minusNanos(1), FILLED, CLOSED)).isEqualTo(SharedWhen.BEFORE_FILL);
        assertThat(SharedPlans.sharedWhen(FILLED, FILLED, CLOSED)).isEqualTo(SharedWhen.WHILE_OPEN);
        assertThat(SharedPlans.sharedWhen(FILLED, null, null)).isEqualTo(SharedWhen.BEFORE_FILL);
        assertThat(SharedPlans.sharedWhen(null, FILLED, CLOSED)).isEqualTo(SharedWhen.BEFORE_FILL);
    }

    @Test
    void D165_sharedWhen_isAfterTheClose_fromTheExitOn() {
        assertThat(SharedPlans.sharedWhen(CLOSED.minusNanos(1), FILLED, CLOSED)).isEqualTo(SharedWhen.WHILE_OPEN);
        assertThat(SharedPlans.sharedWhen(CLOSED, FILLED, CLOSED)).isEqualTo(SharedWhen.AFTER_CLOSE);
        assertThat(SharedPlans.sharedWhen(CLOSED.plusSeconds(60), FILLED, null)).isEqualTo(SharedWhen.WHILE_OPEN);
    }

    @Test
    void D165_aSharingPost_leansAsItsPlan() {
        assertThat(SharedPlans.sentimentOf(Direction.LONG)).isEqualTo(PostSentiment.BULLISH);
        assertThat(SharedPlans.sentimentOf(Direction.SHORT)).isEqualTo(PostSentiment.BEARISH);
    }
}

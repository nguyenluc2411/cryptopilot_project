package com.cryptopilot.journal;

import com.cryptopilot.trading.model.enums.CloseReason;
import com.cryptopilot.trading.model.enums.PositionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * How the trade a plan opened went, as the journal records it now: a community post that shares the plan shows it
 * (D-165 (3)). It is read each time, never copied, so a later funding correction or an exclusion from the statistics
 * shows at once. No amount is given, only the result in R.
 *
 * <p>Rule: BR-38, BR-42; D-165 (3).
 *
 * <p>Reference: Tharp, V. K. (2006). <i>Trade Your Way to Financial Freedom</i> (2nd ed.). McGraw-Hill (R-multiple).
 *
 * @param planId the plan
 * @param status OPEN or CLOSED
 * @param closeReason how it closed; {@code null} while OPEN
 * @param entryTime when the entry filled
 * @param exitTime when the exit counts; {@code null} while OPEN
 * @param realizedR CLOSED only: the net P/L (BR-38) over the planned risk, as the performance dashboard computes it;
 *     {@code null} while OPEN or without a positive planned risk
 * @param stopWidened whether the stop loss was moved further from the entry than planned
 * @param levelChangeCount how many times the stop loss or take profit was changed while open
 * @param excludedFromStats whether the Trader left the trade out of the statistics
 */
public record PlanOutcome(
        UUID planId,
        PositionStatus status,
        CloseReason closeReason,
        Instant entryTime,
        Instant exitTime,
        BigDecimal realizedR,
        boolean stopWidened,
        int levelChangeCount,
        boolean excludedFromStats) {

    public PlanOutcome {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(status, "status");
    }
}

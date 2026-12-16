package com.cryptopilot.community.dto.response;

import com.cryptopilot.community.model.enums.SharedPlanState;
import com.cryptopilot.community.model.enums.SharedWhen;
import com.cryptopilot.trading.model.enums.CloseReason;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * How a shared plan stands now (D-165 (3)): read from trading and journal on every request, never stored.
 *
 * <p>Rule: BR-42; D-165 (3).
 *
 * @param state WAITING, OPEN, CLOSED, CANCELLED, EXPIRED or INVALIDATED
 * @param closeReason TAKE_PROFIT, STOP_LOSS, MANUAL or LIQUIDATION when CLOSED, otherwise {@code null}
 * @param realizedR the net result in R when CLOSED with a planned risk, two decimals, otherwise {@code null}
 * @param stopWidened whether the stop loss was moved further from the entry than planned
 * @param levelsChanged whether the stop loss or take profit was changed while open
 * @param sharedWhen when the plan was shared compared with its trade
 * @param filledAt when the entry filled, or {@code null}
 * @param closedAt when the position closed, or {@code null}
 */
public record SharedPlanOutcomeResponse(
        SharedPlanState state,
        CloseReason closeReason,
        BigDecimal realizedR,
        boolean stopWidened,
        boolean levelsChanged,
        SharedWhen sharedWhen,
        Instant filledAt,
        Instant closedAt) {}

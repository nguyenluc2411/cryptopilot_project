package com.cryptopilot.journal;

import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The trades a performance review is about: the filters of the SCR-23 dashboard, each optional, with the dashboard's
 * defaults.
 *
 * <p>Rule: D-169 (5); UC-25; BR-41.
 *
 * @param from the first day of exit counted, or {@code null} from the first trade
 * @param to the first day of exit no longer counted, or {@code null} for tomorrow
 * @param market the market, or {@code null} for both
 * @param source the source, or {@code null} for SIMULATED
 * @param pairId the pair, or {@code null}
 * @param strategyId the strategy, or {@code null}
 */
public record PerformanceReviewQuery(
        LocalDate from,
        LocalDate to,
        PerformanceMarket market,
        PerformanceSource source,
        UUID pairId,
        UUID strategyId) {}

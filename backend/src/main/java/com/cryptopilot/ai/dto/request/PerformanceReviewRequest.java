package com.cryptopilot.ai.dto.request;

import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.constraints.Pattern;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;

/**
 * The trades an AI performance review is about, with the filters of SCR-23, and the language it is written in.
 *
 * <p>Rule: D-169 (5); UC-25; BR-41.
 *
 * @param from the first day of exit counted, or {@code null} from the first trade
 * @param to the first day of exit no longer counted, or {@code null} for tomorrow
 * @param market the market, or {@code null} for both
 * @param source the source, or {@code null} for SIMULATED
 * @param pairId the pair, or {@code null}
 * @param strategyId the strategy, or {@code null}
 * @param language {@code vi} or {@code en}; {@code null} for {@code vi}
 */
public record PerformanceReviewRequest(
        @Parameter(description = "First day counted, on exit_time, UTC+7; default the first trade")
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        LocalDate from,

        @Parameter(description = "First day no longer counted, on exit_time, UTC+7; default tomorrow")
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        LocalDate to,

        @Parameter(description = "SPOT, FUTURES or ALL; default ALL")
        PerformanceMarket market,

        @Parameter(description = "SIMULATED (plans), DEMO_ORDER, MANUAL or ALL; default SIMULATED")
        PerformanceSource source,

        @Parameter(description = "Only this pair") UUID pairId,
        @Parameter(description = "Only this strategy") UUID strategyId,

        @Parameter(description = "vi or en; default vi") @Pattern(regexp = "vi|en", message = "MSG01")
        String language) {

    /** The language the review is written in. */
    public String languageOrDefault() {
        return language == null ? "vi" : language;
    }
}

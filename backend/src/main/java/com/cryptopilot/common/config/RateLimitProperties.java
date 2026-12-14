package com.cryptopilot.common.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Request rate limits (ADR-014): how many requests one subject may make in one fixed window.
 *
 * <p>Rule: TECHNICAL_DESIGN 5.3; ADR-014.
 *
 * @param enabled off without a profile, so test contexts are not limited; on in dev and prod
 * @param window the length of one counting window
 * @param login {@code POST /api/v1/auth/login}, per client address
 * @param auth every other public {@code POST /api/v1/auth/**}, per client address
 * @param refresh {@code POST /api/v1/auth/refresh}, per client address: one for each page load of a signed-in browser,
 *     and several users may share the address
 * @param api every authenticated request under {@code /api/v1/}, per account, except placing a paper order; a page load
 *     of the web client costs about ten, and all the tabs of the account share the count
 * @param paperOrders {@code POST /api/v1/paper/orders}, per account, in its own window; Binance allows 50 new orders
 *     in 10 seconds, and the paper exchange follows it. Cancels and reads are not counted, as on Binance
 * @param paperOrdersWindow the length of the window of {@code paperOrders}
 * @param guest every request under {@code /api/v1/} without an account (the public market data and forum reads,
 *     D-99), per client address; never below {@code api} because the Guests behind one address share it
 * @param chartCandles {@code GET /api/v1/market/{market}/{symbol}/chart-candles}, per client address, signed in or
 *     not, instead of {@code api} or {@code guest}: a page the cache does not hold costs the exchange weight the
 *     backfill and the alert replay share (TR-35)
 * @param latencySamples {@code POST /api/v1/analysis/latency-samples}, per account, instead of {@code api}: a client
 *     reports a batch now and then, so the limit only stops a client that floods the report (TR-36)
 */
@Validated
@ConfigurationProperties("cryptopilot.web.rate-limit")
public record RateLimitProperties(
        @DefaultValue("false") boolean enabled,
        @NotNull @DefaultValue("1m") Duration window,
        @Min(1) @DefaultValue("10") int login,
        @Min(1) @DefaultValue("20") int auth,
        @Min(1) @DefaultValue("120") int refresh,
        @Min(1) @DefaultValue("600") int api,
        @Min(1) @DefaultValue("50") int paperOrders,
        @NotNull @DefaultValue("10s") Duration paperOrdersWindow,
        @Min(1) @DefaultValue("600") int guest,
        @Min(1) @DefaultValue("60") int chartCandles,
        @Min(1) @DefaultValue("12") int latencySamples) {

    public RateLimitProperties {
        if (window != null && window.toSeconds() < 1) {
            throw new IllegalArgumentException("the rate-limit window is at least one second: " + window);
        }
        if (paperOrdersWindow != null && paperOrdersWindow.toSeconds() < 1) {
            throw new IllegalArgumentException(
                    "the paper order rate-limit window is at least one second: " + paperOrdersWindow);
        }
    }
}

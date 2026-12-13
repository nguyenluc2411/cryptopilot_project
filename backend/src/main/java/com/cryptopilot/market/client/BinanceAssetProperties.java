package com.cryptopilot.market.client;

import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Where Binance's asset list is, under {@code cryptopilot.market.binance-assets}: the names and logos of every asset
 * the exchange lists, read before CoinPaprika's, which fills in what it lacks (D-167). Reference data only, public, no
 * key and no account (BR-09); an outage leaves the coins as they are.
 *
 * <p>{@code enabled} is off in the base configuration and on in the {@code dev} and {@code prod} profiles, so a test
 * context never calls the real exchange. It takes effect together with CoinPaprika's switch, which runs the job.
 *
 * @param enabled whether the list is read at all
 * @param baseUrl the site root, e.g. {@code https://www.binance.com}
 * @param connectTimeout how long to wait for a connection
 * @param readTimeout how long the whole call may take, body included (about a megabyte)
 */
@Validated
@ConfigurationProperties("cryptopilot.market.binance-assets")
public record BinanceAssetProperties(
        @DefaultValue("false") boolean enabled,

        @NotNull @DefaultValue("https://www.binance.com") URI baseUrl,

        @NotNull @DefaultValue("5s") Duration connectTimeout,
        @NotNull @DefaultValue("60s") Duration readTimeout) {}

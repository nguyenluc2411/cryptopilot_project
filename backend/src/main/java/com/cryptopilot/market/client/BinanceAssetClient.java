package com.cryptopilot.market.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads Binance's public asset list: the code, display name and logo of every asset the exchange lists, in one GET of
 * about a megabyte. It names every coin the exchange's symbols use, the tokenised stocks among them, which CoinPaprika
 * may not list or may list under another ticker (D-167).
 *
 * <p>The list is the one the exchange's own site reads; it is public and needs no key or account (BR-09), but it is not
 * part of the documented market data API, so its shape may change: anything unreadable fails the call, and the coins
 * are then described by CoinPaprika alone. The call is bounded as a whole, body included; no retry here, the next run
 * reads again. Its failures are logged by the job, not written to the system log as an outage of Binance's market
 * data, which this list is not part of.
 *
 * <p>Reference: Nygard, M. T. (2018). <i>Release It!</i> (2nd ed.). Pragmatic Bookshelf ("Timeouts").
 */
public class BinanceAssetClient implements AutoCloseable {

    /** The asset list, under the site root. */
    static final String PATH = "/bapi/asset/v2/public/asset/asset/get-all-asset";

    /** The longest logo address kept; longer ones are left out, as the coin's column could not hold them. */
    static final int MAX_LOGO_LENGTH = 500;

    private final BinanceAssetProperties properties;
    private final JsonMapper json;
    private final HttpClient http;

    public BinanceAssetClient(BinanceAssetProperties properties, JsonMapper json) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.json = Objects.requireNonNull(json, "json must not be null");
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /**
     * Every asset of the list with a code; its name and logo when it gives them, a logo only as an https address.
     *
     * @throws BinanceAssetException when the list could not be read
     */
    public List<BinanceAsset> assets() {
        JsonNode root;
        try {
            root = json.readTree(get());
        } catch (JacksonException e) {
            throw new BinanceAssetException("Binance's asset list could not be read: " + e.getMessage(), e);
        }
        JsonNode data = root == null ? null : root.get("data");
        if (data == null || !data.isArray()) {
            throw new BinanceAssetException("Binance answered something that is not an asset list", null);
        }
        List<BinanceAsset> assets = new ArrayList<>();
        for (JsonNode node : data) {
            String code = text(node, "assetCode");
            if (code == null) {
                continue;
            }
            String logo = text(node, "logoUrl");
            if (logo == null || !logo.startsWith("https://") || logo.length() > MAX_LOGO_LENGTH) {
                logo = null;
            }
            assets.add(new BinanceAsset(code.toUpperCase(Locale.ROOT), text(node, "assetName"), logo));
        }
        return assets;
    }

    private byte[] get() {
        String base = properties.baseUrl().toString().replaceAll("/+$", "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + PATH))
                .timeout(properties.readTimeout())
                .header("Accept", "application/json")
                .GET()
                .build();
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        HttpResponse<byte[]> response;
        try {
            response = call.get(properties.readTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new BinanceAssetException(
                    "Binance did not send its asset list within " + properties.readTimeout(), e);
        } catch (ExecutionException e) {
            throw new BinanceAssetException("Binance did not answer: " + e.getCause(), e.getCause());
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new BinanceAssetException("interrupted while waiting for Binance's asset list", e);
        }
        if (response.statusCode() != 200) {
            throw new BinanceAssetException(
                    "Binance answered HTTP " + response.statusCode() + " for its asset list", null);
        }
        return response.body();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            return null;
        }
        String text = value.asString().strip();
        return text.isEmpty() ? null : text;
    }

    @Override
    public void close() {
        http.close();
    }
}

package com.cryptopilot.market.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The client against a stand-in for Binance's asset list on the loopback address: the assets it keeps, the logos it
 * drops, and every failure turned into a {@link BinanceAssetException}.
 *
 * <p>Rule: SRS 3.1.5; D-167.
 */
class BinanceAssetClientTest {

    private static final String LIST = """
            {"code": "000000", "message": null, "success": true, "data": [
              {"assetCode": "BTC", "assetName": "Bitcoin",
               "logoUrl": "https://bin.bnbstatic.com/image/btc.png", "delisted": false},
              {"assetCode": "xiaomib", "assetName": " Xiaomi Corp (bStocks) - HK 01810 ",
               "logoUrl": "https://bin.bnbstatic.com/image/xiaomib.png"},
              {"assetCode": "OLD", "assetName": "", "logoUrl": "http://insecure.example/old.png"},
              {"assetCode": "LONG", "assetName": "Long", "logoUrl": "https://x.example/%s.png"},
              {"assetName": "No code", "logoUrl": "https://x.example/nocode.png"}
            ]}
            """.formatted("a".repeat(500));

    private final AtomicReference<Integer> status = new AtomicReference<>(200);
    private final AtomicReference<String> body = new AtomicReference<>(LIST);
    private final AtomicReference<String> path = new AtomicReference<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            send(exchange, status.get(), body.get());
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void D167_readsEveryAssetWithACode_andKeepsOnlyHttpsLogosTheColumnHolds() {
        try (BinanceAssetClient client = client()) {
            List<BinanceAsset> assets = client.assets();

            assertThat(path.get()).isEqualTo(BinanceAssetClient.PATH);
            assertThat(assets)
                    .containsExactly(
                            new BinanceAsset("BTC", "Bitcoin", "https://bin.bnbstatic.com/image/btc.png"),
                            new BinanceAsset(
                                    "XIAOMIB",
                                    "Xiaomi Corp (bStocks) - HK 01810",
                                    "https://bin.bnbstatic.com/image/xiaomib.png"),
                            new BinanceAsset("OLD", null, null),
                            new BinanceAsset("LONG", "Long", null));
        }
    }

    @Test
    void D167_aRefusal_isAnException() {
        status.set(403);
        try (BinanceAssetClient client = client()) {
            assertThatThrownBy(client::assets)
                    .isInstanceOf(BinanceAssetException.class)
                    .hasMessageContaining("403");
        }
    }

    @Test
    void D167_anAnswerOfAnotherShape_isAnException() {
        body.set("{\"code\":\"000000\",\"data\":{\"assets\":[]}}");
        try (BinanceAssetClient client = client()) {
            assertThatThrownBy(client::assets)
                    .isInstanceOf(BinanceAssetException.class)
                    .hasMessageContaining("not an asset list");
        }
    }

    @Test
    void D167_anUnreadableAnswer_isAnException() {
        body.set("<html>maintenance</html>");
        try (BinanceAssetClient client = client()) {
            assertThatThrownBy(client::assets).isInstanceOf(BinanceAssetException.class);
        }
    }

    @Test
    void D167_noAnswer_isAnException() {
        server.stop(0);
        try (BinanceAssetClient client = client()) {
            assertThatThrownBy(client::assets).isInstanceOf(BinanceAssetException.class);
        }
    }

    private BinanceAssetClient client() {
        URI base = URI.create("http://" + server.getAddress().getHostString() + ":"
                + server.getAddress().getPort() + "/");
        return new BinanceAssetClient(
                new BinanceAssetProperties(true, base, Duration.ofSeconds(1), Duration.ofSeconds(2)),
                JsonMapper.builder().build());
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}

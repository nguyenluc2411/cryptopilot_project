package com.cryptopilot.ai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.ai.AiServiceException;
import com.cryptopilot.ai.NewsSummaryRequest;
import com.cryptopilot.ai.model.AiChatRequest;
import com.cryptopilot.ai.model.PerformanceReviewCall;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The backend's side of the key accounting of UC-50 against a stand-in AI Service: every answer that names its key is
 * reported with its tokens and cost, an answer that names none is not, a listener that fails does not fail the answer,
 * and {@code GET /v1/keys} is read with the secret, every missing figure left {@code null}.
 *
 * <p>Rule: UC-50; ADR-004.
 */
class AiServiceClientKeysTest {

    private static final String SECRET = "s".repeat(48);

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicReference<String> answer = new AtomicReference<>("{}");
    private final AtomicReference<Integer> status = new AtomicReference<>(200);
    private final AtomicReference<String> methodSeen = new AtomicReference<>();
    private final AtomicReference<String> secretSeen = new AtomicReference<>();
    private final AtomicReference<String> bodySeen = new AtomicReference<>();
    private final List<AiCallUsage> reported = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            methodSeen.set(
                    exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            secretSeen.set(exchange.getRequestHeaders().getFirst(AiServiceClient.SECRET_HEADER));
            bodySeen.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            send(exchange, status.get(), answer.get());
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void UC50_aChatAnswerNamingItsKey_isReportedWithItsTokensAndCost() {
        answer.set("""
                {"text":"Quá mua.","model":"anthropic/claude-haiku-5.5","inputTokens":900,"outputTokens":120,
                 "keyId":"openrouter:ZZZZ","cost":0.00123}""");

        client(reported::add).chat(chat());

        assertThat(reported)
                .containsExactly(new AiCallUsage(
                        "openrouter:ZZZZ", "anthropic/claude-haiku-5.5", 900, 120, new BigDecimal("0.00123")));
    }

    @Test
    void UC50_aNewsSummaryAndAReview_areReportedWithTheModelAskedWhenTheAnswerNamesNone() {
        answer.set("""
                {"title":"t","summary":"s","sentiment":"NEUTRAL","inputTokens":210,"outputTokens":40,
                 "keyId":"news:ab12"}""");
        AiServiceClient client = client(reported::add);

        client.summarizeNews(new NewsSummaryRequest("gemini-lite", "p", 0.2, 256, "t", null, "x", null));
        answer.set("{\"vi\":null,\"en\":null,\"inputTokens\":5,\"outputTokens\":6,\"keyId\":\"chat:cd34\"}");
        client.reviewPerformance(new PerformanceReviewCall(
                "gemini-flash",
                "p",
                BigDecimal.ONE,
                512,
                Map.<String, Object>of("TRADES", "42"),
                Duration.ofSeconds(5)));

        assertThat(reported)
                .containsExactly(
                        new AiCallUsage("news:ab12", "gemini-lite", 210, 40, null),
                        new AiCallUsage("chat:cd34", "gemini-flash", 5, 6, null));
    }

    @Test
    void UC50_aNewsSummary_mayLetTheBackupAnswer_onlyWhenAsked_andTheBackupsModelIsCounted() throws Exception {
        NewsSummaryRequest request = new NewsSummaryRequest("gemini-lite", "p", 0.2, 256, "t", null, "x", null);
        answer.set("""
                {"title":"t","summary":"s","sentiment":"NEUTRAL","model":"google/gemini-3.5-flash-lite",
                 "inputTokens":900,"outputTokens":400,"keyId":"news_backup:ZZZZ","cost":0.0004}""");
        AiServiceClient client = client(reported::add);

        client.summarizeNews(request);
        assertThat(json.readTree(bodySeen.get()).has("backup")).isFalse();
        client.summarizeNews(request, false);
        assertThat(json.readTree(bodySeen.get()).has("backup")).isFalse();
        var result = client.summarizeNews(request, true);

        assertThat(json.readTree(bodySeen.get()).path("backup").asBoolean(false))
                .isTrue();
        assertThat(result.model()).isEqualTo("google/gemini-3.5-flash-lite");
        assertThat(reported).hasSize(3).allSatisfy(usage -> {
            assertThat(usage.keyId()).isEqualTo("news_backup:ZZZZ");
            assertThat(usage.model()).isEqualTo("google/gemini-3.5-flash-lite");
            assertThat(usage.outputTokens()).isEqualTo(400);
            assertThat(usage.cost()).isEqualByComparingTo("0.0004");
        });
    }

    @Test
    void UC50_anAnswerOfAnOlderAiServiceWithoutAKey_isNotCounted() {
        answer.set("{\"text\":\"Quá mua.\",\"model\":\"m\",\"inputTokens\":1,\"outputTokens\":2,\"keyId\":\" \"}");

        client(reported::add).chat(chat());

        assertThat(reported).isEmpty();
    }

    @Test
    void UC50_aListenerThatFails_doesNotFailTheAnswer() {
        answer.set("{\"text\":\"Quá mua.\",\"model\":\"m\",\"keyId\":\"chat:cd34\"}");

        String text = client(usage -> {
                    throw new IllegalStateException("database down");
                })
                .chat(chat())
                .text();

        assertThat(text).isEqualTo("Quá mua.");
    }

    @Test
    void UC50_theKeysAreReadWithTheSecret_withTheOpenRouterCredit() {
        answer.set("""
                {"keys":[
                  {"id":"news:ab12","group":"news","last4":"ab12","state":"RATE_LIMITED",
                   "lastUsedAt":"2026-12-18T06:00:00Z","lastErrorAt":"2026-12-18T07:05:00Z","lastError":"429"},
                  {"id":"openrouter:ZZZZ","group":"openrouter","last4":"ZZZZ","state":"OK",
                   "lastUsedAt":null,"lastErrorAt":null,"lastError":null}],
                 "openRouter":{"totalCredits":10,"totalUsage":3.42,"keyLimit":5,"keyLimitRemaining":1.58,
                   "keyLimitReset":null,"keyUsage":3.42,"keyUsageDaily":0.21,"keyUsageMonthly":3.42,
                   "keyExpiresAt":"2027-01-13T00:00:00Z"},
                 "newsBackupModel":"google/gemini-3.5-flash-lite"}""");

        AiServiceKeys keys = client(AiUsageListener.NONE).keys();

        assertThat(methodSeen.get()).isEqualTo("GET /v1/keys");
        assertThat(secretSeen.get()).isEqualTo(SECRET);
        assertThat(keys.keys())
                .containsExactly(
                        new AiServiceKeys.Key(
                                "news:ab12",
                                "news",
                                "ab12",
                                "RATE_LIMITED",
                                Instant.parse("2026-12-18T06:00:00Z"),
                                Instant.parse("2026-12-18T07:05:00Z"),
                                "429"),
                        new AiServiceKeys.Key("openrouter:ZZZZ", "openrouter", "ZZZZ", "OK", null, null, null));
        assertThat(keys.openRouter())
                .isEqualTo(new AiServiceKeys.OpenRouterBalance(
                        new BigDecimal("10"),
                        new BigDecimal("3.42"),
                        new BigDecimal("5"),
                        new BigDecimal("1.58"),
                        null,
                        new BigDecimal("3.42"),
                        new BigDecimal("0.21"),
                        new BigDecimal("3.42"),
                        Instant.parse("2027-01-13T00:00:00Z")));
        assertThat(keys.newsBackupModel()).isEqualTo("google/gemini-3.5-flash-lite");
    }

    @Test
    void UC50_withoutAnOpenRouterKey_thereIsNoCredit_andAMissingFieldHasItsDefault() {
        answer.set("{\"keys\":[{\"id\":\"news:ab12\"}],\"openRouter\":null}");

        AiServiceKeys keys = client(AiUsageListener.NONE).keys();

        assertThat(keys.keys()).containsExactly(new AiServiceKeys.Key("news:ab12", "", "", "UNUSED", null, null, null));
        assertThat(keys.openRouter()).isNull();
        assertThat(keys.newsBackupModel()).isNull();
    }

    @Test
    void UC50_aTimeThatIsNotAnInstant_isLeftOut_andTheRestIsRead() {
        answer.set("{\"keys\":[{\"id\":\"news:ab12\",\"group\":\"news\",\"last4\":\"ab12\",\"state\":\"OK\","
                + "\"lastUsedAt\":\"yesterday\",\"lastErrorAt\":\"2026-12-18T07:05:00Z\",\"lastError\":\"429\"}],"
                + "\"openRouter\":{\"totalCredits\":\"ten\",\"keyExpiresAt\":\"soon\",\"keyUsageDaily\":0.5}}");

        AiServiceKeys keys = client(AiUsageListener.NONE).keys();

        assertThat(keys.keys())
                .containsExactly(new AiServiceKeys.Key(
                        "news:ab12", "news", "ab12", "OK", null, Instant.parse("2026-12-18T07:05:00Z"), "429"));
        assertThat(keys.openRouter().keyExpiresAt()).isNull();
        assertThat(keys.openRouter().totalCredits()).isNull();
        assertThat(keys.openRouter().keyUsageDaily()).isEqualByComparingTo("0.5");
    }

    @Test
    void UC50_theKeysOfAnAiServiceThatFails_orIsNotConfigured_areAnAiServiceException() {
        status.set(503);
        answer.set("{\"code\":\"UNAVAILABLE\",\"retryable\":true}");

        assertThatThrownBy(() -> client(AiUsageListener.NONE).keys())
                .isInstanceOf(AiServiceException.class)
                .hasFieldOrPropertyWithValue("code", "UNAVAILABLE");
        AiServiceClient notConfigured = new AiServiceClient(
                new AiServiceProperties(
                        URI.create("http://localhost:7070"), "", Duration.ofSeconds(1), Duration.ofSeconds(1)),
                json);
        assertThatThrownBy(notConfigured::keys)
                .isInstanceOf(AiServiceException.class)
                .hasFieldOrPropertyWithValue("code", AiServiceException.NOT_CONFIGURED);
    }

    private AiServiceClient client(AiUsageListener listener) {
        AiServiceProperties properties = new AiServiceProperties(
                URI.create("http://localhost:" + server.getAddress().getPort()),
                SECRET,
                Duration.ofSeconds(1),
                Duration.ofSeconds(5));
        return new AiServiceClient(properties, json, listener);
    }

    private static AiChatRequest chat() {
        return new AiChatRequest(
                "gemini-flash", "Explain.", BigDecimal.ONE, 512, List.of(), "RSI?", null, Duration.ofSeconds(5));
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

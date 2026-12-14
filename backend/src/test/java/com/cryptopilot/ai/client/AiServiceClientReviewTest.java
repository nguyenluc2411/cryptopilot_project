package com.cryptopilot.ai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.ai.AiServiceException;
import com.cryptopilot.ai.model.PerformanceReviewAnswer;
import com.cryptopilot.ai.model.PerformanceReviewCall;
import com.cryptopilot.ai.model.ReviewPoint;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AiServiceClientReviewTest {

    private static final String SECRET = "s".repeat(48);

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicReference<String> bodySeen = new AtomicReference<>();
    private final AtomicReference<String> budgetSeen = new AtomicReference<>();
    private final AtomicReference<String> answer = new AtomicReference<>();
    private final AtomicReference<Integer> status = new AtomicReference<>(200);
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/performance/review", exchange -> {
            bodySeen.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            budgetSeen.set(exchange.getRequestHeaders().getFirst(AiServiceClient.BUDGET_HEADER));
            byte[] bytes = answer.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void D169_theCallCarriesTheConfigurationTheLanguageAndTheFigures_andTheReviewIsRead() {
        answer.set("""
                {"summary":"Kỳ vọng âm.","strengths":[],
                 "weaknesses":[{"text":"Nới SL.","evidence":["LESSON_STOP_WIDENED_AMOUNT"]}],
                 "actions":[{"text":"Giữ SL.","evidence":["LESSON_STOP_WIDENED_AMOUNT","EXPECTANCY_R"]}],
                 "model":"google/gemini-test","inputTokens":900,"outputTokens":300}""");

        PerformanceReviewAnswer result;
        try (AiServiceClient client = client()) {
            result = client.reviewPerformance(call());
        }

        assertThat(result.content().summary()).isEqualTo("Kỳ vọng âm.");
        assertThat(result.content().strengths()).isEmpty();
        assertThat(result.content().weaknesses())
                .containsExactly(new ReviewPoint("Nới SL.", List.of("LESSON_STOP_WIDENED_AMOUNT")));
        assertThat(result.content().actions().getFirst().evidence())
                .containsExactly("LESSON_STOP_WIDENED_AMOUNT", "EXPECTANCY_R");
        assertThat(result.model()).isEqualTo("google/gemini-test");
        assertThat(result.inputTokens()).isEqualTo(900);
        assertThat(budgetSeen.get()).isEqualTo("5000");
        JsonNode sent = json.readTree(bodySeen.get());
        assertThat(sent.path("model").asString()).isEqualTo("gemini-test");
        assertThat(sent.path("language").asString()).isEqualTo("en");
        assertThat(sent.path("temperature").asDouble()).isEqualTo(0.3);
        assertThat(sent.path("maxOutputTokens").asInt()).isEqualTo(1500);
        assertThat(sent.path("facts").path("TRADES").asLong()).isEqualTo(24);
        assertThat(sent.path("facts").path("EXPECTANCY_R").asString()).isEqualTo("-0.36");
        assertThat(sent.has("trades")).isFalse();
    }

    @Test
    void D169_anAnswerWithoutASummary_isABadAnswer() {
        answer.set("{\"actions\":[]}");

        try (AiServiceClient client = client()) {
            assertThatThrownBy(() -> client.reviewPerformance(call()))
                    .isInstanceOf(AiServiceException.class)
                    .extracting("code")
                    .isEqualTo(AiServiceException.BAD_ANSWER);
        }
    }

    @Test
    void D169_aFailureOfTheAiService_isPassedOnWithItsCode() {
        status.set(502);
        answer.set("{\"code\":\"LLM_BAD_RESPONSE\",\"retryable\":false,\"message\":\"not a review\"}");

        try (AiServiceClient client = client()) {
            assertThatThrownBy(() -> client.reviewPerformance(call()))
                    .isInstanceOf(AiServiceException.class)
                    .extracting("code")
                    .isEqualTo("LLM_BAD_RESPONSE");
        }
    }

    private static PerformanceReviewCall call() {
        return new PerformanceReviewCall(
                "gemini-test",
                "Review the habits.",
                new BigDecimal("0.3"),
                1500,
                "en",
                Map.of("TRADES", 24L, "EXPECTANCY_R", "-0.36"),
                Duration.ofSeconds(5));
    }

    private AiServiceClient client() {
        return new AiServiceClient(
                new AiServiceProperties(uri(), SECRET, Duration.ofSeconds(1), Duration.ofSeconds(130)), json);
    }

    private URI uri() {
        return URI.create("http://" + server.getAddress().getHostString() + ":"
                + server.getAddress().getPort());
    }
}

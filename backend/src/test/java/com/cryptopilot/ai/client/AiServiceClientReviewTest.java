package com.cryptopilot.ai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.ai.AiServiceException;
import com.cryptopilot.ai.model.PerformanceReviewAnswer;
import com.cryptopilot.ai.model.PerformanceReviewCall;
import com.cryptopilot.ai.model.PerformanceReviewContent;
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
    void D173_theCallCarriesTheConfigurationAndTheFigures_andTheReviewIsReadInBothLanguages() {
        answer.set("""
                {"vi":{"summary":"Kỳ vọng âm.","strengths":[],
                       "weaknesses":[{"text":"Nới SL.","evidence":["LESSON_STOP_WIDENED_AMOUNT"]}],
                       "actions":[{"text":"Giữ SL.","evidence":["LESSON_STOP_WIDENED_AMOUNT","EXPECTANCY_R"]}]},
                 "en":{"summary":"Negative expectancy.","strengths":[],"weaknesses":[],
                       "actions":[{"text":"Keep the SL.","evidence":["EXPECTANCY_R"]}]},
                 "model":"google/gemini-test","inputTokens":900,"outputTokens":300}""");

        PerformanceReviewAnswer result;
        try (AiServiceClient client = client()) {
            result = client.reviewPerformance(call());
        }

        PerformanceReviewContent vi = result.texts().vi();
        assertThat(vi.summary()).isEqualTo("Kỳ vọng âm.");
        assertThat(vi.strengths()).isEmpty();
        assertThat(vi.weaknesses()).containsExactly(new ReviewPoint("Nới SL.", List.of("LESSON_STOP_WIDENED_AMOUNT")));
        assertThat(vi.actions().getFirst().evidence()).containsExactly("LESSON_STOP_WIDENED_AMOUNT", "EXPECTANCY_R");
        assertThat(result.texts().en().summary()).isEqualTo("Negative expectancy.");
        assertThat(result.model()).isEqualTo("google/gemini-test");
        assertThat(result.inputTokens()).isEqualTo(900);
        assertThat(budgetSeen.get()).isEqualTo("5000");
        JsonNode sent = json.readTree(bodySeen.get());
        assertThat(sent.path("model").asString()).isEqualTo("gemini-test");
        assertThat(sent.has("language")).as("both languages are written").isFalse();
        assertThat(sent.path("temperature").asDouble()).isEqualTo(0.3);
        assertThat(sent.path("maxOutputTokens").asInt()).isEqualTo(3000);
        assertThat(sent.path("facts").path("TRADES").asLong()).isEqualTo(24);
        assertThat(sent.path("facts").path("EXPECTANCY_R").asString()).isEqualTo("-0.36");
        assertThat(sent.has("trades")).isFalse();
    }

    @Test
    void D173_aLanguageTheAnswerLacks_isNull() {
        answer.set("""
                {"vi":{"summary":"Kỳ vọng âm.","actions":[{"text":"Giữ SL.","evidence":["TRADES"]}]},
                 "model":"m","inputTokens":1,"outputTokens":1}""");

        try (AiServiceClient client = client()) {
            assertThat(client.reviewPerformance(call()).texts().en()).isNull();
        }
    }

    @Test
    void D169_anAnswerWithoutASummary_isABadAnswer() {
        answer.set("{\"vi\":{\"actions\":[]},\"model\":\"m\"}");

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
                3000,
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

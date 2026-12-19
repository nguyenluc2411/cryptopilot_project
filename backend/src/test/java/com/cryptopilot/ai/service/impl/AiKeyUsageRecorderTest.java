package com.cryptopilot.ai.service.impl;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.cryptopilot.ai.client.AiCallUsage;
import com.cryptopilot.ai.repository.AiKeyUsageStore;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * Each answer is counted on the day of the AI quota, which starts at 00:00 UTC+7 (BR-50), and a free key's answer
 * costs nothing.
 *
 * <p>Rule: UC-50; BR-50.
 */
class AiKeyUsageRecorderTest {

    private static final Instant LATE_EVENING_UTC = Instant.parse("2026-12-18T17:30:00Z");

    private final AiKeyUsageStore store = mock(AiKeyUsageStore.class);
    private final AiKeyUsageRecorder recorder =
            new AiKeyUsageRecorder(store, Clock.fixed(LATE_EVENING_UTC, ZoneOffset.UTC));

    @Test
    void BR50_anAnswerAfterMidnightInVietnam_countsOnTheNextDay() {
        recorder.answered(
                new AiCallUsage("openrouter:ZZZZ", "anthropic/claude-haiku-5.5", 900, 120, new BigDecimal("0.0012")));

        verify(store)
                .add(
                        "openrouter:ZZZZ",
                        "anthropic/claude-haiku-5.5",
                        LocalDate.of(2026, 12, 19),
                        900,
                        120,
                        new BigDecimal("0.0012"),
                        LATE_EVENING_UTC);
    }

    @Test
    void UC50_aFreeKeyCostsNothing_andNoFigureIsCountedBelowZero() {
        recorder.answered(new AiCallUsage("news:ab12", "gemini-lite", 210, 40, null));
        recorder.answered(new AiCallUsage("news:ab12", "gemini-lite", -1, -2, new BigDecimal("-0.5")));

        verify(store)
                .add(
                        "news:ab12",
                        "gemini-lite",
                        LocalDate.of(2026, 12, 19),
                        210,
                        40,
                        BigDecimal.ZERO,
                        LATE_EVENING_UTC);
        verify(store)
                .add("news:ab12", "gemini-lite", LocalDate.of(2026, 12, 19), 0, 0, BigDecimal.ZERO, LATE_EVENING_UTC);
    }
}

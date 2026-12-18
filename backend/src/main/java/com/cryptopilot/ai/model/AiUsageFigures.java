package com.cryptopilot.ai.model;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * What a key or a model spent over some days (UC-50): the calls it answered, their tokens, and their cost in US dollars
 * (0 on the free keys).
 *
 * <p>Rule: UC-50.
 *
 * @param calls the answers
 * @param inputTokens the tokens read
 * @param outputTokens the tokens written, reasoning included
 * @param cost in US dollars
 */
public record AiUsageFigures(long calls, long inputTokens, long outputTokens, BigDecimal cost) {

    /** Nothing spent. */
    public static final AiUsageFigures NONE = new AiUsageFigures(0, 0, 0, BigDecimal.ZERO);

    public AiUsageFigures {
        Objects.requireNonNull(cost, "cost must not be null");
    }

    /** Both together. */
    public AiUsageFigures plus(AiUsageFigures other) {
        return new AiUsageFigures(
                calls + other.calls,
                inputTokens + other.inputTokens,
                outputTokens + other.outputTokens,
                cost.add(other.cost));
    }
}

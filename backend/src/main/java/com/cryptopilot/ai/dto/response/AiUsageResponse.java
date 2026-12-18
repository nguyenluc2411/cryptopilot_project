package com.cryptopilot.ai.dto.response;

import java.math.BigDecimal;

/**
 * What a key or a model spent over some days, as SCR-42 shows it (UC-50).
 *
 * <p>Rule: UC-50.
 *
 * @param calls the answers
 * @param inputTokens the tokens read
 * @param outputTokens the tokens written, reasoning included
 * @param cost in US dollars, 0 on the free keys
 */
public record AiUsageResponse(long calls, long inputTokens, long outputTokens, BigDecimal cost) {}

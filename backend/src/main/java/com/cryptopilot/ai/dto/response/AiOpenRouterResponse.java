package com.cryptopilot.ai.dto.response;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * The paid OpenRouter key on SCR-42 (UC-50): its state and use, the credit OpenRouter reports in US dollars, and what
 * each model spent. A figure OpenRouter did not give, or that could not be read, is {@code null}.
 *
 * <p>Rule: UC-50; ADR-004.
 *
 * @param key the key, its state and what it spent
 * @param totalCredits everything bought for the account
 * @param totalUsage everything the account spent
 * @param keyLimit what the key may spend, or {@code null} without a limit
 * @param keyLimitRemaining what is left of that limit
 * @param keyLimitReset when the limit starts again (daily, weekly, monthly), or {@code null}
 * @param keyUsageDaily what the key spent today, by OpenRouter's day (UTC)
 * @param keyUsageMonthly what the key spent this month, by OpenRouter's month (UTC)
 * @param keyExpiresAt when the key stops working, or {@code null}
 * @param models what each model spent, the most used first
 */
public record AiOpenRouterResponse(
        AiKeyResponse key,
        BigDecimal totalCredits,
        BigDecimal totalUsage,
        BigDecimal keyLimit,
        BigDecimal keyLimitRemaining,
        String keyLimitReset,
        BigDecimal keyUsageDaily,
        BigDecimal keyUsageMonthly,
        Instant keyExpiresAt,
        List<AiModelUsageResponse> models) {}

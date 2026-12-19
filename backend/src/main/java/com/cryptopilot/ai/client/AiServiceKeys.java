package com.cryptopilot.ai.client;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * {@code GET /v1/keys} of the AI Service: the state of every key since the service started and the OpenRouter credit.
 * A key is only ever named by its group and last four characters (ADR-004).
 *
 * <p>Rule: UC-50; ADR-004.
 *
 * @param keys every key, in the order the service holds them
 * @param openRouter the OpenRouter credit, or {@code null} when the service has no OpenRouter key
 * @param newsBackupModel the model the news summaries fall back to on OpenRouter, or {@code null} when the service has
 *     no OpenRouter key and so no backup
 */
public record AiServiceKeys(List<Key> keys, OpenRouterBalance openRouter, String newsBackupModel) {

    /**
     * One key.
     *
     * @param id the group and the last four characters, as each answer names the key
     * @param group {@code news}, {@code chat}, {@code openrouter} or {@code news_backup}
     * @param last4 the key's last four characters
     * @param state {@code UNUSED}, {@code OK}, {@code RATE_LIMITED} or {@code REFUSED}
     * @param lastUsedAt when it last answered, or {@code null}
     * @param lastErrorAt when a call through it last failed, or {@code null}
     * @param lastError the HTTP status of that failure, or its kind when it had none
     */
    public record Key(
            String id,
            String group,
            String last4,
            String state,
            Instant lastUsedAt,
            Instant lastErrorAt,
            String lastError) {}

    /**
     * The OpenRouter credit in US dollars; a figure OpenRouter did not give is {@code null}.
     *
     * @param totalCredits everything bought for the account
     * @param totalUsage everything the account spent
     * @param keyLimit what the key may spend, or {@code null} without a limit
     * @param keyLimitRemaining what is left of that limit
     * @param keyLimitReset when the limit starts again (daily, weekly, monthly), or {@code null}
     * @param keyUsage what the key spent
     * @param keyUsageDaily what the key spent today (UTC)
     * @param keyUsageMonthly what the key spent this month (UTC)
     * @param keyExpiresAt when the key stops working, or {@code null}
     */
    public record OpenRouterBalance(
            BigDecimal totalCredits,
            BigDecimal totalUsage,
            BigDecimal keyLimit,
            BigDecimal keyLimitRemaining,
            String keyLimitReset,
            BigDecimal keyUsage,
            BigDecimal keyUsageDaily,
            BigDecimal keyUsageMonthly,
            Instant keyExpiresAt) {}
}

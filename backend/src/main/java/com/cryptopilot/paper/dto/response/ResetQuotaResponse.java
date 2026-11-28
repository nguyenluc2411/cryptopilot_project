package com.cryptopilot.paper.dto.response;

import java.time.Instant;

/**
 * How many demo wallet resets the Trader has in the current paid period.
 *
 * @param tier FREE, PRO or PREMIUM
 * @param allowed the resets a paid period allows on the tier; 0 on FREE
 * @param used the resets made since the period began
 * @param remaining what is left, never below 0
 * @param periodStart when the paid period began (the last payment for a subscription); {@code null} on FREE
 */
public record ResetQuotaResponse(String tier, int allowed, long used, long remaining, Instant periodStart) {}

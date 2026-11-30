package com.cryptopilot.paper.config;

import com.cryptopilot.billing.model.enums.PlanTier;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How many times a Trader may reset a demo wallet to its opening grant in one paid period, by tier: a tier left out
 * (FREE) may not reset at all.
 *
 * <p>Rule: D-86, Q-T5 revised 2026-11-28.
 *
 * @param perPeriod the resets allowed per paid period, by tier
 */
@ConfigurationProperties("cryptopilot.paper.reset")
public record PaperResetProperties(Map<PlanTier, Integer> perPeriod) {

    public PaperResetProperties {
        Map<PlanTier, Integer> checked = new EnumMap<>(PlanTier.class);
        if (perPeriod != null) {
            perPeriod.forEach((tier, count) -> {
                if (count == null || count < 0) {
                    throw new IllegalArgumentException(
                            "cryptopilot.paper.reset.per-period." + tier + " must be zero or more, was " + count);
                }
                checked.put(tier, count);
            });
        }
        perPeriod = Collections.unmodifiableMap(checked);
    }

    /** The resets allowed per paid period on {@code tier}; zero when it is not listed. */
    public int allowed(PlanTier tier) {
        return perPeriod.getOrDefault(tier, 0);
    }
}

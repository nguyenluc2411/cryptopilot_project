package com.cryptopilot.ai.service.impl;

import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.client.AiCallUsage;
import com.cryptopilot.ai.client.AiUsageListener;
import com.cryptopilot.ai.repository.AiKeyUsageStore;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Counts every answer of the AI Service against the key that gave it, on the day of the AI quota (00:00 UTC+7,
 * BR-50), for SCR-42 (UC-50). In a transaction of its own: the tokens are spent whether or not the work that asked
 * for them is kept.
 *
 * <p>Rule: UC-50; BR-50.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class AiKeyUsageRecorder implements AiUsageListener {

    private final AiKeyUsageStore store;
    private final Clock clock;

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void answered(AiCallUsage usage) {
        Instant now = clock.instant();
        store.add(
                usage.keyId(),
                usage.model(),
                LocalDate.ofInstant(now, QuotaDay.ZONE),
                Math.max(0, usage.inputTokens()),
                Math.max(0, usage.outputTokens()),
                usage.cost() == null || usage.cost().signum() < 0 ? BigDecimal.ZERO : usage.cost(),
                now);
    }
}

package com.cryptopilot.ai.client;

/**
 * Told of every answer the AI Service gave that names the key it came from, so the use of each key is counted
 * (UC-50). It is told after the answer arrived and before the caller reads it; a listener that fails does not fail the
 * answer.
 *
 * <p>Rule: UC-50.
 */
@FunctionalInterface
public interface AiUsageListener {

    /** Counts nothing. */
    AiUsageListener NONE = usage -> {};

    void answered(AiCallUsage usage);
}

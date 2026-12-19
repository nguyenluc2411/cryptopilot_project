package com.cryptopilot.ai.model.enums;

/**
 * What the last call through a key of the AI Service, or its last check, showed (UC-50). The AI Service checks every
 * key without spending a token at start and at most once a minute while SCR-42 is open. UNUSED: no call and no check
 * since the AI Service started. OK: it answered, or a check showed the provider accepts it. RATE_LIMITED: the provider
 * asked to wait, the key works again later. REFUSED: the provider refuses the key itself, which has to be replaced.
 * UNKNOWN: the AI Service could not be asked.
 */
public enum AiKeyState {
    UNUSED,
    OK,
    RATE_LIMITED,
    REFUSED,
    UNKNOWN
}

package com.cryptopilot.ai.model.enums;

/**
 * What the last call through a key of the AI Service, or its last check, showed (UC-50). The AI Service checks every
 * key without spending a token at start and at most once a minute while SCR-42 is open. UNUSED: no call and no check
 * since the AI Service started. IN_USE: it answered a real call in the last 15 minutes, so it is the key doing the
 * work. OK: it works, by an older answer or a check, but is standing by. RATE_LIMITED: the provider asked to wait, the
 * key works again later. REFUSED: the provider refuses the key itself, which has to be replaced. UNKNOWN: the AI
 * Service could not be asked.
 */
public enum AiKeyState {
    UNUSED,
    IN_USE,
    OK,
    RATE_LIMITED,
    REFUSED,
    UNKNOWN
}

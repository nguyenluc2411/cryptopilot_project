package com.cryptopilot.ai.model.enums;

/**
 * What the last call through a key of the AI Service showed (UC-50). UNUSED: no call since the AI Service started.
 * OK: it answered. RATE_LIMITED: the provider asked to wait, the key works again later. REFUSED: the provider refuses
 * the key itself, which has to be replaced. UNKNOWN: the AI Service could not be asked.
 */
public enum AiKeyState {
    UNUSED,
    OK,
    RATE_LIMITED,
    REFUSED,
    UNKNOWN
}

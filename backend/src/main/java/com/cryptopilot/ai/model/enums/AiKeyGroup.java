package com.cryptopilot.ai.model.enums;

/**
 * What a key of the AI Service serves (UC-50): the news summaries (the free Gemini keys of NSF-11), the assistant's
 * free Gemini keys (NSF-16, the backup when OpenRouter cannot answer), or the assistant's paid OpenRouter key.
 */
public enum AiKeyGroup {
    NEWS,
    CHAT,
    OPENROUTER
}

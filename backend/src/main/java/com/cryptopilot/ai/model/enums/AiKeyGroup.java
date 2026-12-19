package com.cryptopilot.ai.model.enums;

import java.util.Locale;

/**
 * What a key of the AI Service serves (UC-50): the news summaries (the free Gemini keys of NSF-11), the assistant's
 * free Gemini keys (NSF-16, the backup when OpenRouter cannot answer), the assistant's paid OpenRouter key, or the same
 * OpenRouter key as the news summaries' backup when every free news key fails and the administrator allows it.
 */
public enum AiKeyGroup {
    NEWS,
    CHAT,
    OPENROUTER,
    NEWS_BACKUP;

    /** How the AI Service begins the name of every key of the group: {@code news_backup:} for {@code news_backup:ab12}. */
    public String keyPrefix() {
        return name().toLowerCase(Locale.ROOT) + ":";
    }
}

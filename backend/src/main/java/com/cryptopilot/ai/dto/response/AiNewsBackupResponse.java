package com.cryptopilot.ai.dto.response;

/**
 * The news summaries' paid backup on SCR-42 (UC-50): the administrator's switch, today's use against the daily limit,
 * the model it uses on OpenRouter and its key. Turned on, it answers only when every free news key fails; the switch
 * itself is the system setting {@code AI_NEWS_BACKUP_ENABLED}, changed through the settings API.
 *
 * <p>Rule: UC-50; BR-50.
 *
 * @param enabled whether the administrator turned it on
 * @param dailyLimit the most articles it summarizes in one day (UTC+7)
 * @param usedToday the articles it summarized today
 * @param model the model it uses on OpenRouter, or {@code null} when the AI Service has no OpenRouter key or did not
 *     answer
 * @param key its key with its state and what it spent, or {@code null} when none is known
 */
public record AiNewsBackupResponse(boolean enabled, int dailyLimit, long usedToday, String model, AiKeyResponse key) {}

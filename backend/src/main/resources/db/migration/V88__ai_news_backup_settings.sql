-- UC-50 (SCR-42): the news summaries' paid backup. When the administrator turns it on and every free Gemini news key
-- fails, an article is summarized on OpenRouter instead, at most so many articles a day (UTC+7, the day the AI quota
-- counts in, BR-50). Off, only the free keys are asked. Only an administrator changes either; nothing turns the backup
-- on by itself. Seeded off.

INSERT INTO system_setting (setting_key, setting_value, value_type, description, updated_by, updated_at)
VALUES
    ('AI_NEWS_BACKUP_ENABLED', 'false', 'BOOLEAN',
     'Whether a news article goes to the paid OpenRouter backup when every free Gemini news key fails. Off: only the free keys are asked.',
     NULL, TIMESTAMPTZ '2026-01-01 00:00:00+00'),
    ('AI_NEWS_BACKUP_DAILY_LIMIT', '100', 'INT',
     'The most news articles the paid OpenRouter backup summarizes in one day (UTC+7); past it only the free keys are asked until the next day.',
     NULL, TIMESTAMPTZ '2026-01-01 00:00:00+00');

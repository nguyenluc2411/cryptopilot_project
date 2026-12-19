package com.cryptopilot.ai.service.impl;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.model.enums.AiKeyGroup;
import com.cryptopilot.ai.repository.AiKeyUsageStore;
import java.time.Clock;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Whether the news summaries' paid backup may answer one more call (UC-50, SCR-42): the administrator turned it on,
 * and it has answered fewer calls today (00:00 UTC+7, BR-50) than the daily limit. A call is what is paid for, so an
 * article asked again after a refused answer counts twice. Both are system settings only an
 * administrator changes; nothing here turns the backup on. Read again for every article, so a change applies at once.
 *
 * <p>Rule: UC-50; BR-50.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class NewsBackupAllowance {

    /** The administrator's switch; off, only the free news keys are asked. */
    static final String ENABLED = "AI_NEWS_BACKUP_ENABLED";

    /** The most calls the backup answers in one day. */
    static final String DAILY_LIMIT = "AI_NEWS_BACKUP_DAILY_LIMIT";

    private final SystemSettingApi settings;
    private final AiKeyUsageStore usage;
    private final Clock clock;

    /** Whether the administrator turned the backup on. */
    public boolean enabled() {
        return settings.flag(ENABLED);
    }

    /** The most calls the backup answers in one day. */
    public int dailyLimit() {
        return settings.integer(DAILY_LIMIT);
    }

    /** The calls the backup answered today, by the day of the AI quota. */
    public long usedToday() {
        return usage.calls(AiKeyGroup.NEWS_BACKUP, LocalDate.ofInstant(clock.instant(), QuotaDay.ZONE));
    }

    /** Whether the backup may answer one more call now: on, and today's allowance not spent. */
    public boolean allowsAnother() {
        return enabled() && usedToday() < dailyLimit();
    }
}

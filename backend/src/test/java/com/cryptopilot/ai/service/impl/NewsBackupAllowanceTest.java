package com.cryptopilot.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.ai.model.enums.AiKeyGroup;
import com.cryptopilot.ai.repository.AiKeyUsageStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The news summaries' paid backup answers only while the administrator has it on and today's allowance is not spent,
 * today being the AI quota's day (00:00 UTC+7).
 *
 * <p>Rule: UC-50; BR-50.
 */
class NewsBackupAllowanceTest {

    /** 18:30 UTC on 18 December is already 19 December in UTC+7. */
    private static final Instant NOW = Instant.parse("2026-12-18T18:30:00Z");

    private final SystemSettingApi settings = mock(SystemSettingApi.class);
    private final AiKeyUsageStore usage = mock(AiKeyUsageStore.class);
    private final NewsBackupAllowance allowance =
            new NewsBackupAllowance(settings, usage, Clock.fixed(NOW, ZoneOffset.UTC));

    @ParameterizedTest(name = "{0} used of {1}: {2}")
    @CsvSource({"0, 100, true", "99, 100, true", "100, 100, false", "130, 100, false"})
    void UC50_whenOn_theBackupAnswersUntilTodaysAllowanceIsSpent(long used, int limit, boolean allowed) {
        when(settings.flag("AI_NEWS_BACKUP_ENABLED")).thenReturn(true);
        when(settings.integer("AI_NEWS_BACKUP_DAILY_LIMIT")).thenReturn(limit);
        when(usage.calls(AiKeyGroup.NEWS_BACKUP, LocalDate.of(2026, 12, 19))).thenReturn(used);

        assertThat(allowance.allowsAnother()).isEqualTo(allowed);
        assertThat(allowance.usedToday()).isEqualTo(used);
        assertThat(allowance.dailyLimit()).isEqualTo(limit);
    }

    @Test
    void UC50_whenOff_theBackupNeverAnswers_andTodaysUseIsNotEvenRead() {
        when(settings.flag("AI_NEWS_BACKUP_ENABLED")).thenReturn(false);

        assertThat(allowance.allowsAnother()).isFalse();
        assertThat(allowance.enabled()).isFalse();
        verify(usage, never()).calls(AiKeyGroup.NEWS_BACKUP, LocalDate.of(2026, 12, 19));
    }
}

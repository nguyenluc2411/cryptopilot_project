package com.cryptopilot.ai.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cryptopilot.ai.AiServiceException;
import com.cryptopilot.ai.client.AiServiceClient;
import com.cryptopilot.ai.client.AiServiceKeys;
import com.cryptopilot.ai.dto.response.AiKeyOverviewResponse;
import com.cryptopilot.ai.dto.response.AiKeyResponse;
import com.cryptopilot.ai.dto.response.AiModelUsageResponse;
import com.cryptopilot.ai.dto.response.AiUsageResponse;
import com.cryptopilot.ai.model.AiKeyUsageRow;
import com.cryptopilot.ai.model.AiUsageFigures;
import com.cryptopilot.ai.model.enums.AiKeyGroup;
import com.cryptopilot.ai.model.enums.AiKeyState;
import com.cryptopilot.ai.repository.AiKeyUsageStore;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * SCR-42's view of the AI Service's keys: each key the AI Service holds, with its state, beside what it spent today
 * and on every day; the OpenRouter credit and its models; and, when the AI Service cannot be asked, the keys counted
 * so far with an unknown state.
 *
 * <p>Rule: UC-50; ADR-004.
 */
class AiKeyServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-12-18T07:32:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 18);

    private final AiServiceClient client = mock(AiServiceClient.class);
    private final AiKeyUsageStore store = mock(AiKeyUsageStore.class);
    private final NewsBackupAllowance backup = mock(NewsBackupAllowance.class);
    private final AiKeyServiceImpl service =
            new AiKeyServiceImpl(client, store, backup, Clock.fixed(NOW, ZoneOffset.UTC));

    private static AiUsageFigures figures(long calls, long input, long output, String cost) {
        return new AiUsageFigures(calls, input, output, new BigDecimal(cost));
    }

    private static AiServiceKeys.Key key(String id, String group, String state) {
        return new AiServiceKeys.Key(id, group, id.substring(id.indexOf(':') + 1), state, null, null, null);
    }

    private static final AiServiceKeys.OpenRouterBalance BALANCE = new AiServiceKeys.OpenRouterBalance(
            new BigDecimal("10"),
            new BigDecimal("3.42"),
            new BigDecimal("5"),
            new BigDecimal("1.58"),
            null,
            new BigDecimal("3.42"),
            new BigDecimal("0.21"),
            new BigDecimal("3.42"),
            Instant.parse("2027-01-13T00:00:00Z"));

    private static final List<AiKeyUsageRow> ROWS = List.of(
            new AiKeyUsageRow("chat:cd34", "gemini-lite", AiUsageFigures.NONE, figures(37, 300_000, 110_000, "0")),
            new AiKeyUsageRow(
                    "news:ab12",
                    "gemini-lite",
                    figures(60, 200_000, 12_000, "0"),
                    figures(1800, 6_000_000, 300_000, "0")),
            new AiKeyUsageRow(
                    "news:ab12", "gemini-flash", figures(4, 10_000, 700, "0"), figures(112, 300_000, 20_000, "0")),
            new AiKeyUsageRow("news:gone", "gemini-lite", AiUsageFigures.NONE, figures(5, 1, 1, "0")),
            new AiKeyUsageRow(
                    "openrouter:ZZZZ",
                    "anthropic/claude-haiku-5.5",
                    figures(14, 121_000, 39_000, "0.12"),
                    figures(267, 2_000_000, 700_000, "2.04")),
            new AiKeyUsageRow(
                    "openrouter:OLD1",
                    "google/gemini-3.5-flash-lite",
                    AiUsageFigures.NONE,
                    figures(1000, 7_000_000, 1_000_000, "0.50")),
            new AiKeyUsageRow(
                    "openrouter:ZZZZ",
                    "google/gemini-3.5-flash-lite",
                    figures(132, 842_000, 138_000, "0.09"),
                    figures(1051, 8_900_000, 1_400_000, "0.88")));

    @Test
    void UC50_eachKeyTheAiServiceHolds_isShownWithItsStateAndWhatItSpent_theNewsKeysFirst() {
        when(store.usage(TODAY)).thenReturn(ROWS);
        when(client.keys())
                .thenReturn(new AiServiceKeys(
                        List.of(
                                key("chat:cd34", "chat", "UNUSED"),
                                new AiServiceKeys.Key(
                                        "news:ab12",
                                        "news",
                                        "ab12",
                                        "RATE_LIMITED",
                                        NOW.minusSeconds(600),
                                        NOW.minusSeconds(60),
                                        "429"),
                                key("news:ef56", "news", "SOMETHING_NEW"),
                                key("openrouter:ZZZZ", "openrouter", "OK"),
                                key("image:0000", "image", "OK")),
                        BALANCE,
                        "google/gemini-3.5-flash-lite"));

        AiKeyOverviewResponse overview = service.overview();

        assertThat(overview.checkedAt()).isEqualTo(NOW);
        assertThat(overview.serviceReachable()).isTrue();
        assertThat(overview.keys())
                .extracting(AiKeyResponse::id, AiKeyResponse::group, AiKeyResponse::state)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("news:ab12", AiKeyGroup.NEWS, AiKeyState.RATE_LIMITED),
                        org.assertj.core.groups.Tuple.tuple("news:ef56", AiKeyGroup.NEWS, AiKeyState.UNKNOWN),
                        org.assertj.core.groups.Tuple.tuple("chat:cd34", AiKeyGroup.CHAT, AiKeyState.UNUSED));
        AiKeyResponse news = overview.keys().get(0);
        assertThat(news.lastError()).isEqualTo("429");
        assertThat(news.lastErrorAt()).isEqualTo(NOW.minusSeconds(60));
        assertThat(news.today()).isEqualTo(new AiUsageResponse(64, 210_000, 12_700, new BigDecimal("0")));
        assertThat(news.total()).isEqualTo(new AiUsageResponse(1912, 6_300_000, 320_000, new BigDecimal("0")));
        assertThat(overview.keys().get(1).total().calls()).isZero();
    }

    @Test
    void UC50_theOpenRouterKey_carriesTheCreditAndEveryModelsSpending_theMostUsedFirst() {
        when(store.usage(TODAY)).thenReturn(ROWS);
        when(client.keys())
                .thenReturn(new AiServiceKeys(
                        List.of(key("openrouter:ZZZZ", "openrouter", "OK"), key("openrouter:YYYY", "openrouter", "OK")),
                        BALANCE,
                        "google/gemini-3.5-flash-lite"));

        var openRouter = service.overview().openRouter();

        assertThat(openRouter.key().id()).isEqualTo("openrouter:ZZZZ");
        assertThat(openRouter.key().today())
                .isEqualTo(new AiUsageResponse(146, 963_000, 177_000, new BigDecimal("0.21")));
        assertThat(openRouter.totalCredits()).isEqualByComparingTo("10");
        assertThat(openRouter.keyLimitRemaining()).isEqualByComparingTo("1.58");
        assertThat(openRouter.keyUsageDaily()).isEqualByComparingTo("0.21");
        assertThat(openRouter.keyExpiresAt()).isEqualTo(Instant.parse("2027-01-13T00:00:00Z"));
        assertThat(openRouter.models())
                .containsExactly(
                        new AiModelUsageResponse(
                                "google/gemini-3.5-flash-lite",
                                new AiUsageResponse(132, 842_000, 138_000, new BigDecimal("0.09")),
                                new AiUsageResponse(2051, 15_900_000, 2_400_000, new BigDecimal("1.38"))),
                        new AiModelUsageResponse(
                                "anthropic/claude-haiku-5.5",
                                new AiUsageResponse(14, 121_000, 39_000, new BigDecimal("0.12")),
                                new AiUsageResponse(267, 2_000_000, 700_000, new BigDecimal("2.04"))));
    }

    @Test
    void UC50_withoutAnOpenRouterKey_thereIsNoOpenRouterPart() {
        when(store.usage(TODAY)).thenReturn(List.of());
        when(client.keys()).thenReturn(new AiServiceKeys(List.of(key("news:ab12", "news", "IN_USE")), null, null));

        AiKeyOverviewResponse overview = service.overview();

        assertThat(overview.openRouter()).isNull();
        assertThat(overview.newsBackup().model()).isNull();
        assertThat(overview.newsBackup().key()).isNull();
        assertThat(overview.keys()).singleElement().satisfies(key -> {
            assertThat(key.state()).isEqualTo(AiKeyState.IN_USE);
            assertThat(key.today()).isEqualTo(new AiUsageResponse(0, 0, 0, BigDecimal.ZERO));
        });
    }

    @Test
    void UC50_whenTheAiServiceCannotBeAsked_theKeysCountedSoFarAreShown_theirStateUnknown() {
        when(store.usage(TODAY)).thenReturn(ROWS);
        when(client.keys()).thenThrow(new AiServiceException(AiServiceException.UNREACHABLE, true, "down"));

        AiKeyOverviewResponse overview = service.overview();

        assertThat(overview.serviceReachable()).isFalse();
        assertThat(overview.keys())
                .extracting(AiKeyResponse::id, AiKeyResponse::last4, AiKeyResponse::state)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("news:ab12", "ab12", AiKeyState.UNKNOWN),
                        org.assertj.core.groups.Tuple.tuple("news:gone", "gone", AiKeyState.UNKNOWN),
                        org.assertj.core.groups.Tuple.tuple("chat:cd34", "cd34", AiKeyState.UNKNOWN));
        assertThat(overview.openRouter().key().id()).isEqualTo("openrouter:ZZZZ");
        assertThat(overview.openRouter().totalCredits()).isNull();
        assertThat(overview.openRouter().models()).hasSize(2);
    }

    @Test
    void UC50_theNewsBackup_isShownApart_withTheSwitch_todaysUseAgainstTheLimit_itsModelAndItsKey() {
        when(store.usage(TODAY))
                .thenReturn(List.of(
                        new AiKeyUsageRow(
                                "news_backup:ZZZZ",
                                "google/gemini-3.5-flash-lite",
                                figures(7, 63_000, 28_000, "0.02"),
                                figures(9, 80_000, 35_000, "0.03")),
                        ROWS.get(4)));
        when(client.keys())
                .thenReturn(new AiServiceKeys(
                        List.of(
                                key("openrouter:ZZZZ", "openrouter", "OK"),
                                key("news_backup:ZZZZ", "news_backup", "OK"),
                                key("news_backup:YYYY", "news_backup", "OK")),
                        BALANCE,
                        "google/gemini-3.5-flash-lite"));
        when(backup.enabled()).thenReturn(true);
        when(backup.dailyLimit()).thenReturn(100);
        when(backup.usedToday()).thenReturn(7L);

        AiKeyOverviewResponse overview = service.overview();

        assertThat(overview.newsBackup().enabled()).isTrue();
        assertThat(overview.newsBackup().dailyLimit()).isEqualTo(100);
        assertThat(overview.newsBackup().usedToday()).isEqualTo(7);
        assertThat(overview.newsBackup().model()).isEqualTo("google/gemini-3.5-flash-lite");
        assertThat(overview.newsBackup().key().id()).isEqualTo("news_backup:ZZZZ");
        assertThat(overview.newsBackup().key().group()).isEqualTo(AiKeyGroup.NEWS_BACKUP);
        assertThat(overview.newsBackup().key().today())
                .isEqualTo(new AiUsageResponse(7, 63_000, 28_000, new BigDecimal("0.02")));
        assertThat(overview.keys()).isEmpty();
        assertThat(overview.openRouter().models())
                .extracting(AiModelUsageResponse::model)
                .containsExactly("anthropic/claude-haiku-5.5");
    }

    @Test
    void UC50_whenTheAiServiceCannotBeAsked_theNewsBackupKeepsItsCountedKey_butNoModel() {
        when(store.usage(TODAY))
                .thenReturn(List.of(new AiKeyUsageRow(
                        "news_backup:ZZZZ",
                        "google/gemini-3.5-flash-lite",
                        AiUsageFigures.NONE,
                        figures(2, 1, 1, "0"))));
        when(client.keys()).thenThrow(new AiServiceException(AiServiceException.UNREACHABLE, true, "down"));

        AiKeyOverviewResponse overview = service.overview();

        assertThat(overview.newsBackup().model()).isNull();
        assertThat(overview.newsBackup().key().state()).isEqualTo(AiKeyState.UNKNOWN);
        assertThat(overview.newsBackup().key().total().calls()).isEqualTo(2);
    }

    @Test
    void UC50_aKeyCountedUnderANameWithoutAGroup_isLeftOut_andASecondKeyOfAGroupKeepsItsNumber() {
        when(store.usage(TODAY))
                .thenReturn(List.of(
                        new AiKeyUsageRow("legacy", "m", AiUsageFigures.NONE, figures(1, 1, 1, "0")),
                        new AiKeyUsageRow("news:ab12-2", "m", AiUsageFigures.NONE, figures(1, 1, 1, "0"))));
        when(client.keys()).thenThrow(new AiServiceException(AiServiceException.NOT_CONFIGURED, false, "no secret"));

        AiKeyOverviewResponse overview = service.overview();

        assertThat(overview.keys())
                .extracting(AiKeyResponse::id, AiKeyResponse::last4)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("news:ab12-2", "ab12"));
        assertThat(overview.openRouter()).isNull();
    }
}

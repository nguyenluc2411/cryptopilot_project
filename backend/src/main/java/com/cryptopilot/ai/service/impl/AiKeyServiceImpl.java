package com.cryptopilot.ai.service.impl;

import com.cryptopilot.ai.AiServiceException;
import com.cryptopilot.ai.calculator.QuotaDay;
import com.cryptopilot.ai.client.AiServiceClient;
import com.cryptopilot.ai.client.AiServiceKeys;
import com.cryptopilot.ai.dto.response.AiKeyOverviewResponse;
import com.cryptopilot.ai.dto.response.AiKeyResponse;
import com.cryptopilot.ai.dto.response.AiModelUsageResponse;
import com.cryptopilot.ai.dto.response.AiNewsBackupResponse;
import com.cryptopilot.ai.dto.response.AiOpenRouterResponse;
import com.cryptopilot.ai.dto.response.AiUsageResponse;
import com.cryptopilot.ai.model.AiKeyUsageRow;
import com.cryptopilot.ai.model.AiUsageFigures;
import com.cryptopilot.ai.model.enums.AiKeyGroup;
import com.cryptopilot.ai.model.enums.AiKeyState;
import com.cryptopilot.ai.repository.AiKeyUsageStore;
import com.cryptopilot.ai.service.AiKeyService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Puts together what SCR-42 shows of the AI Service's keys (UC-50): the state of each key and the OpenRouter credit,
 * asked of the AI Service, which alone holds the keys (ADR-004), and what each key spent, counted here by
 * {@link AiKeyUsageRecorder}. A key is matched to its counts by the name the AI Service gives it, its group and last
 * four characters. When the AI Service does not answer, the keys counted so far are still shown, their state unknown.
 * The news summaries' paid backup is shown apart, with the administrator's switch and today's use of its allowance.
 * No transaction: the counts are one query, and the AI Service is asked without holding a connection.
 *
 * <p>Rule: UC-50; ADR-004.
 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class AiKeyServiceImpl implements AiKeyService {

    private static final Logger log = LoggerFactory.getLogger(AiKeyServiceImpl.class);

    private final AiServiceClient client;
    private final AiKeyUsageStore store;
    private final NewsBackupAllowance backup;
    private final Clock clock;

    @Override
    public AiKeyOverviewResponse overview() {
        Instant now = clock.instant();
        List<AiKeyUsageRow> rows = store.usage(LocalDate.ofInstant(now, QuotaDay.ZONE));
        Optional<AiServiceKeys> live = ask();
        List<AiServiceKeys.Key> keys = live.map(AiServiceKeys::keys).orElseGet(() -> counted(rows));
        AiServiceKeys.OpenRouterBalance balance =
                live.map(AiServiceKeys::openRouter).orElse(null);

        List<AiKeyResponse> gemini = new ArrayList<>();
        AiKeyResponse openRouterKey = null;
        AiKeyResponse backupKey = null;
        for (AiServiceKeys.Key key : keys) {
            AiKeyGroup group = groupOf(key.group());
            if (group == null) {
                continue;
            }
            AiKeyResponse response = response(key, group, rows, live.isPresent());
            switch (group) {
                case OPENROUTER -> openRouterKey = openRouterKey == null ? response : openRouterKey;
                case NEWS_BACKUP -> backupKey = backupKey == null ? response : backupKey;
                default -> gemini.add(response);
            }
        }
        gemini.sort(Comparator.comparing(AiKeyResponse::group));
        AiOpenRouterResponse openRouter = openRouterKey == null ? null : openRouter(openRouterKey, balance, rows);
        AiNewsBackupResponse newsBackup = new AiNewsBackupResponse(
                backup.enabled(),
                backup.dailyLimit(),
                backup.usedToday(),
                live.map(AiServiceKeys::newsBackupModel).orElse(null),
                backupKey);
        return new AiKeyOverviewResponse(now, live.isPresent(), openRouter, gemini, newsBackup);
    }

    /** The AI Service's keys, or empty when it cannot be asked; the page then shows what was counted. */
    private Optional<AiServiceKeys> ask() {
        try {
            return Optional.of(client.keys());
        } catch (AiServiceException e) {
            log.warn("the AI Service did not list its keys: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Every key counted so far, by the name the AI Service gave it, when the AI Service itself cannot be asked. */
    private static List<AiServiceKeys.Key> counted(List<AiKeyUsageRow> rows) {
        Map<String, AiServiceKeys.Key> keys = new LinkedHashMap<>();
        for (AiKeyUsageRow row : rows) {
            String id = row.keyId();
            int colon = id.indexOf(':');
            String group = colon < 0 ? "" : id.substring(0, colon);
            String last4 = colon < 0 ? id : id.substring(colon + 1).replaceFirst("-\\d+$", "");
            keys.putIfAbsent(id, new AiServiceKeys.Key(id, group, last4, AiKeyState.UNKNOWN.name(), null, null, null));
        }
        return List.copyOf(keys.values());
    }

    private static AiKeyResponse response(
            AiServiceKeys.Key key, AiKeyGroup group, List<AiKeyUsageRow> rows, boolean reachable) {
        AiUsageFigures today = AiUsageFigures.NONE;
        AiUsageFigures total = AiUsageFigures.NONE;
        for (AiKeyUsageRow row : rows) {
            if (row.keyId().equals(key.id())) {
                today = today.plus(row.today());
                total = total.plus(row.total());
            }
        }
        return new AiKeyResponse(
                key.id(),
                group,
                key.last4(),
                reachable ? stateOf(key.state()) : AiKeyState.UNKNOWN,
                key.lastUsedAt(),
                key.lastErrorAt(),
                key.lastError(),
                usage(today),
                usage(total));
    }

    /**
     * The OpenRouter key with the credit and what each model spent, every OpenRouter key counted so far together: a
     * key replaced by a new one is still the same models' spending.
     */
    private static AiOpenRouterResponse openRouter(
            AiKeyResponse key, AiServiceKeys.OpenRouterBalance balance, List<AiKeyUsageRow> rows) {
        Map<String, AiKeyUsageRow> models = new LinkedHashMap<>();
        for (AiKeyUsageRow row : rows) {
            if (row.keyId().startsWith("openrouter:")) {
                models.merge(
                        row.model(),
                        row,
                        (was, more) -> new AiKeyUsageRow(
                                was.keyId(),
                                was.model(),
                                was.today().plus(more.today()),
                                was.total().plus(more.total())));
            }
        }
        List<AiModelUsageResponse> byModel = models.values().stream()
                .sorted(Comparator.comparingLong(
                                (AiKeyUsageRow row) -> row.total().calls())
                        .reversed()
                        .thenComparing(AiKeyUsageRow::model))
                .map(row -> new AiModelUsageResponse(row.model(), usage(row.today()), usage(row.total())))
                .toList();
        if (balance == null) {
            return new AiOpenRouterResponse(key, null, null, null, null, null, null, null, null, byModel);
        }
        return new AiOpenRouterResponse(
                key,
                balance.totalCredits(),
                balance.totalUsage(),
                balance.keyLimit(),
                balance.keyLimitRemaining(),
                balance.keyLimitReset(),
                balance.keyUsageDaily(),
                balance.keyUsageMonthly(),
                balance.keyExpiresAt(),
                byModel);
    }

    private static AiUsageResponse usage(AiUsageFigures figures) {
        return new AiUsageResponse(figures.calls(), figures.inputTokens(), figures.outputTokens(), figures.cost());
    }

    /** The group the AI Service names, or {@code null} for one this backend does not know, which is left out. */
    private static AiKeyGroup groupOf(String group) {
        try {
            return AiKeyGroup.valueOf(group.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static AiKeyState stateOf(String state) {
        try {
            return AiKeyState.valueOf(state);
        } catch (IllegalArgumentException e) {
            return AiKeyState.UNKNOWN;
        }
    }
}

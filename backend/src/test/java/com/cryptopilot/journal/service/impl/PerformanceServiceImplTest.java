package com.cryptopilot.journal.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.billing.EntitlementApi;
import com.cryptopilot.billing.model.enums.Feature;
import com.cryptopilot.journal.dto.request.PerformanceFilterRequest;
import com.cryptopilot.journal.dto.response.PerformanceBreakdownResponse;
import com.cryptopilot.journal.dto.response.PerformanceInsightsResponse;
import com.cryptopilot.journal.dto.response.PerformanceSummaryResponse;
import com.cryptopilot.journal.model.AfterLossFigures;
import com.cryptopilot.journal.model.InsightGroup;
import com.cryptopilot.journal.model.InsightLeak;
import com.cryptopilot.journal.model.PerformanceCounts;
import com.cryptopilot.journal.model.PerformanceFilter;
import com.cryptopilot.journal.model.PerformanceGroup;
import com.cryptopilot.journal.model.PerformanceInsightFigures;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceLessonCode;
import com.cryptopilot.journal.repository.PerformanceQueryRepository;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.trading.StrategyCatalog;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The default end of a period at an instant when UTC and UTC+7 are on different days, and the plan gate of the
 * insights.
 *
 * <p>Rule: UC-25; CR-08; D-58, D-169.
 */
class PerformanceServiceImplTest {

    /** Still the 29th in UTC, already the 30th in UTC+7. */
    private static final Instant LATE = Instant.parse("2026-09-29T17:30:00Z");

    private static final PerformanceFilterRequest NO_FILTERS =
            new PerformanceFilterRequest(null, null, null, null, null, null);

    @Test
    void UC25_defaultEnd_isTomorrowInUtcPlus7NotInUtc() {
        PerformanceQueryRepository statistics = mock(PerformanceQueryRepository.class);
        when(statistics.counts(any()))
                .thenReturn(
                        new PerformanceCounts(0, 0, 0, 0, null, BigDecimal.ZERO, 0, BigDecimal.ZERO, BigDecimal.ZERO));
        PerformanceServiceImpl service = new PerformanceServiceImpl(
                statistics,
                mock(EntitlementApi.class),
                mock(MarketApi.class),
                mock(StrategyCatalog.class),
                mock(SystemSettingApi.class),
                Clock.fixed(LATE, ZoneOffset.UTC));

        PerformanceSummaryResponse summary = service.summary(UUID.randomUUID(), NO_FILTERS);

        assertThat(summary.to()).isEqualTo(LocalDate.parse("2026-10-01"));
        ArgumentCaptor<PerformanceFilter> filter = ArgumentCaptor.forClass(PerformanceFilter.class);
        verify(statistics).counts(filter.capture());
        assertThat(filter.getValue().to()).isEqualTo(Instant.parse("2026-09-30T17:00:00Z"));
    }

    @Test
    void UC25_byCoin_labelsAPairThatCannotBeFoundWithNull() {
        UUID pair = UUID.randomUUID();
        PerformanceCounts counts =
                new PerformanceCounts(1, 1, 0, 0, BigDecimal.ONE, BigDecimal.ONE, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        PerformanceQueryRepository statistics = mock(PerformanceQueryRepository.class);
        when(statistics.byPair(any())).thenReturn(List.of(new PerformanceGroup(pair.toString(), counts, null, null)));
        MarketApi market = mock(MarketApi.class);
        when(market.pairListings(any())).thenReturn(List.of());
        PerformanceServiceImpl service = new PerformanceServiceImpl(
                statistics,
                mock(EntitlementApi.class),
                market,
                mock(StrategyCatalog.class),
                mock(SystemSettingApi.class),
                Clock.fixed(LATE, ZoneOffset.UTC));

        List<PerformanceBreakdownResponse> rows = service.byCoin(UUID.randomUUID(), NO_FILTERS);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).key()).isEqualTo(pair.toString());
        assertThat(rows.get(0).label()).isNull();
    }

    @Test
    void D169_insightsWithoutAdvancedPerformance_showTheVerdictAndTheFirstLessonOnly() {
        UUID trader = UUID.randomUUID();
        EntitlementApi entitlements = mock(EntitlementApi.class);
        when(entitlements.hasFeature(trader, Feature.ADVANCED_PERFORMANCE)).thenReturn(false);

        PerformanceInsightsResponse insights = insightsService(entitlements).insights(trader, NO_FILTERS);

        assertThat(insights.verdict().trades()).isEqualTo(25);
        assertThat(insights.verdict().minTrades()).isEqualTo(20);
        assertThat(insights.verdict().enoughTrades()).isTrue();
        assertThat(insights.leaks()).isNull();
        assertThat(insights.discipline()).isNull();
        assertThat(insights.lessons()).singleElement().satisfies(lesson -> assertThat(lesson.code())
                .isEqualTo(PerformanceLessonCode.NO_STOP_LOSS));
        assertThat(insights.lessonsHidden()).isEqualTo(1);
        assertThat(insights.lessonMinTrades()).isEqualTo(5);
    }

    @Test
    void D169_insightsWithAdvancedPerformance_showEverything() {
        UUID trader = UUID.randomUUID();
        EntitlementApi entitlements = mock(EntitlementApi.class);
        when(entitlements.hasFeature(trader, Feature.ADVANCED_PERFORMANCE)).thenReturn(true);

        PerformanceInsightsResponse insights = insightsService(entitlements).insights(trader, NO_FILTERS);

        assertThat(insights.leaks()).isNotNull();
        assertThat(insights.leaks().lossBeyondStop().amount()).isEqualByComparingTo("30");
        assertThat(insights.discipline().breaches())
                .extracting(breach -> breach.breach())
                .containsExactly(PerformanceBreach.values());
        assertThat(insights.lessons())
                .extracting(lesson -> lesson.code())
                .containsExactly(PerformanceLessonCode.NO_STOP_LOSS, PerformanceLessonCode.LOSS_BEYOND_STOP);
        assertThat(insights.lessonsHidden()).isZero();
    }

    /** 25 trades; 5 without a stop lost 40; 5 lost 30 beyond their stop. */
    private static PerformanceServiceImpl insightsService(EntitlementApi entitlements) {
        InsightGroup none = new InsightGroup(0, 0, 0, null, BigDecimal.ZERO, 0, null, BigDecimal.ZERO, BigDecimal.ZERO);
        Map<PerformanceBreach, InsightGroup> breaches = new EnumMap<>(PerformanceBreach.class);
        for (PerformanceBreach breach : PerformanceBreach.values()) {
            breaches.put(breach, none);
        }
        breaches.put(
                PerformanceBreach.NO_STOP_LOSS,
                new InsightGroup(
                        5, 0, 5, BigDecimal.ZERO, new BigDecimal("-40"), 0, null, BigDecimal.ZERO, BigDecimal.ZERO));
        InsightGroup all = new InsightGroup(
                25,
                10,
                15,
                new BigDecimal("0.4"),
                new BigDecimal("-70"),
                20,
                new BigDecimal("-0.1"),
                new BigDecimal("200"),
                new BigDecimal("-30"));
        InsightLeak noLeak = new InsightLeak(0, BigDecimal.ZERO, BigDecimal.ZERO);
        PerformanceQueryRepository statistics = mock(PerformanceQueryRepository.class);
        when(statistics.insights(any(), eq(new BigDecimal("0.1")), eq(60)))
                .thenReturn(new PerformanceInsightFigures(
                        all,
                        new BigDecimal("1.2"),
                        new BigDecimal("-0.9"),
                        noLeak,
                        new InsightLeak(5, new BigDecimal("30"), new BigDecimal("3")),
                        noLeak,
                        BigDecimal.ONE,
                        BigDecimal.ZERO,
                        none,
                        all,
                        breaches,
                        new AfterLossFigures(none, all, null, null)));
        SystemSettingApi settings = mock(SystemSettingApi.class);
        when(settings.decimal(PerformanceServiceImpl.LATE_ENTRY_R)).thenReturn(new BigDecimal("0.1"));
        when(settings.integer(PerformanceServiceImpl.MIN_TRADES)).thenReturn(20);
        when(settings.integer(PerformanceServiceImpl.LESSON_MIN_TRADES)).thenReturn(5);
        when(settings.integer(PerformanceServiceImpl.AFTER_LOSS_MINUTES)).thenReturn(60);
        return new PerformanceServiceImpl(
                statistics,
                entitlements,
                mock(MarketApi.class),
                mock(StrategyCatalog.class),
                settings,
                Clock.fixed(LATE, ZoneOffset.UTC));
    }

    /** Risk 15 after a loss against 10 otherwise: 1.5; without a mean on either side, no ratio. */
    @Test
    void D172_theRiskRatioAfterALoss_comparesTheMeans() {
        InsightGroup none = new InsightGroup(0, 0, 0, null, BigDecimal.ZERO, 0, null, BigDecimal.ZERO, BigDecimal.ZERO);

        assertThat(PerformanceServiceImpl.afterLoss(
                                new AfterLossFigures(none, none, new BigDecimal("15"), BigDecimal.TEN), 60)
                        .riskRatio())
                .isEqualByComparingTo("1.5");
        assertThat(PerformanceServiceImpl.afterLoss(new AfterLossFigures(none, none, null, BigDecimal.TEN), 60)
                        .riskRatio())
                .isNull();
        assertThat(PerformanceServiceImpl.afterLoss(
                                new AfterLossFigures(none, none, BigDecimal.ONE, BigDecimal.ZERO), 30)
                        .windowMinutes())
                .isEqualTo(30);
    }
}

package com.cryptopilot.journal.service.impl;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.billing.EntitlementApi;
import com.cryptopilot.billing.model.enums.Feature;
import com.cryptopilot.journal.dto.request.PerformanceFilterRequest;
import com.cryptopilot.journal.dto.response.EquityPointResponse;
import com.cryptopilot.journal.dto.response.InsightAfterLossResponse;
import com.cryptopilot.journal.dto.response.InsightBreachResponse;
import com.cryptopilot.journal.dto.response.InsightDisciplineResponse;
import com.cryptopilot.journal.dto.response.InsightEdgeResponse;
import com.cryptopilot.journal.dto.response.InsightEdgesResponse;
import com.cryptopilot.journal.dto.response.InsightGroupResponse;
import com.cryptopilot.journal.dto.response.InsightLeakResponse;
import com.cryptopilot.journal.dto.response.InsightLeaksResponse;
import com.cryptopilot.journal.dto.response.InsightLessonResponse;
import com.cryptopilot.journal.dto.response.InsightPreviousResponse;
import com.cryptopilot.journal.dto.response.InsightVerdictResponse;
import com.cryptopilot.journal.dto.response.PerformanceAdvancedResponse;
import com.cryptopilot.journal.dto.response.PerformanceBreakdownResponse;
import com.cryptopilot.journal.dto.response.PerformanceInsightsResponse;
import com.cryptopilot.journal.dto.response.PerformanceSummaryResponse;
import com.cryptopilot.journal.model.AfterLossFigures;
import com.cryptopilot.journal.model.InsightGroup;
import com.cryptopilot.journal.model.InsightLeak;
import com.cryptopilot.journal.model.PerformanceCounts;
import com.cryptopilot.journal.model.PerformanceDetail;
import com.cryptopilot.journal.model.PerformanceFilter;
import com.cryptopilot.journal.model.PerformanceGroup;
import com.cryptopilot.journal.model.PerformanceInsightFigures;
import com.cryptopilot.journal.model.PerformanceLesson;
import com.cryptopilot.journal.model.TradePeriod;
import com.cryptopilot.journal.model.enums.InsightDimension;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import com.cryptopilot.journal.repository.PerformanceQueryRepository;
import com.cryptopilot.journal.service.PerformanceService;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.PairListing;
import com.cryptopilot.trading.StrategyCatalog;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Answers SCR-23: resolves the period with {@link TradePeriods}, applies the plan gate at request time and names the
 * groups; the figures come from SQL. A period without {@code from} starts at the first trade.
 *
 * <p>Rule: SRS 3.6.3; UC-25; BR-41, BR-42, BR-62, BR-69; CR-08; D-58, D-59, D-169, D-172.
 */
@Service
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class PerformanceServiceImpl implements PerformanceService {

    private static final String UNASSIGNED = "Unassigned";

    /** BR-69's threshold of a late entry, read for the insights' LATE_ENTRY breach (D-169). */
    static final String LATE_ENTRY_R = "ENTRY_DEVIATION_CONFIRM_R";

    static final String MIN_TRADES = "PERFORMANCE_MIN_TRADES";

    static final String LESSON_MIN_TRADES = "PERFORMANCE_LESSON_MIN_TRADES";

    /** How soon after a loss an entry counts as made after it (D-172). */
    static final String AFTER_LOSS_MINUTES = "PERFORMANCE_AFTER_LOSS_MINUTES";

    /** The scale of the risk ratio after a loss, that of the statistics. */
    private static final int RATIO_SCALE = 8;

    /** The lessons a plan without ADVANCED_PERFORMANCE sees (D-169 (4)). */
    private static final int FREE_LESSONS = 1;

    private final PerformanceQueryRepository statistics;
    private final EntitlementApi entitlements;
    private final MarketApi market;
    private final StrategyCatalog strategies;
    private final SystemSettingApi settings;
    private final Clock clock;

    @Override
    public PerformanceSummaryResponse summary(UUID userId, PerformanceFilterRequest request) {
        TradePeriod period = TradePeriods.resolve(request.from(), request.to(), clock);
        PerformanceFilter filter = filter(userId, request, period);
        if (!entitlements.hasFeature(userId, Feature.ADVANCED_PERFORMANCE)) {
            return summary(period.from(), period.to(), statistics.counts(filter), null);
        }
        PerformanceDetail detail = statistics.detail(filter);
        return summary(period.from(), period.to(), detail.counts(), advanced(detail));
    }

    @Override
    public List<PerformanceBreakdownResponse> byCoin(UUID userId, PerformanceFilterRequest request) {
        List<PerformanceGroup> groups = statistics.byPair(gated(userId, request));
        List<UUID> pairIds =
                groups.stream().map(group -> UUID.fromString(group.key())).toList();
        Map<String, String> symbols = market.pairListings(pairIds).stream()
                .collect(Collectors.toMap(pair -> pair.pairId().toString(), PairListing::symbol));
        return breakdown(groups, symbols::get);
    }

    @Override
    public List<PerformanceBreakdownResponse> byStrategy(UUID userId, PerformanceFilterRequest request) {
        List<PerformanceGroup> groups = statistics.byStrategy(gated(userId, request));
        List<UUID> strategyIds = groups.stream()
                .map(PerformanceGroup::key)
                .filter(Objects::nonNull)
                .map(UUID::fromString)
                .toList();
        Map<UUID, String> names = strategies.names(strategyIds);
        return breakdown(groups, key -> key == null ? UNASSIGNED : names.getOrDefault(UUID.fromString(key), key));
    }

    @Override
    public List<PerformanceBreakdownResponse> byMarket(UUID userId, PerformanceFilterRequest request) {
        return breakdown(statistics.byMarket(gated(userId, request)), Function.identity());
    }

    @Override
    public PerformanceInsightsResponse insights(UUID userId, PerformanceFilterRequest request) {
        return insights(userId, request, entitlements.hasFeature(userId, Feature.ADVANCED_PERFORMANCE));
    }

    @Override
    public PerformanceInsightsResponse fullInsights(UUID userId, PerformanceFilterRequest request) {
        return insights(userId, request, true);
    }

    private PerformanceInsightsResponse insights(UUID userId, PerformanceFilterRequest request, boolean full) {
        TradePeriod period = TradePeriods.resolve(request.from(), request.to(), clock);
        PerformanceFilter filter = filter(userId, request, period);
        BigDecimal lateEntryR = settings.decimal(LATE_ENTRY_R);
        int afterLossMinutes = settings.integer(AFTER_LOSS_MINUTES);
        PerformanceInsightFigures figures = statistics.insights(filter, lateEntryR, afterLossMinutes);
        int minTrades = settings.integer(MIN_TRADES);
        int lessonMinTrades = settings.integer(LESSON_MIN_TRADES);
        List<InsightLessonResponse> lessons = PerformanceLessons.draw(figures, lessonMinTrades).stream()
                .map(PerformanceServiceImpl::lesson)
                .toList();
        InsightVerdictResponse verdict = verdict(figures, minTrades);
        if (!full) {
            List<InsightLessonResponse> shown =
                    lessons.stream().limit(FREE_LESSONS).toList();
            return new PerformanceInsightsResponse(
                    period.from(),
                    period.to(),
                    verdict,
                    null,
                    null,
                    shown,
                    lessonMinTrades,
                    lessons.size() - shown.size(),
                    null,
                    null,
                    null);
        }
        return new PerformanceInsightsResponse(
                period.from(),
                period.to(),
                verdict,
                leaks(figures),
                discipline(figures),
                lessons,
                lessonMinTrades,
                0,
                previous(userId, request, period, lateEntryR, afterLossMinutes, minTrades),
                afterLoss(figures.afterLoss(), afterLossMinutes),
                edges(filter));
    }

    /**
     * The verdict of the period of the same length that ends where {@code period} starts, or {@code null} when the
     * period has no start (D-169 (1)).
     */
    private InsightPreviousResponse previous(
            UUID userId,
            PerformanceFilterRequest request,
            TradePeriod period,
            BigDecimal lateEntryR,
            int afterLossMinutes,
            int minTrades) {
        if (period.from() == null) {
            return null;
        }
        LocalDate from = period.from().minusDays(ChronoUnit.DAYS.between(period.from(), period.to()));
        TradePeriod before = TradePeriods.resolve(from, period.from(), clock);
        PerformanceInsightFigures figures =
                statistics.insights(filter(userId, request, before), lateEntryR, afterLossMinutes);
        return new InsightPreviousResponse(before.from(), before.to(), verdict(figures, minTrades));
    }

    private InsightEdgesResponse edges(PerformanceFilter filter) {
        Map<InsightDimension, List<InsightEdgeResponse>> edges = new EnumMap<>(InsightDimension.class);
        for (InsightDimension dimension : InsightDimension.values()) {
            edges.put(
                    dimension,
                    statistics.edges(filter, dimension, TradePeriods.ZONE_NAME).stream()
                            .map(edge -> new InsightEdgeResponse(edge.key(), group(edge.figures())))
                            .toList());
        }
        return new InsightEdgesResponse(
                edges.get(InsightDimension.SETUP_SCORE),
                edges.get(InsightDimension.DIRECTION),
                edges.get(InsightDimension.TIMEFRAME),
                edges.get(InsightDimension.HOUR));
    }

    /** The after-loss comparison; the ratio is {@code null} when either mean is missing or the second is 0. */
    static InsightAfterLossResponse afterLoss(AfterLossFigures figures, int windowMinutes) {
        BigDecimal after = figures.averageRiskAfterLoss();
        BigDecimal otherwise = figures.averageRiskOtherwise();
        BigDecimal ratio = after == null || otherwise == null || otherwise.signum() == 0
                ? null
                : after.divide(otherwise, RATIO_SCALE, RoundingMode.HALF_UP);
        return new InsightAfterLossResponse(
                windowMinutes, group(figures.soonAfterLoss()), group(figures.otherTrades()), after, otherwise, ratio);
    }

    @Override
    public List<EquityPointResponse> equityCurve(UUID userId, PerformanceFilterRequest request) {
        return statistics.equityCurve(gated(userId, request), TradePeriods.ZONE_NAME).stream()
                .map(point ->
                        new EquityPointResponse(point.day(), point.trades(), point.netPnl(), point.cumulativeNetPnl()))
                .toList();
    }

    private PerformanceFilter gated(UUID userId, PerformanceFilterRequest request) {
        entitlements.requireFeature(userId, Feature.ADVANCED_PERFORMANCE);
        return filter(userId, request, TradePeriods.resolve(request.from(), request.to(), clock));
    }

    private static PerformanceFilter filter(UUID userId, PerformanceFilterRequest request, TradePeriod period) {
        return new PerformanceFilter(
                userId,
                period.start(),
                period.end(),
                request.market() != null ? request.market() : PerformanceMarket.ALL,
                request.source() != null ? request.source() : PerformanceSource.SIMULATED,
                request.pairId(),
                request.strategyId());
    }

    private static PerformanceSummaryResponse summary(
            LocalDate from, LocalDate to, PerformanceCounts counts, PerformanceAdvancedResponse advanced) {
        return new PerformanceSummaryResponse(
                from,
                to,
                counts.trades(),
                counts.wins(),
                counts.losses(),
                counts.breakeven(),
                counts.winRate(),
                counts.totalNetPnl(),
                counts.provisionalTrades(),
                counts.totalFees(),
                counts.totalFunding(),
                advanced);
    }

    private static PerformanceAdvancedResponse advanced(PerformanceDetail detail) {
        return new PerformanceAdvancedResponse(
                detail.averageWin(),
                detail.averageLoss(),
                detail.profitFactor(),
                detail.averagePlannedRiskReward(),
                detail.averageRealizedR(),
                detail.tradesWithR(),
                detail.largestWin(),
                detail.largestLoss(),
                detail.maxConsecutiveLosses(),
                detail.maxDrawdown(),
                detail.averageEntryDeviationR(),
                detail.costOfLateEntryR(),
                detail.averageMaeR(),
                detail.averageMfeR());
    }

    private static InsightVerdictResponse verdict(PerformanceInsightFigures figures, int minTrades) {
        InsightGroup all = figures.all();
        return new InsightVerdictResponse(
                all.trades(),
                all.tradesWithR(),
                minTrades,
                all.trades() >= minTrades,
                all.winRate(),
                figures.averageWinR(),
                figures.averageLossR(),
                all.expectancyR(),
                all.netPnl());
    }

    private static InsightLeaksResponse leaks(PerformanceInsightFigures figures) {
        return new InsightLeaksResponse(
                figures.all().netPnl(),
                leak(figures.lateEntry()),
                leak(figures.lossBeyondStop()),
                leak(figures.givebackBeforeManualClose()),
                figures.totalFees(),
                figures.totalFunding());
    }

    private static InsightLeakResponse leak(InsightLeak leak) {
        return new InsightLeakResponse(leak.trades(), leak.amount(), leak.r());
    }

    private static InsightDisciplineResponse discipline(PerformanceInsightFigures figures) {
        List<InsightBreachResponse> breaches = Arrays.stream(PerformanceBreach.values())
                .map(breach -> new InsightBreachResponse(
                        breach, group(figures.breaches().get(breach))))
                .toList();
        return new InsightDisciplineResponse(group(figures.asPlanned()), group(figures.offPlan()), breaches);
    }

    private static InsightGroupResponse group(InsightGroup group) {
        return new InsightGroupResponse(
                group.trades(),
                group.wins(),
                group.losses(),
                group.winRate(),
                group.netPnl(),
                group.tradesWithR(),
                group.expectancyR());
    }

    private static InsightLessonResponse lesson(PerformanceLesson lesson) {
        return new InsightLessonResponse(
                lesson.code(),
                lesson.trades(),
                lesson.expectancyR(),
                lesson.baseline(),
                lesson.baselineR(),
                lesson.impactR(),
                lesson.impactAmount());
    }

    private static List<PerformanceBreakdownResponse> breakdown(
            List<PerformanceGroup> groups, Function<String, String> label) {
        return groups.stream()
                .map(group -> new PerformanceBreakdownResponse(
                        group.key(),
                        label.apply(group.key()),
                        group.counts().trades(),
                        group.counts().wins(),
                        group.counts().losses(),
                        group.counts().breakeven(),
                        group.counts().winRate(),
                        group.counts().totalNetPnl(),
                        group.profitFactor(),
                        group.averageRealizedR()))
                .toList();
    }
}

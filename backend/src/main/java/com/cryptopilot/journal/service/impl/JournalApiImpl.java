package com.cryptopilot.journal.service.impl;

import com.cryptopilot.journal.JournalApi;
import com.cryptopilot.journal.PerformanceDigest;
import com.cryptopilot.journal.PerformanceReviewFacts;
import com.cryptopilot.journal.PerformanceReviewQuery;
import com.cryptopilot.journal.PlanOutcome;
import com.cryptopilot.journal.dto.request.PerformanceFilterRequest;
import com.cryptopilot.journal.dto.response.InsightAfterLossResponse;
import com.cryptopilot.journal.dto.response.InsightBreachResponse;
import com.cryptopilot.journal.dto.response.InsightDisciplineResponse;
import com.cryptopilot.journal.dto.response.InsightEdgeResponse;
import com.cryptopilot.journal.dto.response.InsightEdgesResponse;
import com.cryptopilot.journal.dto.response.InsightGroupResponse;
import com.cryptopilot.journal.dto.response.InsightLeaksResponse;
import com.cryptopilot.journal.dto.response.InsightPreviousResponse;
import com.cryptopilot.journal.dto.response.InsightVerdictResponse;
import com.cryptopilot.journal.dto.response.PerformanceInsightsResponse;
import com.cryptopilot.journal.entity.TradingJournal;
import com.cryptopilot.journal.model.PerformanceCounts;
import com.cryptopilot.journal.model.PerformanceDetail;
import com.cryptopilot.journal.model.PerformanceFilter;
import com.cryptopilot.journal.model.TradePeriod;
import com.cryptopilot.journal.model.enums.InsightDimension;
import com.cryptopilot.journal.model.enums.PerformanceBreach;
import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import com.cryptopilot.journal.repository.PerformanceQueryRepository;
import com.cryptopilot.journal.repository.TradingJournalRepository;
import com.cryptopilot.journal.service.PerformanceService;
import com.cryptopilot.trading.TradeNetPnl;
import com.cryptopilot.trading.model.enums.PositionStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Reads the digest with the statement of the SCR-23 dashboard, over the dashboard's default trades (every market,
 * simulated, from the first trade to the end of today), so the AI Assistant explains the figures the Trader sees there.
 * The repository is read directly rather than through {@code PerformanceService.summary}, whose full metrics depend on
 * {@code ADVANCED_PERFORMANCE}: the assistant's own gate is {@code AI_PERFORMANCE_CONTEXT}, checked by the caller.
 *
 * <p>Rule: BR-42, BR-51, BR-62, BR-70; SRS 3.6.3; D-58, D-111.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class JournalApiImpl implements JournalApi {

    private final PerformanceQueryRepository statistics;
    private final TradingJournalRepository journal;
    private final PerformanceService performance;
    private final Clock clock;

    @Override
    public PerformanceReviewFacts performanceReviewFacts(UUID userId, PerformanceReviewQuery query) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(query, "query");
        PerformanceInsightsResponse insights = performance.fullInsights(
                userId,
                new PerformanceFilterRequest(
                        query.from(), query.to(), query.market(), query.source(), query.pairId(), query.strategyId()));
        InsightVerdictResponse verdict = insights.verdict();
        InsightLeaksResponse leaks = insights.leaks();
        InsightDisciplineResponse discipline = insights.discipline();
        Map<PerformanceBreach, PerformanceReviewFacts.Group> breaches = new EnumMap<>(PerformanceBreach.class);
        for (InsightBreachResponse breach : discipline.breaches()) {
            breaches.put(breach.breach(), group(breach.figures()));
        }
        return new PerformanceReviewFacts(
                verdict.trades(),
                verdict.tradesWithR(),
                verdict.enoughTrades(),
                verdict.winRate(),
                verdict.averageWinR(),
                verdict.averageLossR(),
                verdict.expectancyR(),
                verdict.totalNetPnl(),
                leaks.lateEntry().amount(),
                leaks.lossBeyondStop().amount(),
                leaks.givebackBeforeManualClose().amount(),
                leaks.fees(),
                leaks.funding(),
                group(discipline.asPlanned()),
                group(discipline.offPlan()),
                breaches,
                insights.lessons().stream()
                        .map(lesson -> new PerformanceReviewFacts.Lesson(
                                lesson.code(), lesson.trades(), lesson.impactAmount(), lesson.impactR()))
                        .toList(),
                verdict.minTrades(),
                insights.lessonMinTrades(),
                afterLoss(insights.afterLoss()),
                previous(insights.previous()),
                edges(insights.edges(), insights.lessonMinTrades()));
    }

    private static PerformanceReviewFacts.AfterLoss afterLoss(InsightAfterLossResponse afterLoss) {
        if (afterLoss == null) {
            return null;
        }
        return new PerformanceReviewFacts.AfterLoss(
                afterLoss.windowMinutes(),
                group(afterLoss.soonAfterLoss()),
                group(afterLoss.otherTrades()),
                afterLoss.riskRatio());
    }

    private static PerformanceReviewFacts.Previous previous(InsightPreviousResponse previous) {
        if (previous == null) {
            return null;
        }
        InsightVerdictResponse verdict = previous.verdict();
        return new PerformanceReviewFacts.Previous(verdict.trades(), verdict.winRate(), verdict.expectancyR());
    }

    /** The edge groups large enough to mean something: those of at least {@code minTrades} trades (D-173 (3)). */
    private static List<PerformanceReviewFacts.Edge> edges(InsightEdgesResponse edges, int minTrades) {
        if (edges == null) {
            return List.of();
        }
        List<PerformanceReviewFacts.Edge> kept = new ArrayList<>();
        addEdges(kept, InsightDimension.SETUP_SCORE, edges.setupScore(), minTrades);
        addEdges(kept, InsightDimension.DIRECTION, edges.direction(), minTrades);
        addEdges(kept, InsightDimension.TIMEFRAME, edges.timeframe(), minTrades);
        addEdges(kept, InsightDimension.HOUR, edges.hour(), minTrades);
        return kept;
    }

    private static void addEdges(
            List<PerformanceReviewFacts.Edge> kept,
            InsightDimension dimension,
            List<InsightEdgeResponse> groups,
            int minTrades) {
        for (InsightEdgeResponse edge : groups) {
            if (edge.figures().trades() >= minTrades) {
                kept.add(new PerformanceReviewFacts.Edge(dimension, edge.key(), group(edge.figures())));
            }
        }
    }

    private static PerformanceReviewFacts.Group group(InsightGroupResponse group) {
        return new PerformanceReviewFacts.Group(group.trades(), group.winRate(), group.expectancyR(), group.netPnl());
    }

    @Override
    public PerformanceDigest performanceDigest(UUID userId) {
        Objects.requireNonNull(userId, "userId");
        TradePeriod period = TradePeriods.resolve(null, null, clock);
        PerformanceDetail detail = statistics.detail(new PerformanceFilter(
                userId, period.start(), period.end(), PerformanceMarket.ALL, PerformanceSource.SIMULATED, null, null));
        PerformanceCounts counts = detail.counts();
        return new PerformanceDigest(
                counts.trades(),
                counts.wins(),
                counts.losses(),
                counts.breakeven(),
                counts.winRate(),
                counts.totalNetPnl(),
                counts.totalFees(),
                counts.totalFunding(),
                counts.provisionalTrades(),
                detail.profitFactor(),
                detail.averageRealizedR(),
                detail.tradesWithR(),
                detail.averageEntryDeviationR(),
                detail.costOfLateEntryR(),
                detail.averageMaeR(),
                detail.averageMfeR());
    }

    /**
     * The outcome of each filled plan, with the realized R of the trade detail and of the learning data (net P/L over
     * the planned risk, a missing fee counted as 0), so a shared plan shows the figure its owner sees in the journal.
     *
     * <p>Rule: BR-38, BR-42; D-139, D-165 (3).
     */
    @Override
    public Map<UUID, PlanOutcome> planOutcomes(Collection<UUID> planIds) {
        if (planIds.isEmpty()) {
            return Map.of();
        }
        return journal.findAllByPlanIdIn(Set.copyOf(planIds)).stream()
                .map(JournalApiImpl::outcomeOf)
                .collect(Collectors.toUnmodifiableMap(PlanOutcome::planId, Function.identity()));
    }

    static PlanOutcome outcomeOf(TradingJournal record) {
        boolean closed = record.getStatus() == PositionStatus.CLOSED;
        BigDecimal realizedR = closed && record.getRealizedPnl() != null
                ? LearningFigures.rMultiple(
                        TradeNetPnl.of(
                                record.getRealizedPnl(),
                                Objects.requireNonNullElse(record.getFeeAmount(), BigDecimal.ZERO),
                                record.getFundingFeeAmount()),
                        record.getRiskAmount())
                : null;
        return new PlanOutcome(
                record.getPlanId(),
                record.getStatus(),
                closed ? record.getCloseReason() : null,
                record.getEntryTime(),
                closed ? record.getExitTime() : null,
                realizedR,
                record.isStopWidened(),
                record.getLevelChangeCount(),
                record.isExcludedFromStats());
    }
}

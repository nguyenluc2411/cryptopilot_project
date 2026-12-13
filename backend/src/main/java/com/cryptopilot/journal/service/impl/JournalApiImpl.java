package com.cryptopilot.journal.service.impl;

import com.cryptopilot.journal.JournalApi;
import com.cryptopilot.journal.PerformanceDigest;
import com.cryptopilot.journal.PlanOutcome;
import com.cryptopilot.journal.entity.TradingJournal;
import com.cryptopilot.journal.model.PerformanceCounts;
import com.cryptopilot.journal.model.PerformanceDetail;
import com.cryptopilot.journal.model.PerformanceFilter;
import com.cryptopilot.journal.model.TradePeriod;
import com.cryptopilot.journal.model.enums.PerformanceMarket;
import com.cryptopilot.journal.model.enums.PerformanceSource;
import com.cryptopilot.journal.repository.PerformanceQueryRepository;
import com.cryptopilot.journal.repository.TradingJournalRepository;
import com.cryptopilot.trading.TradeNetPnl;
import com.cryptopilot.trading.model.enums.PositionStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.Collection;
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
    private final Clock clock;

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

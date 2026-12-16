package com.cryptopilot.community.service.impl;

import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.community.dto.response.SharedPlanOutcomeResponse;
import com.cryptopilot.community.dto.response.SharedPlanRecordResponse;
import com.cryptopilot.community.dto.response.SharedPlanResponse;
import com.cryptopilot.community.entity.ForumPost;
import com.cryptopilot.community.model.PlanShare;
import com.cryptopilot.community.model.PlanSnapshot;
import com.cryptopilot.community.model.enums.PostSentiment;
import com.cryptopilot.community.model.enums.PostStatus;
import com.cryptopilot.community.model.enums.SharedPlanState;
import com.cryptopilot.community.model.enums.SharedWhen;
import com.cryptopilot.community.repository.ForumPostRepository;
import com.cryptopilot.journal.JournalApi;
import com.cryptopilot.journal.PlanOutcome;
import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.PairCoins;
import com.cryptopilot.market.PairListing;
import com.cryptopilot.trading.SharedPlan;
import com.cryptopilot.trading.TradingPlanApi;
import com.cryptopilot.trading.model.enums.CloseReason;
import com.cryptopilot.trading.model.enums.Direction;
import com.cryptopilot.trading.model.enums.PlanStatus;
import com.cryptopilot.trading.model.enums.PositionStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shares a Trader's plan in a post and shows it on the community screens (D-165).
 *
 * <p>When a post is written, the plan is read through {@link TradingPlanApi}, which answers MSG41 for a plan that is
 * not the caller's; a DRAFT plan and a plan another post already shares are refused with MSG66. What the plan shows is
 * kept as a frozen snapshot with no amount in it.
 *
 * <p>When posts are shown, the outcome of their plans is read through {@link TradingPlanApi} and {@link JournalApi},
 * once per page and never stored, so it always matches the journal: a funding correction or an exclusion from the
 * statistics shows on the next read.
 *
 * <p>Rule: UC-26, UC-27; BR-42; D-165; A-69.
 *
 * <p>Reference: Fowler, M. (2002). <i>Patterns of Enterprise Application Architecture</i>. Addison-Wesley, "Serialized
 * LOB" (the snapshot).
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class SharedPlans {

    /** Decimal places of the realized R a post shows. */
    static final int R_SCALE = 2;

    private final TradingPlanApi plans;
    private final JournalApi journal;
    private final MarketApi market;
    private final ForumPostRepository posts;
    private final JsonMapper json;

    /**
     * Checks that {@code author} may share {@code planId} and takes what it shows now.
     *
     * @throws com.cryptopilot.common.exception.ResourceNotFoundException MSG41 for a plan that is not the author's
     * @throws BusinessException {@code PLAN_NOT_SHAREABLE} (MSG66) for a DRAFT plan, {@code PLAN_ALREADY_SHARED}
     *     (MSG66) when a post that is not deleted shares it
     */
    PlanShare prepare(UUID author, UUID planId) {
        SharedPlan plan = plans.sharedPlan(author, planId);
        if (plan.status() == PlanStatus.DRAFT) {
            throw new BusinessException(ErrorCode.PLAN_NOT_SHAREABLE, "plan " + planId + " is a draft");
        }
        requireNotShared(planId);
        String symbol = market.pairListings(List.of(plan.pairId())).stream()
                .findFirst()
                .map(PairListing::symbol)
                .orElse(null);
        UUID baseCoin = market.pairCoins(plan.pairId())
                .map(PairCoins::base)
                .map(coin -> coin.coinId())
                .orElse(null);
        PlanSnapshot snapshot = new PlanSnapshot(
                PlanSnapshot.VERSION,
                plan.pairId(),
                symbol,
                plan.market(),
                plan.direction(),
                plan.entryType(),
                plan.entryPrice(),
                plan.stopLoss(),
                plan.takeProfit(),
                plan.invalidationPrice(),
                plan.riskPercent(),
                plan.leverage(),
                plan.marginMode(),
                plan.analysisTimeframe(),
                plan.setupScoreAtPlan(),
                plan.setupScorePreset(),
                plan.riskRewardRatio(),
                plan.netRiskReward(),
                plan.status(),
                plan.activatedAt(),
                null);
        return new PlanShare(planId, snapshot, baseCoin, plan.direction());
    }

    /** MSG66 when a post that is not deleted already shares the plan (D-165 (4)). */
    void requireNotShared(UUID planId) {
        if (posts.existsByPlanIdAndStatusNot(planId, PostStatus.DELETED)) {
            throw alreadyShared(planId);
        }
    }

    static BusinessException alreadyShared(UUID planId) {
        return new BusinessException(ErrorCode.PLAN_ALREADY_SHARED, "plan " + planId + " is already shared");
    }

    /** The snapshot as the post stores it, with the time the post is published. */
    String json(PlanShare share, Instant sharedAt) {
        PlanSnapshot taken = share.snapshot();
        return json.writeValueAsString(new PlanSnapshot(
                taken.version(),
                taken.pairId(),
                taken.symbol(),
                taken.market(),
                taken.direction(),
                taken.entryType(),
                taken.entryPrice(),
                taken.stopLoss(),
                taken.takeProfit(),
                taken.invalidationPrice(),
                taken.riskPercent(),
                taken.leverage(),
                taken.marginMode(),
                taken.analysisTimeframe(),
                taken.setupScoreAtPlan(),
                taken.setupScorePreset(),
                taken.riskRewardRatio(),
                taken.netRiskReward(),
                taken.statusAtShare(),
                taken.activatedAt(),
                sharedAt));
    }

    /** The base coin of the pair a post's shared plan is on, or {@code null} for a post without a plan. */
    UUID baseCoin(ForumPost post) {
        if (post.getPlanId() == null) {
            return null;
        }
        UUID pairId = json.readValue(post.getPlanSnapshot(), PlanSnapshot.class).pairId();
        return market.pairCoins(pairId)
                .map(PairCoins::base)
                .map(coin -> coin.coinId())
                .orElse(null);
    }

    /** BULLISH for a LONG plan, BEARISH for a SHORT one: the sentiment a sharing post has unless its author picks. */
    static PostSentiment sentimentOf(Direction direction) {
        return direction == Direction.LONG ? PostSentiment.BULLISH : PostSentiment.BEARISH;
    }

    /**
     * The shared plan of each post that has one, keyed by post, with its outcome now. Reads the plans' statuses and
     * their journal records once for all the posts.
     */
    Map<UUID, SharedPlanResponse> of(Collection<ForumPost> sharing) {
        List<ForumPost> withPlan =
                sharing.stream().filter(post -> post.getPlanId() != null).toList();
        if (withPlan.isEmpty()) {
            return Map.of();
        }
        Set<UUID> planIds = withPlan.stream().map(ForumPost::getPlanId).collect(Collectors.toSet());
        Map<UUID, PlanStatus> statuses = plans.planStatuses(planIds);
        Map<UUID, PlanOutcome> outcomes = journal.planOutcomes(planIds);
        Map<UUID, SharedPlanResponse> shown = new HashMap<>();
        for (ForumPost post : withPlan) {
            PlanSnapshot snapshot = json.readValue(post.getPlanSnapshot(), PlanSnapshot.class);
            shown.put(
                    post.getId(),
                    response(
                            post.getPlanId(),
                            snapshot,
                            outcome(
                                    statuses.getOrDefault(post.getPlanId(), snapshot.statusAtShare()),
                                    outcomes.get(post.getPlanId()),
                                    snapshot.sharedAt())));
        }
        return shown;
    }

    /**
     * The record of the plans {@code sharing} share (T-156): each counted by where it stands now, as its card shows it,
     * and the mean realized R of the closed ones with a planned risk. Only a plan shared before its trade closed counts,
     * since its result was not known when it was shared; one shared after the close is only counted apart, so sharing
     * winners afterwards cannot dress the record up. The mean is taken over the unrounded R
     * of each trade, then rounded, so it does not depend on how the cards round. Plans and journal are read once for
     * all.
     *
     * <p>Rule: BR-42; D-165 (3); D-171.
     */
    SharedPlanRecordResponse record(Collection<ForumPost> sharing) {
        List<ForumPost> withPlan =
                sharing.stream().filter(post -> post.getPlanId() != null).toList();
        if (withPlan.isEmpty()) {
            return new SharedPlanRecordResponse(0, 0, 0, 0, 0, 0, 0, 0, 0, null, 0);
        }
        Set<UUID> planIds = withPlan.stream().map(ForumPost::getPlanId).collect(Collectors.toSet());
        Map<UUID, PlanStatus> statuses = plans.planStatuses(planIds);
        Map<UUID, PlanOutcome> outcomes = journal.planOutcomes(planIds);
        long waiting = 0;
        long open = 0;
        long closed = 0;
        long takeProfit = 0;
        long stopLoss = 0;
        long notFilled = 0;
        long closedWithR = 0;
        long afterClose = 0;
        BigDecimal sumR = BigDecimal.ZERO;
        for (ForumPost post : withPlan) {
            PlanSnapshot snapshot = json.readValue(post.getPlanSnapshot(), PlanSnapshot.class);
            PlanOutcome trade = outcomes.get(post.getPlanId());
            SharedPlanOutcomeResponse shown = outcome(
                    statuses.getOrDefault(post.getPlanId(), snapshot.statusAtShare()), trade, snapshot.sharedAt());
            if (shown.sharedWhen() == SharedWhen.AFTER_CLOSE) {
                afterClose++;
                continue;
            }
            switch (shown.state()) {
                case WAITING -> waiting++;
                case OPEN -> open++;
                case CLOSED -> closed++;
                case CANCELLED, EXPIRED, INVALIDATED -> notFilled++;
            }
            if (shown.state() == SharedPlanState.CLOSED) {
                if (shown.closeReason() == CloseReason.TAKE_PROFIT) {
                    takeProfit++;
                } else if (shown.closeReason() == CloseReason.STOP_LOSS) {
                    stopLoss++;
                }
                if (trade.realizedR() != null) {
                    closedWithR++;
                    sumR = sumR.add(trade.realizedR());
                }
            }
        }
        return new SharedPlanRecordResponse(
                withPlan.size() - afterClose,
                waiting,
                open,
                closed,
                takeProfit,
                stopLoss,
                closed - takeProfit - stopLoss,
                notFilled,
                closedWithR,
                closedWithR == 0 ? null : sumR.divide(BigDecimal.valueOf(closedWithR), R_SCALE, RoundingMode.HALF_UP),
                afterClose);
    }

    /**
     * Where the plan stands: its journal record decides once the entry filled, its status before that.
     *
     * <p>Rule: BR-42; D-165 (3).
     */
    static SharedPlanOutcomeResponse outcome(PlanStatus status, PlanOutcome trade, Instant sharedAt) {
        if (trade == null) {
            SharedPlanState state =
                    switch (status) {
                        case DRAFT, ACTIVE -> SharedPlanState.WAITING;
                        case EXECUTED -> SharedPlanState.OPEN;
                        case CANCELLED -> SharedPlanState.CANCELLED;
                        case EXPIRED -> SharedPlanState.EXPIRED;
                        case INVALIDATED -> SharedPlanState.INVALIDATED;
                    };
            return new SharedPlanOutcomeResponse(state, null, null, false, false, SharedWhen.BEFORE_FILL, null, null);
        }
        boolean closed = trade.status() == PositionStatus.CLOSED;
        return new SharedPlanOutcomeResponse(
                closed ? SharedPlanState.CLOSED : SharedPlanState.OPEN,
                trade.closeReason(),
                closed ? scaled(trade.realizedR()) : null,
                trade.stopWidened(),
                trade.levelChangeCount() > 0,
                sharedWhen(sharedAt, trade.entryTime(), trade.exitTime()),
                trade.entryTime(),
                trade.exitTime());
    }

    /** Before the fill, while open, or at or after the exit; a missing time counts as not reached yet. */
    static SharedWhen sharedWhen(Instant sharedAt, Instant filledAt, Instant closedAt) {
        if (sharedAt == null || filledAt == null || sharedAt.isBefore(filledAt)) {
            return SharedWhen.BEFORE_FILL;
        }
        if (closedAt == null || sharedAt.isBefore(closedAt)) {
            return SharedWhen.WHILE_OPEN;
        }
        return SharedWhen.AFTER_CLOSE;
    }

    private static BigDecimal scaled(BigDecimal r) {
        return r == null ? null : r.setScale(R_SCALE, RoundingMode.HALF_UP);
    }

    private static SharedPlanResponse response(UUID planId, PlanSnapshot snapshot, SharedPlanOutcomeResponse outcome) {
        return new SharedPlanResponse(
                planId,
                snapshot.symbol(),
                snapshot.market(),
                snapshot.direction(),
                snapshot.entryType(),
                snapshot.entryPrice(),
                snapshot.stopLoss(),
                snapshot.takeProfit(),
                snapshot.invalidationPrice(),
                snapshot.riskPercent(),
                snapshot.leverage(),
                snapshot.marginMode(),
                snapshot.analysisTimeframe(),
                snapshot.setupScoreAtPlan(),
                snapshot.setupScorePreset(),
                snapshot.riskRewardRatio(),
                snapshot.netRiskReward(),
                snapshot.statusAtShare(),
                snapshot.activatedAt(),
                snapshot.sharedAt(),
                outcome);
    }
}

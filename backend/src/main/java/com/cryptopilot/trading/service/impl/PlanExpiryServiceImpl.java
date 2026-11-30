package com.cryptopilot.trading.service.impl;

import com.cryptopilot.market.MarketApi;
import com.cryptopilot.market.MarketHealth;
import com.cryptopilot.market.TradablePair;
import com.cryptopilot.trading.PlanOrderPlacer;
import com.cryptopilot.trading.entity.TradingPlan;
import com.cryptopilot.trading.event.TradingPlanExpired;
import com.cryptopilot.trading.repository.TradingPlanRepository;
import com.cryptopilot.trading.service.PlanExpiryService;
import com.cryptopilot.trading.service.ReplayLockService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Expires each ACTIVE plan whose expiry has come with a compare-and-set on its status, so a fill, a cancel or an
 * invalidation committed first wins and the plan is left as it is; an expired plan publishes
 * {@link TradingPlanExpired}. A plan of a pair whose restart or hole replay is running is left for a later run (D-79):
 * the replay may still fill or invalidate it from a candle before its expiry, which the Trader would otherwise lose.
 * Each plan expires in a transaction of its own, the paper lock taken before the plan row (NSF-07): one that fails is
 * logged with its stack trace and the run goes on with the next. The due plans are read a page at a time after the
 * last plan seen (keyset on expiry and id), so plans that fail or are left at the head never keep the later ones from
 * being reached; a short page or the page cap ends the run.
 *
 * <p>Rule: NSF-07, NSF-09, BR-32, BR-62; D-79; TECHNICAL_DESIGN 7.7.
 *
 * <p>Reference: Herlihy, M. &amp; Shavit, N. (2008). <i>The Art of Multiprocessor Programming</i>. Morgan Kaufmann,
 * ch. 5 (compare-and-set: one of several concurrent callers succeeds, the others observe the new state).
 * <p>Reference: Kleppmann, M. (2017). <i>Designing Data-Intensive Applications</i>, ch. 7 (one transaction per item).
 */
@Service
public class PlanExpiryServiceImpl implements PlanExpiryService {

    private static final Logger log = LoggerFactory.getLogger(PlanExpiryServiceImpl.class);

    private final TradingPlanRepository plans;
    private final ReplayLockService replays;
    private final MarketApi market;
    private final MarketHealth health;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    /** The plan's entry order waiting in the paper book, cancelled with it (RF-33). */
    private final ObjectProvider<PlanOrderPlacer> orderPlacer;

    private final TransactionTemplate ownTransaction;

    PlanExpiryServiceImpl(
            TradingPlanRepository plans,
            ReplayLockService replays,
            MarketApi market,
            MarketHealth health,
            ApplicationEventPublisher events,
            Clock clock,
            ObjectProvider<PlanOrderPlacer> orderPlacer,
            PlatformTransactionManager transactionManager) {
        this.plans = plans;
        this.replays = replays;
        this.market = market;
        this.health = health;
        this.events = events;
        this.clock = clock;
        this.orderPlacer = orderPlacer;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public int expireDue(int batchSize, int maxBatches) {
        // To the microsecond, like the columns, so the stored instant reads back as it was written.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int expired = 0;
        TradingPlan last = null;
        for (int page = 0; page < maxBatches; page++) {
            List<TradingPlan> due = last == null
                    ? plans.findExpiring(now, Limit.of(batchSize))
                    : plans.findExpiringAfter(now, last.getExpiresAt(), last.getId(), Limit.of(batchSize));
            for (TradingPlan plan : due) {
                if (expireOne(plan, now)) {
                    expired++;
                }
            }
            if (due.size() < batchSize) {
                return expired;
            }
            last = due.get(due.size() - 1);
        }
        log.warn(
                "NSF-09 plan expiry stopped after {} pages of {}: the rest waits for the next run",
                maxBatches,
                batchSize);
        return expired;
    }

    /** Expires one due plan unless its market is paused or its pair is replaying; a failure is logged, not thrown. */
    private boolean expireOne(TradingPlan plan, Instant now) {
        if (!health.tradingOpen(plan.getMarket())) {
            // D-159 (I5): the replay after the pause may still fill or invalidate it before its expiry.
            return false;
        }
        if (replays.isReplaying(plan.getMarket(), plan.getPairId())) {
            log.info(
                    "NSF-09 plan {} not expired yet: its pair {} {} is replaying (D-79)",
                    plan.getId(),
                    plan.getMarket(),
                    plan.getPairId());
            return false;
        }
        try {
            return Boolean.TRUE.equals(ownTransaction.execute(status -> expire(plan, now)));
        } catch (RuntimeException e) {
            log.warn("NSF-09 plan {} not expired, left for the next run", plan.getId(), e);
            return false;
        }
    }

    /** Expires one plan in the caller's transaction: whether it was still ACTIVE and is EXPIRED now. */
    private boolean expire(TradingPlan plan, Instant now) {
        PlanOrderPlacer placer = orderPlacer.getObject();
        placer.lockAccount(plan.getUserId());
        if (plans.expireIfActive(plan.getId(), now) == 0) {
            return false;
        }
        placer.cancel(plan.getUserId(), plan.getId());
        events.publishEvent(new TradingPlanExpired(
                plan.getId(),
                plan.getUserId(),
                plan.getMarket(),
                plan.getPairId(),
                plan.getDirection(),
                market.tradablePair(plan.getPairId(), plan.getMarket())
                        .map(TradablePair::symbol)
                        .orElse(null),
                now));
        log.info("NSF-09 plan {} expired (expiry {})", plan.getId(), plan.getExpiresAt());
        return true;
    }
}

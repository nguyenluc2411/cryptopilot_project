package com.cryptopilot.trading.repository;

import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.trading.entity.TradingPlan;
import com.cryptopilot.trading.model.TrackedEntry;
import com.cryptopilot.trading.model.enums.InvalidationReason;
import com.cryptopilot.trading.model.enums.PlanStatus;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The trading plans. {@link TradingPlan} is the aggregate root, so its warnings are saved and deleted through it and
 * have no repository of their own.
 *
 * <p>Rule: BR-31, BR-32, BR-68; NSF-07; TECHNICAL_DESIGN 5.5; D-23.
 */
public interface TradingPlanRepository extends Repository<TradingPlan, UUID> {

    /** Inserts a new plan or updates a loaded one, with its warnings. */
    TradingPlan save(TradingPlan plan);

    /**
     * Writes what is saved at once: a plan being activated is stored before the paper orders that name it (RF-33,
     * the plan id of a paper order).
     */
    void flush();

    @Transactional(readOnly = true)
    Optional<TradingPlan> findById(UUID id);

    /** The plans among {@code ids} that exist, in no particular order (D-165 (3)). */
    @Transactional(readOnly = true)
    List<TradingPlan> findAllByIdIn(Collection<UUID> ids);

    /** The plan, when it belongs to the user; another user's plan is not found (404, never 403). */
    Optional<TradingPlan> findByIdAndUserId(UUID id, UUID userId);

    /**
     * The user's plan, row-locked until the transaction ends ({@code select ... for update}). A cancel reads it this way,
     * so it waits for a fill in progress and then sees the fill's status (NSF-07, TECHNICAL_DESIGN 5.5).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from TradingPlan p where p.id = :id and p.userId = :userId")
    Optional<TradingPlan> findForUpdate(UUID id, UUID userId);

    /** The plan, row-locked until the transaction ends: a paper fill of its entry and a cancel are serialized. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from TradingPlan p where p.id = :id")
    Optional<TradingPlan> lockById(UUID id);

    /**
     * The ACTIVE plans of one pair's market, row-locked until the transaction ends, so a fill in progress finishes
     * first and its plan is then seen as EXECUTED, not cancelled (BR-59, NSF-07).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from TradingPlan p where p.pairId = :pairId and p.market = :market"
            + " and p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE")
    List<TradingPlan> findActiveForUpdate(UUID pairId, MarketType market);

    /** The user's ACTIVE plans, the plan half of {@code ACTIVE_PLAN_MAX} (BR-62). */
    @Transactional(readOnly = true)
    @Query("select count(p) from TradingPlan p where p.userId = :userId"
            + " and p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE")
    long countActive(UUID userId);

    /** Whether the user has an ACTIVE plan on the pair's market other than {@code excluded} (RF-33). */
    @Transactional(readOnly = true)
    @Query("select count(p) > 0 from TradingPlan p where p.userId = :userId and p.pairId = :pairId"
            + " and p.market = :market and p.id <> :excluded"
            + " and p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE")
    boolean existsOtherActive(UUID userId, UUID pairId, MarketType market, UUID excluded);

    /** The user's EXECUTED plans on the pair's market other than {@code excluded}: those that may hold a position. */
    @Transactional(readOnly = true)
    @Query("select p.id from TradingPlan p where p.userId = :userId and p.pairId = :pairId"
            + " and p.market = :market and p.id <> :excluded"
            + " and p.status = com.cryptopilot.trading.model.enums.PlanStatus.EXECUTED")
    List<UUID> findOtherExecutedIds(UUID userId, UUID pairId, MarketType market, UUID excluded);

    /** The risk amount of the user's ACTIVE plans other than {@code excluded}, in USDT (BR-29 TOTAL_OPEN_RISK). */
    @Transactional(readOnly = true)
    @Query("select coalesce(sum(p.riskAmount), 0) from TradingPlan p where p.userId = :userId"
            + " and p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE and p.id <> :excluded")
    BigDecimal activeRiskExcluding(UUID userId, UUID excluded);

    /**
     * The risk amount of these plans, in USDT: the open positions' part of BR-29 TOTAL_OPEN_RISK, read from the snapshot
     * of each executed plan, which never changes once executed (D-119). Not called with an empty collection.
     */
    @Transactional(readOnly = true)
    @Query("select coalesce(sum(p.riskAmount), 0) from TradingPlan p where p.id in :ids")
    BigDecimal riskOf(Collection<UUID> ids);

    /**
     * A page of the user's plans in the statuses and markets, created in {@code [from, to)}, newest first; the pair
     * filter applies unless {@code anyPair}. No parameter is null, so PostgreSQL can type every one. The warnings are
     * not loaded.
     */
    @Transactional(readOnly = true)
    @Query(
            value = "select p from TradingPlan p where p.userId = :userId and p.status in :statuses"
                    + " and p.market in :markets and (:anyPair = true or p.pairId = :pairId)"
                    + " and p.createdAt >= :from and p.createdAt < :to order by p.createdAt desc, p.id desc",
            countQuery = "select count(p) from TradingPlan p where p.userId = :userId and p.status in :statuses"
                    + " and p.market in :markets and (:anyPair = true or p.pairId = :pairId)"
                    + " and p.createdAt >= :from and p.createdAt < :to")
    Page<TradingPlan> search(
            UUID userId,
            Collection<PlanStatus> statuses,
            Collection<MarketType> markets,
            boolean anyPair,
            UUID pairId,
            Instant from,
            Instant to,
            Pageable pageable);

    /**
     * Compare-and-set ACTIVE to INVALIDATED, with the instant and the reason: a plan
     * filled, cancelled or expired first is left unchanged (BR-68; D-111 M3).
     *
     * @return 1 when the plan was ACTIVE and is now INVALIDATED, otherwise 0
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TradingPlan p set p.status = com.cryptopilot.trading.model.enums.PlanStatus.INVALIDATED,"
            + " p.invalidatedAt = :at, p.invalidationReason = :reason, p.updatedAt = :now, p.version = p.version + 1"
            + " where p.id = :id and p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE")
    int invalidateIfActive(UUID id, Instant at, InvalidationReason reason, Instant now);

    /**
     * Compare-and-set ACTIVE to EXPIRED for a plan whose expiry has come, as {@link #executeIfActive}: a plan filled,
     * cancelled or invalidated first, or one whose expiry was moved past {@code now}, is left unchanged (NSF-09).
     *
     * @return 1 when the plan was ACTIVE and expired at {@code now}, otherwise 0
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TradingPlan p set p.status = com.cryptopilot.trading.model.enums.PlanStatus.EXPIRED,"
            + " p.expiredAt = :now, p.updatedAt = :now, p.version = p.version + 1"
            + " where p.id = :id and p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE"
            + " and p.expiresAt <= :now")
    int expireIfActive(UUID id, Instant now);

    /** The ACTIVE plans whose expiry is at or before {@code now}, the oldest expiry first (NSF-09). */
    @Query("select p from TradingPlan p where p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE"
            + " and p.expiresAt <= :now order by p.expiresAt, p.id")
    List<TradingPlan> findExpiring(Instant now, Limit limit);

    /**
     * As {@link #findExpiring}, after the plan at ({@code afterExpiresAt}, {@code afterId}) in that order: the next
     * page of a run, so a plan left behind (a failure, a pause, a replay) never holds the ones after it back.
     */
    @Query("select p from TradingPlan p where p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE"
            + " and p.expiresAt <= :now"
            + " and (p.expiresAt > :afterExpiresAt or (p.expiresAt = :afterExpiresAt and p.id > :afterId))"
            + " order by p.expiresAt, p.id")
    List<TradingPlan> findExpiringAfter(Instant now, Instant afterExpiresAt, UUID afterId, Limit limit);

    /**
     * Every waiting plan, for the matching books: the ACTIVE LIMIT and STOP plans with their entry and invalidation
     * levels. A STOP plan activated before the engine knew STOP entries is among them, so it is picked up at the next
     * start (BR-33, BR-68).
     */
    @Transactional(readOnly = true)
    @Query("select new com.cryptopilot.trading.model.TrackedEntry(p.id, p.userId, p.market, p.pairId, p.direction,"
            + " p.entryType, p.entryPrice, p.stopLoss, p.takeProfit, p.invalidationPrice, p.activatedAt)"
            + " from TradingPlan p where p.status = com.cryptopilot.trading.model.enums.PlanStatus.ACTIVE"
            + " and p.entryType in (com.cryptopilot.trading.model.enums.EntryType.LIMIT,"
            + " com.cryptopilot.trading.model.enums.EntryType.STOP)")
    List<TrackedEntry> findActiveWaitingEntries();
}

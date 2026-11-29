package com.cryptopilot.paper.repository;

import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.entity.PaperOrder;
import com.cryptopilot.paper.model.RestingOrder;
import com.cryptopilot.paper.model.TriggerOrder;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.model.enums.OrderType;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The gateway to paper orders. Every lookup a Trader causes names the account, so another Trader's order is never
 * loaded; only the matching engine reads across accounts.
 *
 * <p>Rule: TR-02.
 */
public interface PaperOrderRepository extends Repository<PaperOrder, UUID> {

    /** Every order type, for a search that does not filter by type. */
    Set<OrderType> ALL_TYPES = Collections.unmodifiableSet(EnumSet.allOf(OrderType.class));

    /** Both sides, for a search that does not filter by side. */
    Set<OrderSide> ALL_SIDES = Collections.unmodifiableSet(EnumSet.allOf(OrderSide.class));

    /** An order by its key, whoever owns it: for the matching engine, which checks the account itself. */
    @Transactional(readOnly = true)
    Optional<PaperOrder> findById(UUID orderId);

    /** The account's order with this key, or empty. */
    @Transactional(readOnly = true)
    Optional<PaperOrder> findByIdAndUserId(UUID orderId, UUID userId);

    /** The account's order with this idempotency key, or empty. */
    @Transactional(readOnly = true)
    Optional<PaperOrder> findByUserIdAndClientOrderId(UUID userId, String clientOrderId);

    /** Whether an order placed with the plan still works or waits to be placed (RF-33). */
    @Transactional(readOnly = true)
    boolean existsByPlanIdAndOrderStatusIn(UUID planId, Collection<OrderStatus> statuses);

    /** The orders a plan was applied with, oldest first (RF-33). */
    @Transactional(readOnly = true)
    List<PaperOrder> findByPlanIdOrderByCreatedAtAsc(UUID planId);

    /** The working GTD orders whose date has come, earliest first (TR-44). */
    @Transactional(readOnly = true)
    List<PaperOrder> findByGoodTillDateLessThanEqualAndOrderStatusInOrderByGoodTillDateAsc(
            Instant at, Collection<OrderStatus> statuses);

    /** The account's orders on one market in these statuses, newest first. */
    @Transactional(readOnly = true)
    List<PaperOrder> findByUserIdAndMarketTypeAndOrderStatusInOrderByCreatedAtDescIdDesc(
            UUID userId, MarketType marketType, Collection<OrderStatus> statuses);

    /** The account's order of this id on one market. */
    @Transactional(readOnly = true)
    Optional<PaperOrder> findByIdAndUserIdAndMarketType(UUID orderId, UUID userId, MarketType marketType);

    /** The account's order of this client order id on one market. */
    @Transactional(readOnly = true)
    Optional<PaperOrder> findByUserIdAndClientOrderIdAndMarketType(
            UUID userId, String clientOrderId, MarketType marketType);

    /** The account's orders of one pair on one market in these statuses, oldest first. */
    List<PaperOrder> findByUserIdAndPairIdAndMarketTypeAndOrderStatusInOrderByCreatedAtAscIdAsc(
            UUID userId, UUID pairId, MarketType marketType, Collection<OrderStatus> statuses);

    /**
     * One page of an account's orders on one market in these statuses, types and sides, placed in
     * {@code [from, to)}, newest first.
     * No parameter is null, so PostgreSQL can type every one.
     */
    @Transactional(readOnly = true)
    @Query(
            value = "select o from PaperOrder o where o.userId = :userId and o.marketType = :marketType"
                    + " and o.orderStatus in :statuses and o.orderType in :types and o.side in :sides"
                    + " and o.createdAt >= :from and o.createdAt < :to order by o.createdAt desc, o.id desc",
            countQuery = "select count(o) from PaperOrder o where o.userId = :userId and o.marketType = :marketType"
                    + " and o.orderStatus in :statuses and o.orderType in :types and o.side in :sides"
                    + " and o.createdAt >= :from and o.createdAt < :to")
    Page<PaperOrder> search(
            UUID userId,
            MarketType marketType,
            Collection<OrderStatus> statuses,
            Collection<OrderType> types,
            Collection<OrderSide> sides,
            Instant from,
            Instant to,
            Pageable pageable);

    /** {@link #search} over every type and side. */
    default Page<PaperOrder> search(
            UUID userId,
            MarketType marketType,
            Collection<OrderStatus> statuses,
            Instant from,
            Instant to,
            Pageable pageable) {
        return search(userId, marketType, statuses, ALL_TYPES, ALL_SIDES, from, to, pageable);
    }

    /** {@link #searchPair} over every type and side. */
    default Page<PaperOrder> searchPair(
            UUID userId,
            UUID pairId,
            MarketType marketType,
            Collection<OrderStatus> statuses,
            Instant from,
            Instant to,
            Pageable pageable) {
        return searchPair(userId, pairId, marketType, statuses, ALL_TYPES, ALL_SIDES, from, to, pageable);
    }

    /** As {@link #search}, for one pair. */
    @Transactional(readOnly = true)
    @Query(
            value = "select o from PaperOrder o where o.userId = :userId and o.pairId = :pairId"
                    + " and o.marketType = :marketType and o.orderStatus in :statuses and o.orderType in :types"
                    + " and o.side in :sides and o.createdAt >= :from and o.createdAt < :to"
                    + " order by o.createdAt desc, o.id desc",
            countQuery = "select count(o) from PaperOrder o where o.userId = :userId and o.pairId = :pairId"
                    + " and o.marketType = :marketType and o.orderStatus in :statuses and o.orderType in :types"
                    + " and o.side in :sides and o.createdAt >= :from and o.createdAt < :to")
    Page<PaperOrder> searchPair(
            UUID userId,
            UUID pairId,
            MarketType marketType,
            Collection<OrderStatus> statuses,
            Collection<OrderType> types,
            Collection<OrderSide> sides,
            Instant from,
            Instant to,
            Pageable pageable);

    /**
     * Every working order of every account that waits at its limit price, which the matching engine starts its books
     * from: LIMIT and LIMIT_MAKER orders, and STOP_LOSS_LIMIT and TAKE_PROFIT_LIMIT orders that have triggered,
     * waiting since then; an amended Futures LIMIT order since its amendment (TR-25).
     */
    @Transactional(readOnly = true)
    @Query("select new com.cryptopilot.paper.model.RestingOrder(o.id, o.userId, o.marketType, o.pairId, o.side,"
            + " o.limitPrice, coalesce(o.amendedAt, o.triggeredAt, o.activatedAt, o.createdAt)) from PaperOrder o"
            + " where o.orderStatus in :statuses and (o.orderType in (com.cryptopilot.paper.model.enums.OrderType.LIMIT,"
            + " com.cryptopilot.paper.model.enums.OrderType.LIMIT_MAKER) or (o.orderType in"
            + " (com.cryptopilot.paper.model.enums.OrderType.STOP_LOSS_LIMIT,"
            + " com.cryptopilot.paper.model.enums.OrderType.TAKE_PROFIT_LIMIT) and o.triggeredAt is not null))")
    List<RestingOrder> findResting(Collection<OrderStatus> statuses);

    /**
     * Every order that still waits for the last price to trigger it, which the engine starts watching from: the Spot
     * stops, a pending stop of a group from its activation and the others from their placement (D-77), and the Futures
     * conditional orders that watch the last price (TR-20).
     */
    @Transactional(readOnly = true)
    @Query("select new com.cryptopilot.paper.model.TriggerOrder(o.id, o.userId, o.marketType, o.pairId, o.side,"
            + " o.triggerCondition, o.stopPrice, o.callbackRate, o.trailingExtremePrice,"
            + " coalesce(o.activatedAt, o.createdAt)) from PaperOrder o"
            + " where o.orderStatus in :statuses and o.triggeredAt is null and ((o.marketType ="
            + " com.cryptopilot.market.model.enums.MarketType.SPOT and o.orderType in"
            + " (com.cryptopilot.paper.model.enums.OrderType.STOP_LOSS, com.cryptopilot.paper.model.enums.OrderType.STOP_LOSS_LIMIT,"
            + " com.cryptopilot.paper.model.enums.OrderType.TAKE_PROFIT, com.cryptopilot.paper.model.enums.OrderType.TAKE_PROFIT_LIMIT))"
            + " or (o.marketType = com.cryptopilot.market.model.enums.MarketType.FUTURES and o.orderType in"
            + " (com.cryptopilot.paper.model.enums.OrderType.STOP, com.cryptopilot.paper.model.enums.OrderType.STOP_MARKET,"
            + " com.cryptopilot.paper.model.enums.OrderType.TAKE_PROFIT, com.cryptopilot.paper.model.enums.OrderType.TAKE_PROFIT_MARKET,"
            + " com.cryptopilot.paper.model.enums.OrderType.TRAILING_STOP_MARKET)"
            + " and o.workingType = com.cryptopilot.paper.model.enums.WorkingType.LAST_PRICE))")
    List<TriggerOrder> findAwaitingTrigger(Collection<OrderStatus> statuses);

    /** Every Futures conditional order that still waits for the mark price to trigger it (TR-20). */
    @Transactional(readOnly = true)
    @Query("select new com.cryptopilot.paper.model.TriggerOrder(o.id, o.userId, o.marketType, o.pairId, o.side,"
            + " o.triggerCondition, o.stopPrice, o.callbackRate, o.trailingExtremePrice,"
            + " coalesce(o.activatedAt, o.createdAt))"
            + " from PaperOrder o where o.orderStatus in :statuses and o.triggeredAt is null"
            + " and o.marketType = com.cryptopilot.market.model.enums.MarketType.FUTURES"
            + " and o.workingType = com.cryptopilot.paper.model.enums.WorkingType.MARK_PRICE")
    List<TriggerOrder> findAwaitingMarkTrigger(Collection<OrderStatus> statuses);

    /** The order a Futures conditional order placed once triggered, if it did. */
    @Transactional(readOnly = true)
    Optional<PaperOrder> findByParentOrderId(UUID parentOrderId);

    /** The orders the Futures conditional orders placed once triggered. */
    @Transactional(readOnly = true)
    List<PaperOrder> findByParentOrderIdIn(Collection<UUID> parentOrderIds);

    /** The orders of a group, as they were placed. */
    @Transactional(readOnly = true)
    List<PaperOrder> findByListIdOrderByClientOrderIdAsc(UUID listId);

    /** Reads the orders of these ids. */
    List<PaperOrder> findByIdIn(Collection<UUID> ids);

    /** How many of the account's orders of one pair on one market are in these statuses. */
    /** How many of the user's orders on the market are in one of {@code statuses}: a wallet's working orders. */
    long countByUserIdAndMarketTypeAndOrderStatusIn(
            UUID userId, MarketType marketType, Collection<OrderStatus> statuses);

    long countByUserIdAndPairIdAndMarketTypeAndOrderStatusIn(
            UUID userId, UUID pairId, MarketType marketType, Collection<OrderStatus> statuses);

    /** How many of the account's orders of one pair on one market, of these types, are in these statuses. */
    long countByUserIdAndPairIdAndMarketTypeAndOrderStatusInAndOrderTypeIn(
            UUID userId,
            UUID pairId,
            MarketType marketType,
            Collection<OrderStatus> statuses,
            Collection<OrderType> types);

    /**
     * The accounts with an order of the pair on the market in these statuses: those a stop of the pair's trading
     * concerns.
     */
    @Query("select distinct o.userId from PaperOrder o where o.pairId = :pairId and o.marketType = :marketType"
            + " and o.orderStatus in :statuses")
    List<UUID> findUserIdsWithOrders(UUID pairId, MarketType marketType, Collection<OrderStatus> statuses);

    /** The pairs with an order on the market in these statuses: those the pair-stop sweep looks at. */
    @Query("select distinct o.pairId from PaperOrder o where o.marketType = :marketType and o.orderStatus in :statuses")
    List<UUID> findPairIdsWithOrders(MarketType marketType, Collection<OrderStatus> statuses);

    /** Writes an order. Not transactional here; the unit of work is the calling service's. */
    PaperOrder save(PaperOrder order);
}

package com.cryptopilot.paper.entity;

import com.cryptopilot.common.entity.BaseEntity;
import com.cryptopilot.common.util.Rounding;
import com.cryptopilot.market.model.enums.MarketType;
import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.OrderStatus;
import com.cryptopilot.paper.model.enums.OrderType;
import com.cryptopilot.paper.model.enums.PositionSide;
import com.cryptopilot.paper.model.enums.TimeInForce;
import com.cryptopilot.paper.model.enums.TriggerCondition;
import com.cryptopilot.paper.model.enums.WorkingType;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.Getter;

/**
 * One order of a paper account, open or finished, never deleted: the order history of the trading screens.
 *
 * <p>Spot MARKET, LIMIT and LIMIT_MAKER orders, and the Spot stops (STOP_LOSS, STOP_LOSS_LIMIT, TAKE_PROFIT,
 * TAKE_PROFIT_LIMIT) that wait for the last price to trigger them and then work as the MARKET or LIMIT order they carry
 * (TR-09, TR-11). An order executes in one or more fills: one per level
 * of the exchange's book it takes on arrival (TR-06, Q-T7), and a waiting LIMIT order the rest of its quantity at
 * once when the market reaches it. Part executed, it is {@code PARTIALLY_FILLED} and still works. An order of a
 * group (OCO, OTO, OTOCO) points at it (TR-10); the pending order of an OTO or OTOCO is {@code PENDING_NEW} until its
 * working order fills.
 *
 * <p>A Futures MARKET or LIMIT order (TR-15) has a position side, {@code BOTH} in one-way mode, and may be reduce-only;
 * it holds nothing back, as the margin of Futures orders is derived ({@code FuturesMargins}), and each of its fills
 * belongs to a position.
 *
 * <p>What a working order holds back is not stored: it follows from the order and what of it is left, so
 * {@link #lockedAmount()} gives the same figure at a fill, at a cancel and after a restart.
 *
 * <p>Rule: TR-02, TR-09, TR-10, TR-11, TR-12; BR-21 (Spot owns what it sells and holds no position).
 */
@Getter
@Entity
@Table(name = "trade_order")
@AttributeOverride(name = "id", column = @Column(name = "order_id", nullable = false, updatable = false))
public class PaperOrder extends BaseEntity {

    /** Decimals of a price or a quantity column, {@code numeric(28,12)}. */
    public static final int PRICE_SCALE = 12;

    /** Why a filled order is flagged: it took more than the depth shown, the rest at the last level's price (Q-T7). */
    public static final String DEPTH_EXHAUSTED = "DEPTH_EXHAUSTED";

    /** The most amendments of one order, as the exchange allows (plan 5.7). */
    public static final int MAX_AMENDMENTS = 10_000;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "pair_id", nullable = false, updatable = false)
    private UUID pairId;

    @Enumerated(EnumType.STRING)
    @Column(name = "market_type", nullable = false, length = 32, updatable = false)
    private MarketType marketType;

    /** The idempotency key the client sent, or one generated for a request that sent none. */
    @Column(name = "client_order_id", nullable = false, length = 64, updatable = false)
    private String clientOrderId;

    /** The group the order was placed in (TR-10), or {@code null}. */
    @Column(name = "list_id", updatable = false)
    private UUID listId;

    /**
     * The trading plan the order carries out, or {@code null} for an order placed on the trading screen. Set when the
     * order is stored inside a {@link PlanOrderScope}: the plan was applied with it (D-117; RF-33).
     */
    @Column(name = "plan_id", updatable = false)
    private UUID planId;

    @Enumerated(EnumType.STRING)
    @Column(name = "side", nullable = false, length = 32, updatable = false)
    private OrderSide side;

    @Enumerated(EnumType.STRING)
    @Column(name = "order_type", nullable = false, length = 32, updatable = false)
    private OrderType orderType;

    @Enumerated(EnumType.STRING)
    @Column(name = "time_in_force", length = 32, updatable = false)
    private TimeInForce timeInForce;

    /** The limit price; a working Futures LIMIT order's may be amended (TR-25). */
    /** When a GTD order expires (TR-44); {@code null} for every other time in force. */
    @Column(name = "good_till_date", updatable = false)
    private Instant goodTillDate;

    @Column(name = "limit_price", precision = 28, scale = 12)
    private BigDecimal limitPrice;

    /** A Spot stop's stopPrice: its trigger, or the activation of a trailing stop; {@code null} without one. */
    @Column(name = "stop_price", precision = 28, scale = 12, updatable = false)
    private BigDecimal stopPrice;

    /** The price a Futures conditional order watches: the last or the mark price (TR-20); {@code null} otherwise. */
    @Enumerated(EnumType.STRING)
    @Column(name = "working_type", length = 32, updatable = false)
    private WorkingType workingType;

    /** Whether a Futures conditional order waits while the mark and the last price are too far apart (TR-20). */
    @Column(name = "price_protect", nullable = false, updatable = false)
    private boolean priceProtect;

    /** The Futures conditional order that placed this order once triggered (TR-20); {@code null} for every other. */
    @Column(name = "parent_order_id", updatable = false)
    private UUID parentOrderId;

    /** The side of the last price a stop's condition is met on, fixed by its type and side; otherwise null. */
    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_condition", length = 32, updatable = false)
    private TriggerCondition triggerCondition;

    /** The activation price of a Futures trailing stop; unused on Spot, where the stopPrice activates one. */
    @Column(name = "activation_price", precision = 28, scale = 12, updatable = false)
    private BigDecimal activationPrice;

    /** A trailing stop's delta, in percent of its best price (the exchange's trailingDelta / 100); otherwise null. */
    @Column(name = "callback_rate", precision = 12, scale = 8, updatable = false)
    private BigDecimal callbackRate;

    /** A trailing stop's best price so far, as last stored; {@code null} before it is activated. */
    @Column(name = "trailing_extreme_price", precision = 28, scale = 12)
    private BigDecimal trailingExtremePrice;

    /** When a stop limit or a trailing stop triggered; {@code null} before, and for every other order. */
    @Column(name = "triggered_at")
    private Instant triggeredAt;

    /** When a pending order of a group was placed, its working order having filled; {@code null} for every other. */
    @Column(name = "activated_at")
    private Instant activatedAt;

    /**
     * When a Futures LIMIT order was last amended to a new price or a larger quantity, from which it waits again at its
     * price (TR-25); {@code null} for an order never amended so.
     */
    @Column(name = "amended_at")
    private Instant amendedAt;

    /** How many times the order was amended (TR-25), at most {@link #MAX_AMENDMENTS}. */
    @Column(name = "amend_count", nullable = false)
    private int amendCount;

    /**
     * The quantity asked for, or {@code null} for a MARKET buy sized by what it spends; a working Futures LIMIT order's
     * may be amended (TR-25).
     */
    @Column(name = "orig_quantity", precision = 28, scale = 12)
    private BigDecimal origQuantity;

    /** What a MARKET buy "by total" spends, in the quote asset; otherwise {@code null}. */
    @Column(name = "quote_order_amount", precision = 28, scale = 8, updatable = false)
    private BigDecimal quoteOrderAmount;

    @Column(name = "executed_quantity", nullable = false, precision = 28, scale = 12)
    private BigDecimal executedQuantity;

    @Column(name = "cum_quote_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal cumQuoteAmount;

    @Column(name = "avg_price", precision = 28, scale = 12)
    private BigDecimal avgPrice;

    /** The Futures position side the order acts on, {@code BOTH} in one-way mode; {@code null} on Spot. */
    @Enumerated(EnumType.STRING)
    @Column(name = "position_side", length = 32, updatable = false)
    private PositionSide positionSide;

    @Column(name = "reduce_only", nullable = false, updatable = false)
    private boolean reduceOnly;

    @Column(name = "close_position", nullable = false, updatable = false)
    private boolean closePosition;

    @Enumerated(EnumType.STRING)
    @Column(name = "order_status", nullable = false, length = 32)
    private OrderStatus orderStatus;

    /**
     * Why an order ended other than by filling, e.g. {@code NOT_FILLABLE_ON_ARRIVAL}, or {@link #DEPTH_EXHAUSTED} on
     * one that filled past the book shown; otherwise {@code null}.
     */
    @Column(name = "status_reason", length = 64)
    private String statusReason;

    @Column(name = "closed_at")
    private Instant closedAt;

    /** An order the system places for itself (a liquidation, a pair stop close): never a plan's. Not stored. */
    @Transient
    private boolean systemOrder;

    /** For JPA only. */
    protected PaperOrder() {}

    /** An order stored while a plan is applied carries the plan (RF-33); an order of the system never does. */
    @PrePersist
    void takePlanOfScope() {
        if (planId == null && !systemOrder) {
            planId = PlanOrderScope.current();
        }
    }

    /**
     * Marks the order as the system's own, so a {@link PlanOrderScope} open on the thread does not give it the plan.
     * Called before it is first stored.
     *
     * <p>Rule: D-117; RF-33.
     */
    public PaperOrder bySystem() {
        this.systemOrder = true;
        return this;
    }

    private PaperOrder(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderSide side,
            OrderType orderType,
            TimeInForce timeInForce,
            BigDecimal limitPrice,
            BigDecimal origQuantity,
            BigDecimal quoteOrderAmount) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.pairId = Objects.requireNonNull(pairId, "pairId must not be null");
        this.marketType = MarketType.SPOT;
        this.clientOrderId = Objects.requireNonNull(clientOrderId, "clientOrderId must not be null");
        this.side = Objects.requireNonNull(side, "side must not be null");
        this.orderType = Objects.requireNonNull(orderType, "orderType must not be null");
        this.timeInForce = timeInForce;
        this.limitPrice = limitPrice;
        this.origQuantity = origQuantity;
        this.quoteOrderAmount = quoteOrderAmount;
        this.executedQuantity = BigDecimal.ZERO;
        this.cumQuoteAmount = BigDecimal.ZERO;
        this.reduceOnly = false;
        this.closePosition = false;
        this.orderStatus = OrderStatus.NEW;
    }

    /**
     * A Spot MARKET order of a quantity.
     *
     * @param quantity positive, already floored to the pair's step size
     */
    public static PaperOrder spotMarket(
            UUID userId, UUID pairId, String clientOrderId, OrderSide side, BigDecimal quantity) {
        return new PaperOrder(
                userId, pairId, clientOrderId, side, OrderType.MARKET, null, null, positive(quantity), null);
    }

    /**
     * A Spot MARKET order sized by a quote amount ("by total"): what a BUY spends or a SELL brings in, as the
     * exchange's quoteOrderQty; the quantity follows from the prices it executes at.
     *
     * @param quoteAmount positive, in the quote asset
     */
    public static PaperOrder spotMarketFor(
            UUID userId, UUID pairId, String clientOrderId, OrderSide side, BigDecimal quoteAmount) {
        return new PaperOrder(
                userId,
                pairId,
                clientOrderId,
                Objects.requireNonNull(side, "side must not be null"),
                OrderType.MARKET,
                null,
                null,
                null,
                positive(quoteAmount));
    }

    /**
     * A Spot LIMIT order.
     *
     * @param price positive, already rounded to the pair's tick size
     * @param quantity positive, already floored to the pair's step size
     */
    public static PaperOrder spotLimit(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderSide side,
            TimeInForce timeInForce,
            BigDecimal price,
            BigDecimal quantity) {
        return new PaperOrder(
                userId,
                pairId,
                clientOrderId,
                side,
                OrderType.LIMIT,
                Objects.requireNonNull(timeInForce, "a LIMIT order has a time in force"),
                positive(price),
                positive(quantity),
                null);
    }

    /**
     * A Spot LIMIT_MAKER order: a limit with no time in force that only ever waits (TR-12).
     *
     * @param price positive, already rounded to the pair's tick size
     * @param quantity positive, already floored to the pair's step size
     */
    public static PaperOrder spotLimitMaker(
            UUID userId, UUID pairId, String clientOrderId, OrderSide side, BigDecimal price, BigDecimal quantity) {
        return new PaperOrder(
                userId,
                pairId,
                clientOrderId,
                side,
                OrderType.LIMIT_MAKER,
                null,
                positive(price),
                positive(quantity),
                null);
    }

    /**
     * A Spot stop as the exchange's Spot API has it (TR-09, TR-11): STOP_LOSS or TAKE_PROFIT, executed as a MARKET order
     * once triggered, or STOP_LOSS_LIMIT or TAKE_PROFIT_LIMIT, working as a LIMIT order at {@code price}. It has a
     * {@code stopPrice}, a trailing delta, or both; the side of the price its stop condition is met on follows from its
     * type and side.
     *
     * @param timeInForce for a limit kind; {@code null} for a market kind
     * @param stopPrice the exchange's stopPrice on the pair's tick: the trigger, or the activation of a trailing stop
     * @param trailingPercent the trailing delta in percent (the exchange's trailingDelta / 100), or {@code null}
     * @param price for a limit kind, on the pair's tick; {@code null} for a market kind
     * @param quantity positive, already floored to the pair's step size
     */
    public static PaperOrder spotStop(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderType type,
            OrderSide side,
            TimeInForce timeInForce,
            BigDecimal stopPrice,
            BigDecimal trailingPercent,
            BigDecimal price,
            BigDecimal quantity) {
        if (!type.isSpotStop()) {
            throw new IllegalArgumentException(type + " is not a Spot stop");
        }
        boolean market = type.isSpotMarketStop();
        if (market != (price == null) || market != (timeInForce == null)) {
            throw new IllegalArgumentException(type + " takes a price and a time in force only as a limit kind");
        }
        if (stopPrice == null && trailingPercent == null) {
            throw new IllegalArgumentException("a stop has a stop price, a trailing delta or both");
        }
        PaperOrder order = new PaperOrder(
                userId,
                pairId,
                clientOrderId,
                side,
                type,
                timeInForce,
                market ? null : positive(price),
                positive(quantity),
                null);
        order.stopPrice = stopPrice == null ? null : positive(stopPrice);
        order.callbackRate = trailingPercent == null ? null : positive(trailingPercent);
        order.triggerCondition = type.triggerConditionFor(side);
        return order;
    }

    /**
     * A Futures MARKET order (TR-15).
     *
     * @param quantity positive, on the pair's step
     * @param reduceOnly whether it may only make the position smaller
     */
    public static PaperOrder futuresMarket(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderSide side,
            PositionSide positionSide,
            BigDecimal quantity,
            boolean reduceOnly) {
        return new PaperOrder(
                        userId, pairId, clientOrderId, side, OrderType.MARKET, null, null, positive(quantity), null)
                .futures(positionSide, reduceOnly);
    }

    /**
     * A Futures LIMIT order (TR-15).
     *
     * @param timeInForce GTC, IOC, FOK or GTX
     * @param price positive, on the pair's tick
     * @param quantity positive, on the pair's step
     * @param reduceOnly whether it may only make the position smaller
     */
    public static PaperOrder futuresLimit(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderSide side,
            PositionSide positionSide,
            TimeInForce timeInForce,
            BigDecimal price,
            BigDecimal quantity,
            boolean reduceOnly) {
        return new PaperOrder(
                        userId,
                        pairId,
                        clientOrderId,
                        side,
                        OrderType.LIMIT,
                        Objects.requireNonNull(timeInForce, "a LIMIT order has a time in force"),
                        positive(price),
                        positive(quantity),
                        null)
                .futures(positionSide, reduceOnly);
    }

    /**
     * A Futures conditional order (TR-20): STOP or TAKE_PROFIT, which places a LIMIT order at {@code price} once
     * triggered, or STOP_MARKET or TAKE_PROFIT_MARKET, which places a MARKET order. The side of the price it triggers on
     * follows from its type and side.
     *
     * @param timeInForce for STOP and TAKE_PROFIT; {@code null} for the market kinds
     * @param triggerPrice the exchange's triggerPrice, on the pair's tick
     * @param price for STOP and TAKE_PROFIT, on the pair's tick; {@code null} for the market kinds
     * @param quantity positive, on the pair's step; {@code null} with {@code closePosition}
     * @param closePosition whether it closes the whole position when triggered (market kinds only)
     */
    public static PaperOrder futuresConditional(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderType type,
            OrderSide side,
            PositionSide positionSide,
            TimeInForce timeInForce,
            BigDecimal triggerPrice,
            BigDecimal price,
            BigDecimal quantity,
            WorkingType workingType,
            boolean priceProtect,
            boolean reduceOnly,
            boolean closePosition) {
        if (!type.isFuturesConditional()) {
            throw new IllegalArgumentException(type + " is not a Futures conditional order");
        }
        boolean market = type.isFuturesMarketConditional();
        if (market != (price == null) || market != (timeInForce == null)) {
            throw new IllegalArgumentException(type + " takes a price and a time in force only as a limit kind");
        }
        if (closePosition != (quantity == null) || (closePosition && (!market || reduceOnly))) {
            throw new IllegalArgumentException("closePosition takes no quantity, no reduceOnly and a market kind");
        }
        PaperOrder order = new PaperOrder(
                        userId,
                        pairId,
                        clientOrderId,
                        side,
                        type,
                        timeInForce,
                        market ? null : positive(price),
                        quantity == null ? null : positive(quantity),
                        null)
                .futures(positionSide, reduceOnly);
        order.stopPrice = positive(triggerPrice);
        order.triggerCondition = type.futuresTriggerConditionFor(side);
        order.workingType = Objects.requireNonNull(workingType, "workingType must not be null");
        order.priceProtect = priceProtect;
        order.closePosition = closePosition;
        return order;
    }

    /**
     * A Futures TRAILING_STOP_MARKET (TR-21, plan 5.4): it follows the best price since it started, the highest for a
     * SELL and the lowest for a BUY, and triggers once the price comes back from it by {@code callbackRate} percent;
     * with an {@code activatePrice} it starts once the price reaches it (at or above for a SELL, at or below for a
     * BUY), without one at the first price after its placement. Once triggered it places a MARKET order.
     *
     * @param activatePrice where it starts following, on the pair's tick; {@code null} for at once
     * @param callbackRate the pull-back in percent, e.g. {@code 1} for 1 %
     * @param quantity positive, on the pair's step
     */
    public static PaperOrder futuresTrailing(
            UUID userId,
            UUID pairId,
            String clientOrderId,
            OrderSide side,
            PositionSide positionSide,
            BigDecimal activatePrice,
            BigDecimal callbackRate,
            BigDecimal quantity,
            WorkingType workingType,
            boolean reduceOnly) {
        PaperOrder order = new PaperOrder(
                        userId,
                        pairId,
                        clientOrderId,
                        side,
                        OrderType.TRAILING_STOP_MARKET,
                        null,
                        null,
                        positive(quantity),
                        null)
                .futures(positionSide, reduceOnly);
        order.stopPrice = activatePrice == null ? null : positive(activatePrice);
        order.callbackRate = positive(callbackRate);
        order.triggerCondition = OrderType.TRAILING_STOP_MARKET.futuresTriggerConditionFor(side);
        order.workingType = Objects.requireNonNull(workingType, "workingType must not be null");
        return order;
    }

    /**
     * Marks the order as placed by a triggered Futures conditional order, carrying the conditional order's plan: it
     * triggers on the matching thread, outside the {@link PlanOrderScope} the plan was applied in (RF-33). Called before
     * it is first stored.
     */
    public PaperOrder placedBy(PaperOrder conditional) {
        if (!conditional.getOrderType().isFuturesConditional() || marketType != MarketType.FUTURES) {
            throw new IllegalArgumentException("only a Futures conditional order places a Futures order");
        }
        this.parentOrderId = conditional.getId();
        if (planId == null) {
            this.planId = conditional.getPlanId();
        }
        return this;
    }

    /**
     * Whether the order can only make its Futures position smaller: reduce-only, or in hedge mode a SELL on the LONG
     * side or a BUY on the SHORT side (TR-14b, plan 4.4), which never reverses the position.
     */
    public boolean reducing() {
        return reduceOnly || closesHedgeSide();
    }

    /** Whether, in hedge mode, the order closes its side: SELL on LONG or BUY on SHORT (TR-14b). */
    public boolean closesHedgeSide() {
        return (positionSide == PositionSide.LONG && side == OrderSide.SELL)
                || (positionSide == PositionSide.SHORT && side == OrderSide.BUY);
    }

    /** Whether the order is a Futures conditional order (TR-20). */
    public boolean isConditional() {
        return orderType.isFuturesConditional();
    }

    /**
     * Ends a triggered Futures conditional order: FILLED once it placed the order it carries, the exchange's
     * TRIGGERED; or EXPIRED or REJECTED with the reason the trigger could not place it.
     */
    public void endTrigger(OrderStatus status, String reason, Instant at) {
        requireOpen("ended");
        if (!isConditional() || triggeredAt == null) {
            throw new IllegalStateException("order " + getId() + " is not a triggered conditional order");
        }
        end(status, reason, at);
    }

    /**
     * Sets when a GTD LIMIT order expires (TR-44). Called before it is first stored.
     *
     * @param goodTillDate the instant it expires at
     */
    public PaperOrder goodTill(Instant goodTillDate) {
        if (timeInForce != TimeInForce.GTD || this.goodTillDate != null || executedQuantity.signum() != 0) {
            throw new IllegalStateException("order " + getId() + " is " + timeInForce + ", not a new GTD order");
        }
        this.goodTillDate = Objects.requireNonNull(goodTillDate, "goodTillDate");
        return this;
    }

    /** Whether a working GTD order is due to expire at {@code at} (TR-44). */
    public boolean expiredBy(Instant at) {
        return goodTillDate != null && isOpen() && !at.isBefore(goodTillDate);
    }

    private PaperOrder futures(PositionSide positionSide, boolean reduceOnly) {
        this.marketType = MarketType.FUTURES;
        this.positionSide = Objects.requireNonNull(positionSide, "a Futures order has a position side");
        this.reduceOnly = reduceOnly;
        return this;
    }

    /**
     * Places the order in a group (TR-10). Called before it is first stored.
     *
     * @param pending whether it waits, PENDING_NEW, until its group's working order fills
     */
    public PaperOrder inList(UUID listId, boolean pending) {
        if (this.listId != null || executedQuantity.signum() != 0 || orderStatus != OrderStatus.NEW) {
            throw new IllegalStateException("order " + getId() + " is already placed");
        }
        this.listId = Objects.requireNonNull(listId, "listId must not be null");
        if (pending) {
            orderStatus = OrderStatus.PENDING_NEW;
        }
        return this;
    }

    /** Whether the order waits to be placed until its group's working order fills. */
    public boolean isPending() {
        return orderStatus == OrderStatus.PENDING_NEW;
    }

    /**
     * Places a pending order of a group, now that its working order filled at {@code at}: it works from then on, and
     * no price traded before then reaches it (D-77).
     */
    public void activate(Instant at) {
        if (!isPending()) {
            throw new IllegalStateException("order " + getId() + " is " + orderStatus + ", not PENDING_NEW");
        }
        orderStatus = OrderStatus.NEW;
        activatedAt = Objects.requireNonNull(at, "at must not be null");
    }

    /**
     * Ends a pending order of a group that could not be placed when its working order filled, e.g. for too little
     * free balance.
     *
     * @param reason a short code the order history shows
     */
    public void reject(String reason, Instant at) {
        if (!isPending()) {
            throw new IllegalStateException("order " + getId() + " is " + orderStatus + ", not PENDING_NEW");
        }
        end(OrderStatus.REJECTED, Objects.requireNonNull(reason, "reason"), at);
    }

    /** Whether a working order of this kind holds back what it needs: every kind but MARKET. */
    public boolean locks() {
        return orderType != OrderType.MARKET;
    }

    /** Whether the order waits for a trigger: a Spot stop, or a Futures conditional order (TR-20). */
    public boolean isTriggered() {
        return marketType == MarketType.SPOT ? orderType.isSpotStop() : orderType.isFuturesConditional();
    }

    /** Whether the order still waits for the price to trigger it. */
    public boolean awaitsTrigger() {
        return isTriggered() && triggeredAt == null && isOpen();
    }

    /** Whether the order has a trailing delta. */
    public boolean isTrailing() {
        return callbackRate != null;
    }

    /** The trailing delta in basis points, as the exchange's trailingDelta; {@code null} without one. */
    public Long trailingDelta() {
        return callbackRate == null ? null : callbackRate.movePointRight(2).longValueExact();
    }

    /**
     * When the order started waiting at its limit price: for a stop when it triggered, for a pending order of a group
     * when it was activated, for an amended Futures order when it was amended to a new price or a larger quantity,
     * otherwise when it was placed. A price traded before then never fills it (D-77).
     *
     * <p>Reference: Akidau, T. et al. (2015). The Dataflow Model. <i>PVLDB</i>, 8(12), 1792-1803 (event time, not
     * processing time: the same instant live and after a restart).
     */
    public Instant restingSince() {
        if (amendedAt != null) {
            return amendedAt;
        }
        if (triggeredAt != null) {
            return triggeredAt;
        }
        return activatedAt != null ? activatedAt : getCreatedAt();
    }

    /**
     * When a stop started being watched for its trigger: when a pending order of a group was activated, otherwise
     * when it was placed. A price traded before then never triggers it (D-77).
     */
    public Instant watchedSince() {
        return activatedAt != null ? activatedAt : getCreatedAt();
    }

    /** Records that the last price triggered the stop at {@code at}: from then on it works as the order it carries. */
    public void trigger(Instant at) {
        requireOpen("triggered");
        if (!awaitsTrigger()) {
            throw new IllegalStateException("order " + getId() + " is " + orderType + " and waits for no trigger");
        }
        triggeredAt = Objects.requireNonNull(at, "at must not be null");
    }

    /** Stores a trailing stop's best price so far, so a restart resumes from it. */
    public void moveExtreme(BigDecimal extreme) {
        if (!isTrailing() || !awaitsTrigger()) {
            throw new IllegalStateException("order " + getId() + " follows no best price");
        }
        trailingExtremePrice = positive(extreme).setScale(PRICE_SCALE, RoundingMode.HALF_EVEN);
    }

    /**
     * What a working Spot LIMIT order holds back for the quantity it has not executed yet: the quote it may spend for a
     * buy, the base it sells for a sell. A buy holds its price times that quantity rounded up to the amount scale, the
     * same figure {@link #buyCost} charges at that price, so a fill of the rest at the limit price spends exactly what
     * is locked.
     */
    public BigDecimal lockedAmount() {
        return lockedFor(remainingQuantity());
    }

    /** What the order holds back once {@code quantity} more of it has executed; zero once all of it has. */
    public BigDecimal lockedAfter(BigDecimal quantity) {
        return lockedFor(remainingQuantity().subtract(quantity));
    }

    /** The quantity not executed yet. */
    public BigDecimal remainingQuantity() {
        if (origQuantity == null) {
            throw new IllegalStateException("order " + getId() + " is sized by what it spends, not by a quantity");
        }
        return origQuantity.subtract(executedQuantity);
    }

    private BigDecimal lockedFor(BigDecimal quantity) {
        if (!locks()) {
            throw new IllegalStateException("order " + getId() + " is " + orderType + " and holds nothing back");
        }
        if (quantity.signum() < 0) {
            throw new IllegalArgumentException("order " + getId() + " has less than " + quantity.negate() + " left");
        }
        // A STOP_LOSS or TAKE_PROFIT buy has no price of its own: it holds back what it would pay at its stop.
        return side == OrderSide.BUY ? buyCost(limitPrice != null ? limitPrice : stopPrice, quantity) : quantity;
    }

    /** Whether the order still works. */
    public boolean isOpen() {
        return orderStatus.isOpen();
    }

    /**
     * Records one execution: {@code quantity} at {@code price}, for {@code quoteAmount}. The average price is the
     * quantity-weighted mean of the executions' prices. An order of a quantity becomes FILLED at {@code at} once all
     * of it has executed, PARTIALLY_FILLED before; one sized by what it spends stays PARTIALLY_FILLED until
     * {@link #completeFill}.
     */
    public void fill(BigDecimal quantity, BigDecimal price, BigDecimal quoteAmount, Instant at) {
        requireOpen("filled");
        positive(quantity);
        positive(price);
        BigDecimal executed = executedQuantity.add(quantity);
        if (origQuantity != null && executed.compareTo(origQuantity) > 0) {
            throw new IllegalArgumentException("order " + getId() + " of " + origQuantity.toPlainString() + " has "
                    + remainingQuantity().toPlainString() + " left, not " + quantity.toPlainString());
        }
        BigDecimal value = avgPrice == null ? BigDecimal.ZERO : avgPrice.multiply(executedQuantity);
        avgPrice = value.add(price.multiply(quantity)).divide(executed, PRICE_SCALE, RoundingMode.HALF_EVEN);
        executedQuantity = executed;
        cumQuoteAmount = cumQuoteAmount.add(positive(quoteAmount));
        if (origQuantity != null && executed.compareTo(origQuantity) == 0) {
            end(OrderStatus.FILLED, null, at);
        } else {
            orderStatus = OrderStatus.PARTIALLY_FILLED;
        }
    }

    /** Ends an order sized by what it spends, once it has spent what it could: FILLED at {@code at}. */
    public void completeFill(Instant at) {
        requireOpen("completed");
        if (executedQuantity.signum() == 0) {
            throw new IllegalStateException("order " + getId() + " has executed nothing to complete");
        }
        end(OrderStatus.FILLED, null, at);
    }

    /**
     * Amends a working Futures LIMIT order in place (TR-25, plan 5.7): its price and the quantity asked for, which stays
     * above what has executed. A new price or a larger quantity makes it wait again from {@code at}, behind what was
     * there before, as the exchange's order loses its place; a smaller quantity at the same price keeps its place.
     *
     * @param price positive, on the pair's tick
     * @param quantity more than the executed quantity, on the pair's step
     * @return whether the order waits again from {@code at}
     */
    public boolean amend(BigDecimal price, BigDecimal quantity, Instant at) {
        requireOpen("amended");
        if (marketType != MarketType.FUTURES || orderType != OrderType.LIMIT) {
            throw new IllegalStateException(
                    "order " + getId() + " is a " + marketType + " " + orderType + " order and cannot be amended");
        }
        if (amendCount >= MAX_AMENDMENTS) {
            throw new IllegalStateException("order " + getId() + " was amended " + amendCount + " times already");
        }
        positive(price);
        if (positive(quantity).compareTo(executedQuantity) <= 0) {
            throw new IllegalArgumentException("order " + getId() + " has executed " + executedQuantity.toPlainString()
                    + ", not less than " + quantity.toPlainString());
        }
        boolean requeued = limitPrice.compareTo(price) != 0 || quantity.compareTo(origQuantity) > 0;
        limitPrice = price;
        origQuantity = quantity;
        amendCount++;
        if (requeued) {
            amendedAt = Objects.requireNonNull(at, "at must not be null");
        }
        return requeued;
    }

    /** Flags a filled order that took more than the depth shown, the rest at the last level's price (Q-T7). */
    public void flagDepthExhausted() {
        if (orderStatus != OrderStatus.FILLED) {
            throw new IllegalStateException("order " + getId() + " is " + orderStatus + ", not FILLED");
        }
        statusReason = DEPTH_EXHAUSTED;
    }

    /** Ends a working order, or a pending order of a group, the Trader cancelled. */
    public void cancel(Instant at) {
        cancel(null, at);
    }

    /**
     * Ends a working order, or a pending order of a group, cancelled for a reason of the system rather than by the
     * Trader, e.g. its pair stopped trading.
     *
     * @param reason a short code the order history shows; {@code null} for a cancel of the Trader
     */
    public void cancel(String reason, Instant at) {
        if (!isPending()) {
            requireOpen("cancelled");
        }
        end(OrderStatus.CANCELED, reason, at);
    }

    /**
     * Ends an order its time in force does not let wait, e.g. an IOC or FOK limit the price has not reached.
     *
     * @param reason a short code the order history shows
     */
    public void expire(String reason, Instant at) {
        requireOpen("expired");
        end(OrderStatus.EXPIRED, Objects.requireNonNull(reason, "reason"), at);
    }

    /**
     * What a buy of {@code quantity} at {@code price} costs: rounded up to the amount scale, so the wallet never pays
     * less than the trade is worth.
     */
    public static BigDecimal buyCost(BigDecimal price, BigDecimal quantity) {
        return price.multiply(quantity).setScale(Rounding.AMOUNT_SCALE, RoundingMode.UP);
    }

    /**
     * What a sale of {@code quantity} at {@code price} brings: rounded down to the amount scale, so the wallet never
     * receives more than the trade is worth.
     */
    public static BigDecimal saleProceeds(BigDecimal price, BigDecimal quantity) {
        return price.multiply(quantity).setScale(Rounding.AMOUNT_SCALE, RoundingMode.DOWN);
    }

    private void end(OrderStatus status, String reason, Instant at) {
        orderStatus = status;
        statusReason = reason;
        closedAt = Objects.requireNonNull(at, "at must not be null");
    }

    // The service checks the status under the Trader's lock before it asks, so a finished order here is a defect.
    private void requireOpen(String action) {
        if (!isOpen()) {
            throw new IllegalStateException("order " + getId() + " is " + orderStatus + " and cannot be " + action);
        }
    }

    private static BigDecimal positive(BigDecimal value) {
        Objects.requireNonNull(value, "value must not be null");
        if (value.signum() <= 0) {
            throw new IllegalArgumentException("must be positive, was " + value.toPlainString());
        }
        return value;
    }
}

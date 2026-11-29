package com.cryptopilot.paper.entity;

import com.cryptopilot.common.entity.BaseEntity;
import com.cryptopilot.paper.model.enums.WalletType;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.Getter;

/**
 * One reset of both demo wallets to their opening grants, counted once against the paid period it was made in; each
 * wallet's worth just before and just after, so the PnL of the day leaves out what the reset brought into it (TR-28).
 *
 * <p>Rule: D-86, Q-T5 revised 2026-11-29.
 */
@Getter
@Entity
@Table(name = "wallet_reset")
@AttributeOverride(name = "id", column = @Column(name = "reset_id", nullable = false, updatable = false))
public class PaperWalletReset extends BaseEntity {

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "period_start", nullable = false, updatable = false)
    private Instant periodStart;

    @Column(name = "reset_at", nullable = false, updatable = false)
    private Instant resetAt;

    @Column(name = "worth_before_spot_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal worthBeforeSpotAmount;

    @Column(name = "worth_after_spot_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal worthAfterSpotAmount;

    @Column(name = "worth_before_futures_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal worthBeforeFuturesAmount;

    @Column(name = "worth_after_futures_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal worthAfterFuturesAmount;

    /** For JPA only. */
    protected PaperWalletReset() {}

    private PaperWalletReset(
            UUID userId, Instant periodStart, Instant resetAt, BigDecimal spotBefore, BigDecimal futuresBefore) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.periodStart = Objects.requireNonNull(periodStart, "periodStart must not be null");
        this.resetAt = Objects.requireNonNull(resetAt, "resetAt must not be null");
        if (periodStart.isAfter(resetAt)) {
            throw new IllegalArgumentException("a reset counts against a period that began before it");
        }
        this.worthBeforeSpotAmount = Objects.requireNonNull(spotBefore, "spotBefore must not be null");
        this.worthBeforeFuturesAmount = Objects.requireNonNull(futuresBefore, "futuresBefore must not be null");
        this.worthAfterSpotAmount = spotBefore;
        this.worthAfterFuturesAmount = futuresBefore;
    }

    /**
     * A reset of wallets worth {@code spotBefore} and {@code futuresBefore}; their worth after is recorded once the
     * balances moved.
     */
    public static PaperWalletReset of(
            UUID userId, Instant periodStart, Instant resetAt, BigDecimal spotBefore, BigDecimal futuresBefore) {
        return new PaperWalletReset(userId, periodStart, resetAt, spotBefore, futuresBefore);
    }

    /** Records each wallet's worth once both hold their grants again. */
    public void worthAfter(BigDecimal spot, BigDecimal futures) {
        this.worthAfterSpotAmount = Objects.requireNonNull(spot, "spot must not be null");
        this.worthAfterFuturesAmount = Objects.requireNonNull(futures, "futures must not be null");
    }

    /** What the reset brought into {@code wallet}: its worth after less its worth before, in USDT. */
    public BigDecimal broughtInto(WalletType wallet) {
        return wallet == WalletType.SPOT
                ? worthAfterSpotAmount.subtract(worthBeforeSpotAmount)
                : worthAfterFuturesAmount.subtract(worthBeforeFuturesAmount);
    }
}

package com.cryptopilot.paper.entity;

import com.cryptopilot.common.entity.BaseEntity;
import com.cryptopilot.paper.model.enums.WalletType;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.Getter;

/**
 * One reset of a demo wallet to its opening grant, counted against the paid period it was made in; the wallet's worth
 * just before and just after, so the PnL of the day leaves out what the reset brought in (TR-28).
 *
 * <p>Rule: D-86, Q-T5 revised 2026-11-28.
 */
@Getter
@Entity
@Table(name = "wallet_reset")
@AttributeOverride(name = "id", column = @Column(name = "reset_id", nullable = false, updatable = false))
public class PaperWalletReset extends BaseEntity {

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "wallet_type", nullable = false, length = 16, updatable = false)
    private WalletType walletType;

    @Column(name = "period_start", nullable = false, updatable = false)
    private Instant periodStart;

    @Column(name = "reset_at", nullable = false, updatable = false)
    private Instant resetAt;

    @Column(name = "worth_before_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal worthBeforeAmount;

    @Column(name = "worth_after_amount", nullable = false, precision = 28, scale = 8)
    private BigDecimal worthAfterAmount;

    /** For JPA only. */
    protected PaperWalletReset() {}

    private PaperWalletReset(
            UUID userId, WalletType walletType, Instant periodStart, Instant resetAt, BigDecimal worthBefore) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.walletType = Objects.requireNonNull(walletType, "walletType must not be null");
        this.periodStart = Objects.requireNonNull(periodStart, "periodStart must not be null");
        this.resetAt = Objects.requireNonNull(resetAt, "resetAt must not be null");
        if (periodStart.isAfter(resetAt)) {
            throw new IllegalArgumentException("a reset counts against a period that began before it");
        }
        this.worthBeforeAmount = Objects.requireNonNull(worthBefore, "worthBefore must not be null");
        this.worthAfterAmount = worthBefore;
    }

    /** A reset of the wallet worth {@code worthBefore}; its worth after is recorded once the balances moved. */
    public static PaperWalletReset of(
            UUID userId, WalletType walletType, Instant periodStart, Instant resetAt, BigDecimal worthBefore) {
        return new PaperWalletReset(userId, walletType, periodStart, resetAt, worthBefore);
    }

    /** Records the wallet's worth once it holds the grant again. */
    public void worthAfter(BigDecimal worth) {
        this.worthAfterAmount = Objects.requireNonNull(worth, "worth must not be null");
    }
}

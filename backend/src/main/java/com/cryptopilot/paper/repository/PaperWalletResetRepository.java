package com.cryptopilot.paper.repository;

import com.cryptopilot.paper.entity.PaperWalletReset;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** The resets of the demo wallets (D-86, Q-T5 revised 2026-11-29). */
public interface PaperWalletResetRepository extends JpaRepository<PaperWalletReset, UUID> {

    /** How many resets the Trader made at or after {@code from}: those of the paid period that began then. */
    long countByUserIdAndResetAtGreaterThanEqual(UUID userId, Instant from);

    /** What the Trader's resets at or after {@code from} brought into the two wallets together, in USDT. */
    @Query("select coalesce(sum(r.worthAfterSpotAmount - r.worthBeforeSpotAmount"
            + " + r.worthAfterFuturesAmount - r.worthBeforeFuturesAmount), 0) from PaperWalletReset r"
            + " where r.userId = :userId and r.resetAt >= :from")
    BigDecimal broughtInSince(@Param("userId") UUID userId, @Param("from") Instant from);
}

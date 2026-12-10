package com.cryptopilot.paper.service;

import com.cryptopilot.paper.dto.response.ResetQuotaResponse;
import com.cryptopilot.paper.dto.response.WalletResetResponse;
import java.util.UUID;

/**
 * Resets both demo wallets, Spot and Futures, to their opening grants in one go (D-86, Q-T5 revised 2026-11-29): a
 * PRO or PREMIUM Trader, a number of times per paid period, each reset counted once.
 */
public interface PaperWalletResetService {

    /**
     * Sets both wallets back to their opening grants, in one transaction. Nothing is deleted: the balances move
     * through RESET ledger rows, the coins of the Spot grant start their cost again at their price now, the journal's
     * open Spot records close, and the history stays. When both wallets already hold exactly their grants they are
     * left as they are and the reset is not counted. Every refusal comes before any change.
     *
     * @throws com.cryptopilot.common.exception.ResourceNotFoundException MSG41 when the account is not opened
     * @throws com.cryptopilot.common.exception.BusinessException {@code PLAN_FEATURE_NOT_INCLUDED} (MSG29) on a tier
     *     without resets, {@code PAPER_RESET_LIMIT_REACHED} (MSG27) once the period's resets are used,
     *     {@code PAPER_RESET_NO_PAID_PERIOD} on a paid tier held without a payment, {@code PAPER_RESET_OPEN_ORDERS}
     *     while either wallet has a working order, {@code PAPER_RESET_OPEN_POSITIONS}
     *     while the Futures wallet has an open position; the market pause of D-159 for either market
     */
    WalletResetResponse reset(UUID userId);

    /** The resets the Trader has in the current paid period. */
    ResetQuotaResponse quota(UUID userId);
}

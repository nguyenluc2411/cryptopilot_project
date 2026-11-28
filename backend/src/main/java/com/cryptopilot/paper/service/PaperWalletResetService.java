package com.cryptopilot.paper.service;

import com.cryptopilot.paper.dto.response.ResetQuotaResponse;
import com.cryptopilot.paper.dto.response.WalletResetResponse;
import com.cryptopilot.paper.model.enums.WalletType;
import java.util.UUID;

/**
 * Resets a demo wallet to its opening grant (D-86, Q-T5 revised 2026-11-28), as Binance Demo Trading resets the Spot
 * and the Futures account each on its own: a PRO or PREMIUM Trader, a number of times per paid period.
 */
public interface PaperWalletResetService {

    /**
     * Sets the wallet back to its opening grant. Nothing is deleted: the balances move through RESET ledger rows, the
     * coins of the Spot grant start their cost again at their price now, and the history stays. A wallet that already
     * holds exactly its grant is left as it is and the reset is not counted.
     *
     * @throws com.cryptopilot.common.exception.ResourceNotFoundException MSG41 when the account is not opened
     * @throws com.cryptopilot.common.exception.BusinessException {@code PLAN_FEATURE_NOT_INCLUDED} (MSG29) on a tier
     *     without resets, {@code PAPER_RESET_LIMIT_REACHED} (MSG27) once the period's resets are used,
     *     {@code PAPER_RESET_OPEN_ORDERS} while the wallet has a working order, {@code PAPER_RESET_OPEN_POSITIONS}
     *     while the Futures wallet has an open position
     */
    WalletResetResponse reset(UUID userId, WalletType wallet);

    /** The resets the Trader has in the current paid period. */
    ResetQuotaResponse quota(UUID userId);
}

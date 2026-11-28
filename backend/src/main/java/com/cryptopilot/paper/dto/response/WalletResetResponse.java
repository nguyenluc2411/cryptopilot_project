package com.cryptopilot.paper.dto.response;

/**
 * A wallet just reset to its opening grant, and the resets left in the period.
 *
 * @param wallet the wallet as it is now
 * @param quota the resets of the current paid period, this one counted
 */
public record WalletResetResponse(WalletResponse wallet, ResetQuotaResponse quota) {}

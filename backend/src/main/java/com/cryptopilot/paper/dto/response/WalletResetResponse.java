package com.cryptopilot.paper.dto.response;

/**
 * Both wallets just reset to their opening grants, and the resets left in the period.
 *
 * @param spot the Spot wallet as it is now
 * @param futures the Futures wallet as it is now
 * @param quota the resets of the current paid period, this one counted
 */
public record WalletResetResponse(WalletResponse spot, WalletResponse futures, ResetQuotaResponse quota) {}

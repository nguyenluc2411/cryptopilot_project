package com.cryptopilot.journal.dto.response;

import java.math.BigDecimal;

/**
 * One measured leak of the waterfall.
 *
 * <p>Rule: D-169 (2); BR-69, BR-70.
 *
 * @param trades the trades that leaked
 * @param amount the cost in the quote currency, 0 or more
 * @param r the cost in R, 0 or more
 */
public record InsightLeakResponse(long trades, BigDecimal amount, BigDecimal r) {}

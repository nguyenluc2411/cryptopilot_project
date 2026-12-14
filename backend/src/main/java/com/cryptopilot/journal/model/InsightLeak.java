package com.cryptopilot.journal.model;

import java.math.BigDecimal;

/**
 * One measured leak between the result the plans allowed and the net P/L.
 *
 * <p>Rule: D-169 (2); BR-69, BR-70.
 *
 * @param trades the trades that leaked, i.e. with a cost above 0
 * @param amount the sum of the cost in the quote currency, 0 when none
 * @param r the sum of the cost in R, 0 when none
 */
public record InsightLeak(long trades, BigDecimal amount, BigDecimal r) {}

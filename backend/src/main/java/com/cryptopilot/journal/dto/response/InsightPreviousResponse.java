package com.cryptopilot.journal.dto.response;

import java.time.LocalDate;

/**
 * The verdict of the period of the same length just before the one asked for, with the same filters, so the Trader
 * sees whether the edge grew or shrank.
 *
 * <p>Rule: D-169 (1); UC-25; BR-42, BR-70.
 *
 * @param from the first day of the previous period
 * @param to the first day no longer counted: the {@code from} of the period asked for
 * @param verdict the edge and the sample size of that period
 */
public record InsightPreviousResponse(LocalDate from, LocalDate to, InsightVerdictResponse verdict) {}

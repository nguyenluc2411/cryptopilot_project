package com.cryptopilot.journal.model.enums;

/**
 * What a lesson compares a group of trades with: the trades kept as planned when there are enough of them, otherwise
 * breaking even (0R).
 *
 * <p>Rule: D-169 (3).
 */
public enum InsightBaseline {
    /** The expectancy of the trades as planned. */
    AS_PLANNED,

    /** 0R, used when too few trades were kept as planned to measure them. */
    BREAKEVEN
}

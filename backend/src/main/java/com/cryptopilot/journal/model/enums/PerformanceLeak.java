package com.cryptopilot.journal.model.enums;

/**
 * A leak of the performance insights whose trades the journal can list, each counted as the insights count it: a
 * trade belongs to a leak when it cost that leak more than nothing.
 *
 * <p>Rule: D-169 (2).
 */
public enum PerformanceLeak {
    /** Trades entered at a worse price than the plan's: a positive entry deviation. */
    LATE_ENTRY,

    /** Trades whose gross loss went below −1R beyond what a late entry explains. */
    LOSS_BEYOND_STOP,

    /** Trades closed by hand below their maximum favourable excursion. */
    GIVEBACK
}

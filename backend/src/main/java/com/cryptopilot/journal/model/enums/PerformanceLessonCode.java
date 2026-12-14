package com.cryptopilot.journal.model.enums;

/**
 * The rule a performance lesson comes from. The client words the lesson from the code and its figures.
 *
 * <p>Rule: D-169 (3).
 */
public enum PerformanceLessonCode {
    /** Trades without a stop loss lost money. */
    NO_STOP_LOSS,

    /** Trades whose stop loss was widened did worse than the baseline. */
    STOP_WIDENED,

    /** Trades entered late did worse than the baseline. */
    LATE_ENTRY,

    /** Trades closed by hand did worse than the baseline. */
    MANUAL_CLOSE,

    /** Losing trades lost more than their planned risk. */
    LOSS_BEYOND_STOP,

    /** Trades entered soon after a loss did worse than the baseline (D-172). */
    AFTER_LOSS
}

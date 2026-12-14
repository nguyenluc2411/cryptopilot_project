package com.cryptopilot.journal.model.enums;

/**
 * A way a closed trade left its plan. A trade with none of them is "as planned"; a trade may have several.
 *
 * <p>Rule: D-169 (3); BR-69, BR-70.
 */
public enum PerformanceBreach {
    /** The trade had no stop loss, so its risk was never bounded and it has no R. */
    NO_STOP_LOSS,

    /** The stop loss was moved further from the entry after the fill. */
    STOP_WIDENED,

    /** The fill was worse than the planned entry by at least {@code ENTRY_DEVIATION_CONFIRM_R} (BR-69). */
    LATE_ENTRY,

    /** The Trader closed the position by hand instead of letting the stop loss or take profit close it. */
    MANUAL_CLOSE
}

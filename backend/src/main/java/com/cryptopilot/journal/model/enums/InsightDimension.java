package com.cryptopilot.journal.model.enums;

/**
 * What the edge groups of the performance insights split the trades by. A trade without the value (a manual trade has
 * no setup score or timeframe) belongs to no group of that dimension.
 *
 * <p>Rule: D-169 (1), D-172.
 */
public enum InsightDimension {
    /** The setup score of the plan, in bands of 0–39, 40–59, 60–79 and 80–100. */
    SETUP_SCORE,

    /** LONG or SHORT. */
    DIRECTION,

    /** The timeframe the plan was analysed on. */
    TIMEFRAME,

    /** The hour of entry, UTC+7, in six blocks of four hours. */
    HOUR
}

package com.cryptopilot.community.model.enums;

/**
 * Where a plan shared in a post stands now, read from trading and journal each time (D-165 (3)).
 *
 * <p>Rule: D-165 (3).
 */
public enum SharedPlanState {
    /** ACTIVE: the entry has not filled yet. */
    WAITING,
    /** The entry filled and the position is open. */
    OPEN,
    /** The position closed; the outcome carries the close reason and the realized R. */
    CLOSED,
    CANCELLED,
    EXPIRED,
    INVALIDATED
}

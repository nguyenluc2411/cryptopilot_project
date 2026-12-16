package com.cryptopilot.community.model.enums;

/**
 * When a plan was shared compared with its trade, so a reader can tell a call made in advance from a look back at a
 * finished trade (D-165 (3)).
 *
 * <p>Rule: D-165 (3).
 */
public enum SharedWhen {
    /** Before the entry filled, or the entry never filled. */
    BEFORE_FILL,
    /** After the entry filled and before the exit. */
    WHILE_OPEN,
    /** At or after the exit. */
    AFTER_CLOSE
}

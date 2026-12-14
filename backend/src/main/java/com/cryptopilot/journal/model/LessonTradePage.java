package com.cryptopilot.journal.model;

import java.util.List;
import java.util.UUID;

/**
 * One page of the trades a lesson counts, as ids in the order to show them, and how many there are in all.
 *
 * <p>Rule: D-169 (3), D-172.
 *
 * @param journalIds the ids of the page, the latest exit first
 * @param total every trade of the lesson
 */
public record LessonTradePage(List<UUID> journalIds, long total) {

    public LessonTradePage {
        journalIds = List.copyOf(journalIds);
    }
}

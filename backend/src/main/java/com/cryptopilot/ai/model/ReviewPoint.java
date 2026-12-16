package com.cryptopilot.ai.model;

import java.util.List;
import java.util.Objects;

/**
 * One point of a performance review and the codes of the figures it rests on (D-169 (5)).
 *
 * @param text the point, as the model wrote it
 * @param evidence the codes of the figures it cites, at least one
 */
public record ReviewPoint(String text, List<String> evidence) {

    public ReviewPoint {
        Objects.requireNonNull(text, "text");
        evidence = List.copyOf(evidence);
    }
}

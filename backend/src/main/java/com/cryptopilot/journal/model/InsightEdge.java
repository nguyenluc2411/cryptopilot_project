package com.cryptopilot.journal.model;

/**
 * One edge group of the performance insights: the trades that share one value of a dimension.
 *
 * <p>Rule: D-169 (1), D-172.
 *
 * @param key the value, e.g. {@code 60-79}, {@code LONG}, {@code 4h} or {@code 08-12}
 * @param figures the figures of its trades
 */
public record InsightEdge(String key, InsightGroup figures) {}

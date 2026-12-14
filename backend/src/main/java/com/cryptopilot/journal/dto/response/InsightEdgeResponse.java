package com.cryptopilot.journal.dto.response;

/**
 * One edge group: the trades that share one value of a dimension.
 *
 * <p>Rule: D-169 (1), D-172; UC-25.
 *
 * @param key the value: a setup score band ({@code 0-39}, {@code 40-59}, {@code 60-79}, {@code 80-100}), a direction,
 *     a timeframe, or an hour block of UTC+7 ({@code 00-04} … {@code 20-24})
 * @param figures the figures of its trades
 */
public record InsightEdgeResponse(String key, InsightGroupResponse figures) {}

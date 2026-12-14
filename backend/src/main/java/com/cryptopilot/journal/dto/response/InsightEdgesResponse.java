package com.cryptopilot.journal.dto.response;

import java.util.List;

/**
 * Where the Trader's edge is: the trades split by the setup score of their plan, their direction, the timeframe of
 * their analysis and their hour of entry. Each list holds only the values some trade has.
 *
 * <p>Rule: D-169 (1), D-172; UC-25; BR-42.
 *
 * @param setupScore by band of the setup score at plan, the lowest first
 * @param direction LONG and SHORT
 * @param timeframe 15m, 1h, 4h, 1d, in that order
 * @param hour by block of four hours of entry, UTC+7, the earliest first
 */
public record InsightEdgesResponse(
        List<InsightEdgeResponse> setupScore,
        List<InsightEdgeResponse> direction,
        List<InsightEdgeResponse> timeframe,
        List<InsightEdgeResponse> hour) {}

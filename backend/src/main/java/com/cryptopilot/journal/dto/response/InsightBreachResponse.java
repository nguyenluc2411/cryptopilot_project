package com.cryptopilot.journal.dto.response;

import com.cryptopilot.journal.model.enums.PerformanceBreach;

/**
 * The trades of one way of leaving the plan, with their figures.
 *
 * <p>Rule: D-169 (3).
 *
 * @param breach the way the trades left their plan
 * @param figures their figures
 */
public record InsightBreachResponse(PerformanceBreach breach, InsightGroupResponse figures) {}

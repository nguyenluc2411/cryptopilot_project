package com.cryptopilot.journal.dto.response;

import java.util.List;

/**
 * The trades kept as planned against those that left the plan, and each breach on its own. A trade may have several
 * breaches, so the breaches can add up to more than {@code offPlan}.
 *
 * <p>Rule: D-169 (3)(4).
 *
 * @param asPlanned the trades with no breach
 * @param offPlan the trades with at least one breach
 * @param breaches every breach, in the order of {@link com.cryptopilot.journal.model.enums.PerformanceBreach}
 */
public record InsightDisciplineResponse(
        InsightGroupResponse asPlanned, InsightGroupResponse offPlan, List<InsightBreachResponse> breaches) {}

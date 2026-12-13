package com.cryptopilot.journal;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * What the {@code journal} module tells other modules about one Trader's closed trades.
 *
 * <p>Rule: BR-42, BR-51, BR-70; TECHNICAL_DESIGN 7.14; D-111, D-165.
 */
public interface JournalApi {

    /**
     * The Trader's own performance over every closed simulated trade, for the AI Assistant's context snapshot. No plan
     * feature is checked here: the caller gates the use it makes of it ({@code AI_PERFORMANCE_CONTEXT}, BR-62).
     */
    PerformanceDigest performanceDigest(UUID userId);

    /**
     * How the trade of each plan among {@code planIds} that filled went, whoever owns it; a plan that never filled is
     * left out. For the outcome of plans shared in community posts, read once per page (D-165 (3)).
     */
    Map<UUID, PlanOutcome> planOutcomes(Collection<UUID> planIds);
}

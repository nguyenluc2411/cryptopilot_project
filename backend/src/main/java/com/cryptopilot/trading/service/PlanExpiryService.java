package com.cryptopilot.trading.service;

/**
 * Expires the ACTIVE plans whose expiry has come before their entry filled (NSF-09). Implemented by
 * {@link com.cryptopilot.trading.service.impl.PlanExpiryServiceImpl}.
 *
 * <p>Rule: NSF-09, BR-32; D-79.
 */
public interface PlanExpiryService {

    /**
     * Expires the due plans, the oldest expiry first, reading them {@code batchSize} at a time after the last plan
     * seen, for at most {@code maxBatches} pages; a page shorter than {@code batchSize} ends the run. Every plan of a
     * pair whose matching replay is running is left (D-79): the replay may still fill it from a candle before its
     * expiry. A plan that fails or is left is passed over, never read again in the same run.
     *
     * @return how many plans were expired
     */
    int expireDue(int batchSize, int maxBatches);
}

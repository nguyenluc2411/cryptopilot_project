package com.cryptopilot.community.model;

import com.cryptopilot.market.model.enums.MarketType;
import java.util.UUID;

/**
 * The filters of the community feed (SCR-24) as the client names them; every one is optional and they combine.
 *
 * <p>Rule: UC-26; SRS 3.7.1; D-99.
 *
 * @param coin only posts tagged with this coin symbol, e.g. {@code BTC}
 * @param market only posts about this market
 * @param author only posts of this member (D-99)
 * @param text only posts whose title or text contains this, 2 to 100 characters, case ignored (D-99)
 * @param withPlan only posts that share a plan, as the Plans tab of a member page lists them (D-165, T-157)
 * @param planId only the post that shares this plan, as a plan's page asks whether it was shared (D-165, T-166)
 */
public record FeedFilter(String coin, MarketType market, UUID author, String text, boolean withPlan, UUID planId) {

    /** No filter. */
    public static final FeedFilter NONE = new FeedFilter(null, null, null, null, false, null);
}

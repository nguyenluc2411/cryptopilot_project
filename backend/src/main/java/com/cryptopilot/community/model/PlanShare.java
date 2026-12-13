package com.cryptopilot.community.model;

import com.cryptopilot.trading.model.enums.Direction;
import java.util.Objects;
import java.util.UUID;

/**
 * A plan checked for sharing, before the post that shares it is written: its snapshot without the sharing time, the
 * pair's base coin the post is tagged with, and the plan's direction, which gives the post its default sentiment
 * (D-165 (4)).
 *
 * <p>Rule: UC-27; D-165.
 *
 * @param planId the plan
 * @param snapshot what the plan shows; its {@code sharedAt} is set when the post is written
 * @param baseCoinId the pair's base coin, or {@code null} when the pair is not found
 * @param direction LONG or SHORT
 */
public record PlanShare(UUID planId, PlanSnapshot snapshot, UUID baseCoinId, Direction direction) {

    public PlanShare {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(direction, "direction");
    }
}

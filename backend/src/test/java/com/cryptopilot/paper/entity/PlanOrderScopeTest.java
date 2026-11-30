package com.cryptopilot.paper.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.paper.model.enums.OrderSide;
import com.cryptopilot.paper.model.enums.PositionSide;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * An order stored inside a {@link PlanOrderScope} names the plan, unless it is the system's own: a liquidation or a
 * pair stop close placed on that thread never becomes the plan's order.
 *
 * <p>Rule: D-117; RF-33.
 */
class PlanOrderScopeTest {

    private final UUID plan = UUID.randomUUID();

    @Test
    void RF33_anOrderStoredInTheScope_namesThePlan() {
        PaperOrder order = PlanOrderScope.within(plan, () -> {
            PaperOrder placed = market();
            placed.takePlanOfScope();
            return placed;
        });

        assertThat(order.getPlanId()).isEqualTo(plan);
    }

    @Test
    void RF33_aSystemOrderStoredInTheScope_hasNoPlan() {
        PaperOrder order = PlanOrderScope.within(plan, () -> {
            PaperOrder liquidation = market().bySystem();
            liquidation.takePlanOfScope();
            return liquidation;
        });

        assertThat(order.getPlanId()).isNull();
    }

    private static PaperOrder market() {
        return PaperOrder.futuresMarket(
                UUID.randomUUID(), UUID.randomUUID(), "liq-1", OrderSide.SELL, PositionSide.BOTH, BigDecimal.ONE, true);
    }
}

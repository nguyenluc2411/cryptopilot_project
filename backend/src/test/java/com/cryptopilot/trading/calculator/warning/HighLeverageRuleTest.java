package com.cryptopilot.trading.calculator.warning;

import static org.assertj.core.api.Assertions.assertThat;

import com.cryptopilot.trading.calculator.PositionSizeCalculator;
import com.cryptopilot.trading.model.RiskInputRejected;
import com.cryptopilot.trading.model.enums.WarningSeverity;
import com.cryptopilot.trading.model.enums.WarningType;
import org.junit.jupiter.api.Test;

/**
 * HIGH_LEVERAGE around the maximum leverage of the Trader's risk profile (5x for BALANCED), never the old fixed 20x
 * (D-53, A-34).
 *
 * <p>Rule: BR-29, BR-66.
 */
class HighLeverageRuleTest {

    private final WarningRule rule = new HighLeverageRule();

    @Test
    void BR29_leverageEqualToTheProfile_raisesNothing() {
        assertThat(rule.evaluate(PlanFixture.futuresLong().leverage(5).build())).isEmpty();
    }

    @Test
    void BR29_leverageOneAboveTheProfile_isAWarning() {
        assertThat(rule.evaluate(PlanFixture.futuresLong().leverage(6).build())).hasValueSatisfying(w -> {
            assertThat(w.type()).isEqualTo(WarningType.HIGH_LEVERAGE);
            assertThat(w.severity()).isEqualTo(WarningSeverity.WARNING);
            assertThat(w.message()).contains("6x").contains("maximum of 5x");
        });
    }

    @Test
    void BR29_leverageOneBelowTheProfile_raisesNothing() {
        assertThat(rule.evaluate(PlanFixture.futuresLong().leverage(4).build())).isEmpty();
    }

    @Test
    void BR66_theAggressiveCeiling_isTheProfilesNotTwenty() {
        assertThat(rule.evaluate(
                        PlanFixture.futuresLong().profile("2", 10).leverage(10).build()))
                .isEmpty();
        assertThat(rule.evaluate(
                        PlanFixture.futuresLong().profile("2", 10).leverage(11).build()))
                .isPresent();
    }

    @Test
    void BR29_aSpotPlan_raisesNothing() {
        assertThat(rule.evaluate(PlanFixture.spot().build())).isEmpty();
    }

    /** A leverage below 1 is refused by the sizing (MSG15), so no plan with it ever reaches the warning. */
    @Test
    void BR21_aLeverageBelowOne_isRefusedBeforeAnyWarning() {
        assertThat(PositionSizeCalculator.calculate(
                        PlanFixture.futuresLong().leverage(0).riskInput()))
                .isInstanceOfSatisfying(RiskInputRejected.class, refused -> assertThat(refused.fieldErrors())
                        .containsEntry("leverage", "MSG15"));
    }

    /** A Spot plan with leverage is refused by the sizing (MSG01): HIGH_LEVERAGE is never its warning. */
    @Test
    void BR21_aSpotPlanWithLeverage_isRefusedBeforeAnyWarning() {
        assertThat(PositionSizeCalculator.calculate(
                        PlanFixture.spot().leverage(6).riskInput()))
                .isInstanceOfSatisfying(RiskInputRejected.class, refused -> assertThat(refused.fieldErrors())
                        .containsEntry("leverage", "MSG01"));
    }
}

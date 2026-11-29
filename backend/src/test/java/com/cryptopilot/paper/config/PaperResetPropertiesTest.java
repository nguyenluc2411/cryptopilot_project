package com.cryptopilot.paper.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cryptopilot.billing.model.enums.PlanTier;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The resets each tier allows per paid period (D-86, Q-T5 revised): a tier left out allows none. */
class PaperResetPropertiesTest {

    @Test
    void Q_T5_aTierLeftOut_allowsNoReset() {
        PaperResetProperties limits = new PaperResetProperties(Map.of(PlanTier.PRO, 5, PlanTier.PREMIUM, 10));

        assertThat(limits.allowed(PlanTier.PRO)).isEqualTo(5);
        assertThat(limits.allowed(PlanTier.FREE)).isZero();
        assertThat(new PaperResetProperties(null).allowed(PlanTier.PRO)).isZero();
    }

    @Test
    void Q_T5_aNegativeOrMissingCount_isRefusedAtStartUp() {
        Map<PlanTier, Integer> missing = new HashMap<>();
        missing.put(PlanTier.PRO, null);

        assertThatThrownBy(() -> new PaperResetProperties(Map.of(PlanTier.PRO, -1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaperResetProperties(missing)).isInstanceOf(IllegalArgumentException.class);
    }
}

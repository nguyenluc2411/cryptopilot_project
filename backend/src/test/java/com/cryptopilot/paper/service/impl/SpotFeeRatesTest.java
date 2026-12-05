package com.cryptopilot.paper.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.paper.config.PaperOrderProperties;
import com.cryptopilot.paper.model.enums.Liquidity;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/**
 * R1-12 (TC_SET_003), invariant: rate(l) = setting(SPOT_l_FEE) when stored, else the configured default. Matrix:
 * {MAKER, TAKER} × {setting stored, not stored}, and the reservation rate is the higher one.
 *
 * <p>Rule: TR-02; BR-36.
 */
class SpotFeeRatesTest {

    private final SystemSettingApi settings = mock(SystemSettingApi.class);
    private final PaperOrderProperties defaults =
            new PaperOrderProperties(new BigDecimal("0.001"), new BigDecimal("0.001"), 200, 5);
    private final SpotFeeRates rates = new SpotFeeRates(settings, defaults);

    @Test
    void storedSettings_areTheRates_notTheConfiguredDefaults() {
        when(settings.decimal("SPOT_MAKER_FEE")).thenReturn(new BigDecimal("0.0008"));
        when(settings.decimal("SPOT_TAKER_FEE")).thenReturn(new BigDecimal("0.002"));

        assertThat(rates.rate(Liquidity.MAKER)).isEqualByComparingTo("0.0008");
        assertThat(rates.rate(Liquidity.TAKER)).isEqualByComparingTo("0.002");
        assertThat(rates.highest()).isEqualByComparingTo("0.002");
    }

    @Test
    void aSettingNotStored_fallsBackToTheConfiguredDefault_only_forItself() {
        when(settings.decimal("SPOT_MAKER_FEE")).thenThrow(new IllegalStateException("not stored"));
        when(settings.decimal("SPOT_TAKER_FEE")).thenReturn(new BigDecimal("0.0005"));

        assertThat(rates.maker()).isEqualByComparingTo("0.001");
        assertThat(rates.taker()).isEqualByComparingTo("0.0005");
        assertThat(rates.highest()).isEqualByComparingTo("0.001");
    }

    @Test
    void aChangedSetting_isReadOnTheNextCall() {
        when(settings.decimal("SPOT_TAKER_FEE"))
                .thenReturn(new BigDecimal("0.001"))
                .thenReturn(new BigDecimal("0.003"));

        assertThat(rates.taker()).isEqualByComparingTo("0.001");
        assertThat(rates.taker()).isEqualByComparingTo("0.003");
    }
}

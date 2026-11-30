package com.cryptopilot.paper.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** One reset of both demo wallets: counted against a period that began before it, each wallet's worth kept. */
class PaperWalletResetTest {

    private static final Instant AT = Instant.parse("2026-11-29T10:00:00Z");

    @Test
    void Q_T5_aReset_keepsEachWalletsWorthBeforeAndAfter() {
        PaperWalletReset reset = PaperWalletReset.of(
                UUID.randomUUID(), AT.minusSeconds(3600), AT, new BigDecimal("9000"), new BigDecimal("6000"));

        assertThat(reset.getWorthAfterSpotAmount()).isEqualByComparingTo("9000");
        reset.worthAfter(new BigDecimal("10000"), new BigDecimal("5000"));

        assertThat(reset.getWorthBeforeSpotAmount()).isEqualByComparingTo("9000");
        assertThat(reset.getWorthAfterSpotAmount()).isEqualByComparingTo("10000");
        assertThat(reset.getWorthBeforeFuturesAmount()).isEqualByComparingTo("6000");
        assertThat(reset.getWorthAfterFuturesAmount()).isEqualByComparingTo("5000");
    }

    @Test
    void Q_T5_aReset_cannotCountAgainstAPeriodThatBeganAfterIt() {
        assertThatThrownBy(() ->
                        PaperWalletReset.of(UUID.randomUUID(), AT.plusSeconds(1), AT, BigDecimal.ONE, BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

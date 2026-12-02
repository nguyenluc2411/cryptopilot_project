package com.cryptopilot.paper.service.impl;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.paper.config.PaperOrderProperties;
import com.cryptopilot.paper.model.enums.Liquidity;
import java.math.BigDecimal;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The commission of paper Spot from the system settings {@code SPOT_MAKER_FEE} and {@code SPOT_TAKER_FEE}, read on
 * each fill so that an administrator's change applies to the next one, as {@link SettingFuturesCommissionPolicy}
 * does for Futures. A fill records the fee it paid, so a fill made before a change keeps its fee. They are the rates
 * the trading plan estimates with (RF-33, D-117: one engine). {@code cryptopilot.paper.order.spot-*-fee-rate} is only
 * the default while a setting is not stored.
 *
 * <p>Invariant (R1-12, TC_SET_003): rate(l) = setting(SPOT_l_FEE) when it is stored, else the configured default.
 *
 * <p>Rule: TR-02; BR-36; SRS 3.11.8.
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class SpotFeeRates {

    static final String MAKER = "SPOT_MAKER_FEE";
    static final String TAKER = "SPOT_TAKER_FEE";

    private static final Logger log = LoggerFactory.getLogger(SpotFeeRates.class);

    private final SystemSettingApi settings;
    private final PaperOrderProperties defaults;

    /** The rate of a fill: MAKER for one that waited in the book, TAKER for one that executed on arrival. */
    BigDecimal rate(Liquidity liquidity) {
        return liquidity == Liquidity.MAKER ? maker() : taker();
    }

    BigDecimal maker() {
        return read(MAKER, defaults.spotMakerFeeRate());
    }

    BigDecimal taker() {
        return read(TAKER, defaults.spotTakerFeeRate());
    }

    /** The higher of the two, which a reservation sets aside before it is known how the order fills. */
    BigDecimal highest() {
        return maker().max(taker());
    }

    private BigDecimal read(String key, BigDecimal fallback) {
        try {
            return settings.decimal(key);
        } catch (IllegalStateException missing) {
            log.warn("system setting {} not stored; paper Spot uses the default fee rate {}", key, fallback);
            return fallback;
        }
    }
}

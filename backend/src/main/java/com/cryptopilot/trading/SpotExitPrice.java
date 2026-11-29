package com.cryptopilot.trading;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The price a Spot record exits at when the system closes it, with the USDT value of one quote coin then, so its
 * result is written in USDT (RF-35).
 *
 * <p>Rule: D-86; RF-35.
 *
 * @param price the pair's last price
 * @param quoteUsdtRate the USDT value of one quote coin (1 for USDT), or {@code null} when none is known
 */
public record SpotExitPrice(BigDecimal price, BigDecimal quoteUsdtRate) {

    public SpotExitPrice {
        Objects.requireNonNull(price, "price");
    }
}

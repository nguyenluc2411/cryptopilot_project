package com.cryptopilot.market.event;

import com.cryptopilot.market.model.enums.MarketType;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * An administrator added a pair from the exchange's symbols (UC-45). It is INACTIVE with both markets off, so nobody
 * sees it yet; the event lets the pair be prepared while the administrator is still configuring it. NSF-02 stores its
 * candles and the coin description run reads its coin's name and logo, both after the addition commits, so the pair is
 * ready to show by the time it is turned on rather than tens of seconds after.
 *
 * <p>Rule: UC-45; BR-07; NSF-02; SRS 3.1.5; D-168.
 *
 * @param markets the markets the exchange trades the pair on when it was added; the only ones with candles to store
 */
public record PairRegistered(UUID pairId, String symbol, Set<MarketType> markets) {

    public PairRegistered {
        Objects.requireNonNull(pairId, "pairId must not be null");
        Objects.requireNonNull(symbol, "symbol must not be null");
        markets = Set.copyOf(Objects.requireNonNull(markets, "markets must not be null"));
    }
}

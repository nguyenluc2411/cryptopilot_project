package com.cryptopilot.market.client;

/**
 * A read of Binance's asset list that did not give the list: refused, failed, not answered in time, or unreadable.
 * Nothing depends on it but the coins' names and logos, which CoinPaprika then fills in.
 *
 * <p>Rule: SRS 3.1.5; D-167.
 */
public class BinanceAssetException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BinanceAssetException(String message, Throwable cause) {
        super(message, cause);
    }
}

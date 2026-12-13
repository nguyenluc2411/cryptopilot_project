package com.cryptopilot.market.client;

/**
 * One asset of Binance's asset list: its code, its display name and its logo.
 *
 * @param code the asset code, upper case, as the exchange's symbols use it, e.g. {@code BTC}
 * @param name the display name, e.g. {@code Bitcoin}; null when the list gives none
 * @param logoUrl the logo, an https address; null when the list gives none
 */
public record BinanceAsset(String code, String name, String logoUrl) {}

// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

/** The markets the tests record. A member takes its markets from the replicated config. */
public final class MarketConfig {

    public final int marketId;
    public final String symbol;
    public final long basePrice;   // Fixed-point (8 decimals)
    public final long maxPrice;    // Fixed-point (8 decimals)
    public final long tickSize;    // Fixed-point (8 decimals)

    private MarketConfig(int marketId, String symbol, long basePrice, long maxPrice, long tickSize) {
        this.marketId = marketId;
        this.symbol = symbol;
        this.basePrice = basePrice;
        this.maxPrice = maxPrice;
        this.tickSize = tickSize;
    }

    /**
     * Calculate number of price levels for this market.
     */
    public int getPriceLevels() {
        return (int) ((maxPrice - basePrice) / tickSize) + 1;
    }

    public static final MarketConfig BTC_USD = new MarketConfig(
        1, "BTC-USD", 5_000_000_000_000L, 15_000_000_000_000L, 100_000_000L); // 50,000 to 150,000, tick 1.00
    public static final MarketConfig ETH_USD = new MarketConfig(
        2, "ETH-USD", 100_000_000_000L, 1_000_000_000_000L, 50_000_000L);     // 1,000 to 10,000, tick 0.50
    public static final MarketConfig SOL_USD = new MarketConfig(
        3, "SOL-USD", 5_000_000_000L, 50_000_000_000L, 5_000_000L);           // 50 to 500, tick 0.05
    public static final MarketConfig XRP_USD = new MarketConfig(
        4, "XRP-USD", 50_000_000L, 1_000_000_000L, 100_000L);                 // 0.50 to 10.00, tick 0.001
    public static final MarketConfig DOGE_USD = new MarketConfig(
        5, "DOGE-USD", 5_000_000L, 100_000_000L, 10_000L);                    // 0.05 to 1.00, tick 0.0001

    public static final MarketConfig[] ALL_MARKETS = {
        BTC_USD, ETH_USD, SOL_USD, XRP_USD, DOGE_USD
    };

    /**
     * Get market config by ID.
     */
    public static MarketConfig getById(int marketId) {
        for (MarketConfig config : ALL_MARKETS) {
            if (config.marketId == marketId) {
                return config;
            }
        }
        return null;
    }

    /**
     * Get market config by symbol.
     */
    public static MarketConfig getBySymbol(String symbol) {
        for (MarketConfig config : ALL_MARKETS) {
            if (config.symbol.equals(symbol)) {
                return config;
            }
        }
        return null;
    }
}

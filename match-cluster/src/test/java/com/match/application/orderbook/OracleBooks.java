// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;

/**
 * The oracle of the array book: a second book, written apart from it ({@link DirectMatchingEngine}: arrays indexed by
 * price, a fixed number of orders per level), under the same engine. A log through both must give the same journal and
 * the same resting orders. Test code only: no build has it and no config selects it.
 */
public final class OracleBooks {

    private OracleBooks() {
    }

    /** Replace the empty books of {@code engine} (past its genesis) by the oracle's, with the recorded match cap. */
    public static Engine install(final Engine engine, final int maxOrdersPerLevel) {
        final EngineConfigState config = engine.getEngineConfig();
        for (final EngineConfigState.MarketDef m : config.markets) {
            final MatchingEngine book = engine.getEngine(m.marketId);
            if (!book.isBidEmpty() || !book.isAskEmpty()) {
                throw new IllegalStateException("market " + m.marketId + " has orders already");
            }
            engine.getEngines().put(m.marketId, new DirectMatchingEngine(m.minPrice, m.maxPrice, m.tickSize,
                    (int) config.maxMatchesPerOrder, maxOrdersPerLevel));
        }
        return engine;
    }
}

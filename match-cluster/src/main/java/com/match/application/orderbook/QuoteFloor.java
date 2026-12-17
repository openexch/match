// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import com.match.domain.FixedPoint;

/** One quote atom is the smallest amount that can settle a trade. */
public final class QuoteFloor {
    private QuoteFloor() {
    }

    /** The product is evaluated only when both factors are below 10^8, so it always fits. */
    public static boolean hasQuote(long price, long quantity) {
        return price > 0 && quantity > 0 && (price >= FixedPoint.SCALE_FACTOR
                || quantity >= FixedPoint.SCALE_FACTOR || price * quantity >= FixedPoint.SCALE_FACTOR);
    }

    /**
     * Both the proposed execution and any quantity left at the head must be tradable at the maker price.
     * Refusing the pair leaves the maker in its FIFO position for a later taker that can fill it cleanly.
     */
    static boolean canExecute(long price, long makerQty, long fillQty) {
        return hasQuote(price, fillQty) && (fillQty == makerQty || hasQuote(price, makerQty - fillQty));
    }
}

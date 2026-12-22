// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

/** The price range holds over every long, on both book implementations. */
public class PriceBoundsTest {

    private static final long MIN = 5_000_000L;
    private static final long TICK = 10_000L;
    private static final long MAX = MIN + 100 * TICK;

    private static List<MatchingEngine> engines() {
        return List.of(new ArrayMatchingEngine(MIN, MAX, TICK, 64, 10), new DirectMatchingEngine(MIN, MAX, TICK, 10, 8));
    }

    /** The lowest price whose distance to MIN is a whole number of ticks when it is computed in 64 bits. */
    private static long lowestAlignedByWrap() {
        long price = Long.MIN_VALUE;
        while ((price - MIN) % TICK != 0) {
            price++;
        }
        return price;
    }

    @Test
    public void aPriceBelowTheMinimumIsOutOfRangeHoweverLowItIs() {
        final long aligned = lowestAlignedByWrap();
        for (final MatchingEngine me : engines()) {
            for (final long price : new long[] {Long.MIN_VALUE, Long.MIN_VALUE + 1, aligned, aligned + TICK,
                    Long.MIN_VALUE + MIN - 1, Long.MIN_VALUE + MIN, -MIN, -TICK, -1, 0, 1, MIN - TICK, MIN - 1}) {
                assertEquals(me.getClass().getSimpleName() + " price " + price,
                        OrderRejectReason.PRICE_OUT_OF_RANGE, me.validateLimitPrice(price));
            }
        }
    }

    @Test
    public void theBandAndTheTickKeepTheirAnswers() {
        for (final MatchingEngine me : engines()) {
            assertEquals(OrderRejectReason.NONE, me.validateLimitPrice(MIN));
            assertEquals(OrderRejectReason.NONE, me.validateLimitPrice(MAX));
            assertEquals(OrderRejectReason.PRICE_OFF_TICK, me.validateLimitPrice(MIN + 1));
            assertEquals(OrderRejectReason.PRICE_OFF_TICK, me.validateLimitPrice(MAX + 1));
            assertEquals(OrderRejectReason.PRICE_OUT_OF_RANGE, me.validateLimitPrice(MAX + TICK));
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigState.MarketDef;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The values another program that computes the same must give, too. */
public class HeapPlanTest {

    private static EngineConfigState config(final long size, final int markets, final long capacity) {
        final MarketDef[] rows = new MarketDef[markets];
        for (int i = 0; i < markets; i++) {
            rows[i] = new MarketDef(i + 1, "M" + i, 1, 1_001, 1);
        }
        return EngineConfigState.of(1, "array", size, 10_000, 0, rows, 2, capacity, 7, 15);
    }

    private static long largest(final int heapMb, final int markets) {
        return HeapPlan.largestCapacity((long) heapMb << 20, config(65_536, markets, 1));
    }

    @Test
    public void theLargestCapacityOfAHeap() {
        assertEquals(114_341, largest(768, 40));
        assertEquals("the books alone are too large", 0, largest(768, 64));
        assertEquals(107_164, largest(1_024, 56));
        assertEquals(500_456, largest(1_536, 64));
        assertEquals(1_029_619, largest(2_048, 64));
        assertEquals(2_088_094, largest(3_072, 64));
        assertEquals("one array for a snapshot image", 10_129_639, largest(1 << 20, 64));
    }

    /** It is the limit of what is needed. */
    @Test
    public void oneMoreWouldNotFit() {
        for (final int markets : new int[]{1, 7, 64}) {
            final long heap = 512L << 20;
            final long c = HeapPlan.largestCapacity(heap, config(1_024, markets, 1));
            final long usable = heap / 100 * 85;
            assertTrue(c > 0 && HeapPlan.neededBytes(config(1_024, markets, c)) <= usable);
            assertTrue(HeapPlan.neededBytes(config(1_024, markets, c + 1)) > usable);
        }
    }

    /** Heap by heap: the ledger, its snapshot, the orders with their floors and the books. */
    @Test
    public void whatIsNeeded() {
        assertEquals(40 * 14_637_696L + 362 * 100_000 + 288 * 100_000 + 21_878_784,
                HeapPlan.neededBytes(config(65_536, 40, 100_000)));
    }
}

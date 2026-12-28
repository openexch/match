// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.domain.commands.DurableOrderIntent;
import org.agrona.collections.Long2LongHashMap;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * No single order pays for the size of the engine's node-local tables. What an order allocates shows it without a clock: a
 * table that rehashes as a whole allocates the new one under one order (64 MB at a million entries), one that grows in
 * steps a few pages.
 */
public class OrderNeverPaysForGrowthTest {

    /** A page of 32 KB of every table that can need one at the same order. */
    private static final long MOST_BYTES = 256 * 1_024;
    private static final int ORDERS = 1_400_000; // past the rehash of the old maps at 1,363,148 entries
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

    @Test
    public void noOrderPaysForTheGrowth() {
        final EngineConfigState.MarketDef[] markets = {new EngineConfigState.MarketDef(1, "M1", 1, 20_000, 1)};
        final Engine engine = Engine.deferredUntilConfig();
        final EngineConfigState config = EngineConfigState.of(1, EngineConfigState.IMPL_ARRAY, ORDERS, 100, 0, markets, 2,
                ORDERS, 7, 15);
        assertEquals(null, config.invalidReason());
        engine.createEnginesFromConfig(config);
        engine.bindFreshIdentity(7, 2, ORDERS);

        final DurableOrderIntent[] orders = new DurableOrderIntent[1_000];
        long most = 0;
        long mostAt = 0;
        for (int i = 0; i < ORDERS; i++) {
            if (i % orders.length == 0) {
                for (int k = 0; k < orders.length; k++) {
                    final long id = i + k + 1;
                    orders[k] = new DurableOrderIntent(id, 0, 5, id, 0, id % 2 == 0 ? 1 + id % 9_999 : 10_001 + id % 9_999,
                            100_000_000L, 0, 1, 0, 0, id % 2 == 0 ? 0 : 1, 0, 0);
                }
            }
            final long before = THREADS.getCurrentThreadAllocatedBytes();
            final int result = engine.acceptDurableV2(orders[i % orders.length], 0L, 1_000 + i);
            final long bytes = THREADS.getCurrentThreadAllocatedBytes() - before;
            if (result != 0) {
                throw new AssertionError("order " + i + ": result " + result);
            }
            if (i > 1_000 && bytes > most) { // classes and strings of the first ones
                most = bytes;
                mostAt = i;
            }
        }
        assertEquals("every order rests", ORDERS, engine.legIndex().size());
        assertTrue("order " + mostAt + " allocated " + most + " bytes", most <= MOST_BYTES);
    }

    /** Control: one map of the kind the engine had fails the same check. */
    @Test
    public void aMapThatRehashesIsSeen() {
        final Long2LongHashMap map = new Long2LongHashMap(-1L);
        long most = 0;
        for (int i = 0; i < ORDERS; i++) {
            final long before = THREADS.getCurrentThreadAllocatedBytes();
            map.put(i, i);
            most = Math.max(most, THREADS.getCurrentThreadAllocatedBytes() - before);
        }
        assertTrue(most + " bytes", most > 200 * MOST_BYTES);
    }
}

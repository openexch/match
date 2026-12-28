// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.domain.commands.DurableCommandOutcome;
import com.match.domain.commands.DurableOrderIntent;
import com.match.infrastructure.persistence.SnapshotCodec;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;

/** The two gauges of the fullest book side, over more than one market. */
public class FullestBookSideTest {

    private static final long ONE = 100_000_000L;
    private static final int BUY = 0, SELL = 1;

    private long next = 1;

    private DurableCommandOutcome create(final Engine e, final int market, final int side, final long price) {
        final long id = next++;
        return e.acceptDurable(new DurableOrderIntent(id, Engine.CMD_CREATE, 7, id, 0, price * ONE, ONE, 0, market,
                Engine.CMD_CREATE, 0, side, 0, 0), 1_000);
    }

    private static void assertFullest(final Engine e, final long orders, final long market) {
        assertEquals(orders, e.fullestBookSideOrders());
        assertEquals(market, e.fullestBookSideMarket());
    }

    @Test
    public void namesTheFullerSideOfTheFullestMarket() {
        final byte[] image;
        try (BehaviourTwoHarness h = BehaviourTwoHarness.configMode()) {
            final Engine e = h.engine;
            assertFullest(e, 0, 0);
            h.apply(BehaviourTwoHarness.fresh2(), 64);
            assertFullest(e, 0, 0);
            create(e, 1, BUY, 60_000);
            create(e, 1, SELL, 61_000);
            create(e, 1, SELL, 61_001);
            assertFullest(e, 2, 1); // the sides are not added up
            final EngineConfigState.MarketDef one = BehaviourTwoHarness.btcMarket()[0];
            e.appendMarket(new EngineConfigState.MarketDef(2, "NEW-USD", one.minPrice, one.maxPrice, one.tickSize), null);
            assertFullest(e, 2, 1);
            create(e, 2, BUY, 60_000);
            create(e, 2, BUY, 60_001);
            assertFullest(e, 2, 1); // the lowest id of two
            create(e, 2, BUY, 60_002);
            assertFullest(e, 3, 2);
            create(e, 2, SELL, 60_002); // fills the best bid
            create(e, 2, SELL, 60_001);
            assertFullest(e, 2, 1);
            create(e, 1, BUY, 61_000);
            create(e, 1, BUY, 61_001);
            create(e, 2, BUY, 60_003);
            assertFullest(e, 2, 2);
            final ExpandableArrayBuffer b = new ExpandableArrayBuffer();
            image = new byte[SnapshotCodec.serialize(e, TimeUnit.MICROSECONDS, b)];
            b.getBytes(0, image);
        }
        try (BehaviourTwoHarness h = BehaviourTwoHarness.configMode()) {
            SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(image), 0, image.length, h.engine);
            assertFullest(h.engine, 2, 2); // before any command
        }
    }
}

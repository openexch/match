// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.engine.EngineConfigState.MarketDef;
import com.match.application.orderbook.MatchingEngine;
import com.match.infrastructure.persistence.SnapshotCodec;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.EngineConfigState.*;
import static org.junit.Assert.*;

public class BookPreparationTest {
    private static final long ONE = 100_000_000L;
    private static final MarketDef LIVE = new MarketDef(1, "BTC-USD", ONE, 10 * ONE, ONE);
    private static final MarketDef ETH = new MarketDef(2, "ETH-USD", ONE, 10 * ONE, ONE);
    private static final MarketDef CROSS = new MarketDef(3, "ETH-BTC", ONE, 10 * ONE, ONE);
    private static final MarketDef NEXT = new MarketDef(4, "ADA-USD", ONE, 10 * ONE, ONE);

    private static EngineConfigState config(String impl, long version, MarketDef... markets) {
        return TestEngines.config(version, impl, IMPL_ARRAY.equals(impl) ? 80 : 0,
                10, IMPL_DIRECT.equals(impl) ? 8 : 0, markets);
    }

    private static byte[] snapshot(Engine engine) {
        ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        int size = SnapshotCodec.serialize(engine, TimeUnit.MICROSECONDS, b);
        return Arrays.copyOf(b.byteArray(), size);
    }

    @Test
    public void preparationKeepsTheLiveQueueAndDoesNotPublishARoute() {
        for (String impl : new String[]{IMPL_ARRAY, IMPL_DIRECT}) {
            Engine live = TestEngines.withGenesis(config(impl, 1, LIVE, ETH, CROSS));
            MatchingEngine book = live.getEngine(1);
            book.addOrderNoMatch(1, 101, true, 5 * ONE, ONE);
            book.addOrderNoMatch(2, 102, true, 5 * ONE, ONE);
            live.legIndex().put(1, 9001);
            live.legIndex().put(2, 9002);
            live.setTradeIdGenerator(1);
            byte[] before = snapshot(live);
            Engine restored = restore(before);
            MatchingEngine control = restore(before).getEngine(1);
            assertEquals(2, control.processLimitOrder(3, 103, false, 5 * ONE, 2 * ONE));

            for (Engine engine : new Engine[]{live, restored}) {
                MatchingEngine old = engine.getEngine(1);
                EngineConfigState config = engine.getEngineConfig();
                MatchingEngine next = Engine.prepareBook(config, NEXT, 80);
                assertEquals(old.getClass(), next.getClass());
                assertTrue(next.isBidEmpty());
                assertTrue(next.isAskEmpty());
                assertNull(engine.getEngine(NEXT.marketId));
                assertSame(old, engine.getEngine(1));
                assertSame(config, engine.getEngineConfig());
                assertArrayEquals(before, snapshot(engine));

                // An ordinary full-config replacement still can't add the proposed route.
                var state = new EngineConfigStateMachine(engine, () -> fail("unexpected failure"), null);
                assertEquals(EngineConfigStateMachine.Decision.REJECTED_CHANGE,
                        state.onEngineConfig(config(impl, 2, LIVE, ETH, CROSS, NEXT)));
                assertNull(engine.getEngine(NEXT.marketId));
                assertArrayEquals(before, snapshot(engine));
                assertEquals(2, old.processLimitOrder(3, 103, false, 5 * ONE, 2 * ONE));
                assertEquals(1, old.getMatchMakerOrderId(0));
                assertEquals(2, old.getMatchMakerOrderId(1));
                for (int i = 0; i < 2; i++) {
                    assertEquals(control.getMatchMakerOrderId(i), old.getMatchMakerOrderId(i));
                    assertEquals(control.getMatchPrice(i), old.getMatchPrice(i));
                    assertEquals(control.getMatchQuantity(i), old.getMatchQuantity(i));
                }
            }
        }
    }

    private static Engine restore(byte[] image) {
        Engine engine = Engine.deferredUntilConfig();
        assertEquals(0, SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(image),
                0, image.length, engine).rejectedOrders);
        return engine;
    }

    @Test
    public void collisionGeometryAndReservationChecksPrecedeAllocation() {
        for (String impl : new String[]{IMPL_ARRAY, IMPL_DIRECT}) {
            EngineConfigState current = config(impl, 1, LIVE);
            assertThrows(IllegalArgumentException.class, () -> Engine.prepareBook(current, NEXT, 79));
            for (MarketDef bad : new MarketDef[]{
                    new MarketDef(1, NEXT.symbol, ONE, 10 * ONE, ONE),
                    new MarketDef(2, LIVE.symbol, ONE, 10 * ONE, ONE),
                    new MarketDef(2, NEXT.symbol, ONE, 10 * ONE, 0),
                    new MarketDef(2, NEXT.symbol, ONE, 10 * ONE + 1, ONE)}) {
                assertThrows(IllegalArgumentException.class, () -> Engine.prepareBook(current, bad, 80));
            }
        }
        var huge = new MarketDef(2, NEXT.symbol, 1, 100_000_000, 1);
        assertThrows(IllegalArgumentException.class, () ->
                Engine.prepareBook(config(IMPL_DIRECT, 1, LIVE), huge, Integer.MAX_VALUE));
    }
}

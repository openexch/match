// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.index.SteadyLongMap;
import com.match.domain.FixedPoint;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Durability unit tests for {@link SnapshotCodec} — the byte format every restart and failover
 * recovers from. No Aeron: pure serialize/deserialize over in-memory buffers.
 */
public class SnapshotCodecTest {

    private static final long TRADE_ID_IN = 7L;

    /** Serialize → deserialize into a fresh engine restores books, generators, and scalars exactly. */
    @Test
    public void roundTripPreservesState() {
        Engine orig = varied();

        ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(TRADE_ID_IN); int len = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, buf);

        Engine restored = Engine.deferredUntilConfig();
        SnapshotCodec.Decoded d = SnapshotCodec.deserialize(buf, 0, len, restored);

        assertEquals("orderId generator", orig.getOrderIdGenerator(), restored.getOrderIdGenerator());
        assertEquals("tradeId generator carried", TRADE_ID_IN, d.tradeIdGenerator);
        assertEquals("cluster time unit carried", java.util.concurrent.TimeUnit.MICROSECONDS, d.clusterTimeUnit);
        assertEquals("no orders dropped", 0, d.rejectedOrders);

        // Books are byte-identical: getBidOrders/getAskOrders is the canonical book serialization.
        Int2ObjectHashMap<?>.KeyIterator it = orig.getEngines().keySet().iterator();
        while (it.hasNext()) {
            int m = it.nextInt();
            assertArrayEquals("bids for market " + m,
                    orig.getEngine(m).getBidOrders(), restored.getEngine(m).getBidOrders());
            assertArrayEquals("asks for market " + m,
                    orig.getEngine(m).getAskOrders(), restored.getEngine(m).getAskOrders());
        }
    }

    /** The same state serializes to byte-identical output every time (pins map/book iteration order). */
    @Test
    public void serializeIsByteDeterministic() {
        Engine orig = varied();

        ExpandableArrayBuffer b1 = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(TRADE_ID_IN); int l1 = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, b1);
        ExpandableArrayBuffer b2 = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(TRADE_ID_IN); int l2 = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, b2);

        assertEquals("payload length stable", l1, l2);
        assertArrayEquals("snapshot bytes must be deterministic", bytes(b1, l1), bytes(b2, l2));
    }

    /** decode → encode → decode → encode is stable: a restored snapshot re-serializes identically. */
    @Test
    public void restoreIsIdempotent() {
        Engine orig = varied();
        ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(TRADE_ID_IN); int len = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, buf);

        Engine e1 = Engine.deferredUntilConfig();
        SnapshotCodec.Decoded d1 = SnapshotCodec.deserialize(buf, 0, len, e1);
        ExpandableArrayBuffer r1 = new ExpandableArrayBuffer();
        int lr1 = SnapshotCodec.serialize(e1, java.util.concurrent.TimeUnit.MICROSECONDS, r1);

        Engine e2 = Engine.deferredUntilConfig();
        SnapshotCodec.Decoded d2 = SnapshotCodec.deserialize(r1, 0, lr1, e2);
        ExpandableArrayBuffer r2 = new ExpandableArrayBuffer();
        int lr2 = SnapshotCodec.serialize(e2, java.util.concurrent.TimeUnit.MICROSECONDS, r2);

        assertArrayEquals("re-serialized snapshot must be stable", bytes(r1, lr1), bytes(r2, lr2));
    }

    /**
     * The envelope is mandatory. An image whose first long is not the durable magic
     * (the v0.5.0-beta tag's raw layout, byte-identical in shape to an earlier bare image) is refused at the
     * codec, before a single field is read from it.
     */
    @Test
    public void imageWithoutDurableMagicIsRefused() {
        ExpandableArrayBuffer raw = new ExpandableArrayBuffer();
        int p = 0;
        raw.putLong(p, 9);  p += 8;   // orderIdGen (the tag layout starts here, no envelope)
        raw.putLong(p, 3);  p += 8;   // tradeIdGen
        raw.putInt(p, 0);   p += 4;   // numMarkets = 0
        raw.putInt(p, 0);   p += 4;   // omsMapCount = 0
        final int length = p;

        Engine e = com.match.application.engine.TestEngines.withCompiledMarkets();
        final long before = e.getOrderIdGenerator();
        IllegalStateException refused = org.junit.Assert.assertThrows(IllegalStateException.class,
                () -> SnapshotCodec.deserialize(raw, 0, length, e));
        assertEquals("snapshot envelope magic missing (length=" + length
                + "): refusing a bare or foreign snapshot image", refused.getMessage());
        assertEquals("nothing applied from the refused image", before, e.getOrderIdGenerator());
    }

    /**
     * A pre-match#25 snapshot without the trailing timer counter used to decode; it is a
     * bare image and is refused like every other magic-less one (no current writer produces it).
     */
    @Test
    public void bareSnapshotWithoutTrailingTimerIsRefused() {
        ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        int p = 0;
        b.putLong(p, 9);  p += 8;   // orderIdGen
        b.putLong(p, 3);  p += 8;   // tradeIdGen
        b.putInt(p, 0);   p += 4;   // numMarkets = 0 (and NO trailing timer field)
        final int length = p;

        Engine e = com.match.application.engine.TestEngines.withCompiledMarkets();
        IllegalStateException refused = org.junit.Assert.assertThrows(IllegalStateException.class,
                () -> SnapshotCodec.deserialize(b, 0, length, e));
        assertTrue(refused.getMessage(), refused.getMessage().startsWith("snapshot envelope magic missing"));
    }

    /** The orderId -> omsOrderId correlation map round-trips exactly and stays byte-deterministic. */
    @Test
    public void omsOrderIdMapRoundTripsExactly() {
        Engine orig = varied();
        // v9 added this map to the snapshot. Populate it with entries whose natural hash-map
        // iteration order is NOT ascending, so the round-trip proves both fidelity and the sort.
        // The keys are the six resting legs (R11: keys and resting legs in bijection); the values are re-set.
        long[][] pairs = {{6, 1700}, {3, 300}, {5, 4200}, {2, 800}, {4, 2500}, {1, 100}};
        for (long[] p : pairs) {
            orig.legIndex().put(p[0], p[1]);
        }

        ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(TRADE_ID_IN); int len = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, buf);

        Engine restored = Engine.deferredUntilConfig();
        SnapshotCodec.deserialize(buf, 0, len, restored);

        SteadyLongMap rm = restored.getOrderIdToOmsOrderId();
        assertEquals("oms map size restored", orig.getOrderIdToOmsOrderId().size(), rm.size());
        for (long[] p : pairs) {
            assertEquals("omsOrderId restored for orderId " + p[0], p[1], rm.get(p[0]));
        }

        // Determinism: the same populated state serializes byte-identically twice.
        ExpandableArrayBuffer buf2 = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(TRADE_ID_IN); int len2 = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, buf2);
        assertEquals("payload length stable with oms map", len, len2);
        assertArrayEquals("snapshot with oms map must be byte-deterministic", bytes(buf, len), bytes(buf2, len2));
    }

    /**
     * Determinism: the oms map is written ASCENDING by orderId, independent of insertion order.
     * {@link SteadyLongMap} holds its rows in the order of their history, not sorted, so without the sort
     * the serialized orderIds would follow that scrambled order and this fails — which is exactly the
     * cross-replica snapshot fork the sort prevents.
     */
    @Test
    public void omsOrderIdMapIsSerializedAscendingByOrderId() {
        Engine e = com.match.application.engine.TestEngines.withCompiledMarkets();
        long[] insertOrder = {17, 3, 42, 8, 25, 1, 99, 12, 6, 30, 2, 51};
        for (long id : insertOrder) {
            e.getOrderIdToOmsOrderId().put(id, id * 100);
        }

        ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        e.setTradeIdGenerator(TRADE_ID_IN); int len = SnapshotCodec.serialize(e, java.util.concurrent.TimeUnit.MICROSECONDS, buf);

        long[] serializedIds = extractOmsMapOrderIds(buf);
        long[] expected = insertOrder.clone();
        Arrays.sort(expected);
        assertArrayEquals("oms map orderIds must be written ascending (cross-replica determinism)",
                expected, serializedIds);
    }

    /** Walk the snapshot byte format and return the oms-map section's orderIds in wire order. */
    private static long[] extractOmsMapOrderIds(ExpandableArrayBuffer b) {
        int pos = 20; // The envelope (magic, version, length, CRC32C) is always there
        pos += 8; // orderIdGenerator
        pos += 8; // tradeIdGenerator
        int numMarkets = b.getInt(pos); pos += 4;
        for (int m = 0; m < numMarkets; m++) {
            pos += 4; // marketId
            int numBid = b.getInt(pos); pos += 4; pos += numBid * 4 * 8;
            int numAsk = b.getInt(pos); pos += 4; pos += numAsk * 4 * 8;
        }
        int count = b.getInt(pos); pos += 4;
        long[] ids = new long[count];
        for (int i = 0; i < count; i++) {
            ids[i] = b.getLong(pos); pos += 8; // orderId
            pos += 8;                           // omsOrderId
        }
        return ids;
    }

    // ---- helpers ----

    /** An engine with resting orders across several markets and price levels. */
    private static Engine varied() {
        Engine e = com.match.application.engine.TestEngines.withCompiledMarkets();
        placeLimit(e, Engine.MARKET_BTC_USD, 100, OrderSide.BID, 60_000.0, 1.0);
        placeLimit(e, Engine.MARKET_BTC_USD, 101, OrderSide.BID, 59_000.0, 2.0);
        placeLimit(e, Engine.MARKET_BTC_USD, 102, OrderSide.ASK, 61_000.0, 1.5);
        placeLimit(e, Engine.MARKET_BTC_USD, 103, OrderSide.ASK, 62_000.0, 0.25);
        placeLimit(e, Engine.MARKET_ETH_USD, 200, OrderSide.ASK, 3_000.0, 2.0);
        placeLimit(e, Engine.MARKET_SOL_USD, 300, OrderSide.BID, 200.0, 10.0);
        return e;
    }

    private static void placeLimit(Engine e, int market, long user, OrderSide side, double px, double qty) {
        CreateOrderCommand c = new CreateOrderCommand();
        c.setUserId(user);
        c.setOrderSide(side);
        c.setOrderType(OrderType.LIMIT);
        c.setPrice(FixedPoint.fromDouble(px));
        c.setQuantity(FixedPoint.fromDouble(qty));
        c.setTotalPrice(0);
        com.match.application.engine.TestEngines.accept(e, market, Engine.CMD_CREATE, c, 1000L);
    }

    private static byte[] bytes(ExpandableArrayBuffer b, int len) {
        return Arrays.copyOf(b.byteArray(), len);
    }
}

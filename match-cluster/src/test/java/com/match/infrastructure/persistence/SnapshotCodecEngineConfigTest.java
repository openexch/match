// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.orderbook.DirectIndexOrderBook;
import com.match.application.orderbook.DirectMatchingEngine;
import com.match.application.engine.MarketConfig;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * Slice C: the snapshot's trailing engineConfig block. With NO config recorded (before the genesis) no config
 * block is written and the image must be virgin. Every image carries the durable envelope 4; a bare image and the
 * retired envelope 3 (behaviour 1) are refused.
 */
public class SnapshotCodecEngineConfigTest {

    private static EngineConfigState customConfig() {
        return com.match.application.engine.TestEngines.config(5L, EngineConfigState.IMPL_ARRAY, 4096, 100, 0,
                new EngineConfigState.MarketDef[]{
                        new EngineConfigState.MarketDef(7, "AAA-USD", 500_000_000L, 1_500_000_000L, 500_000L),
                        new EngineConfigState.MarketDef(42, "ZZZ-USD", 1_000_000_000L, 2_000_000_000L, 1_000_000L),
                });
    }

    private static byte[] bytes(ExpandableArrayBuffer b, int len) {
        return Arrays.copyOf(b.byteArray(), len);
    }

    /** Config-bearing snapshot: byte-stable across two passes, and a fresh-from-snapshot
     *  config-mode engine rebuilds identically (same config, same books, same re-serialized bytes). */
    @Test
    public void configBearingSnapshotIsByteStableAndRebuildsIdentically() {
        Engine orig = com.match.application.engine.TestEngines.withGenesis(customConfig());
        orig.getEngine(7).addOrderNoMatch(1, 100, true, 600_000_000L, 5_000_000L);
        orig.getEngine(7).addOrderNoMatch(2, 101, false, 1_000_000_000L, 3_000_000L);
        orig.getEngine(42).addOrderNoMatch(3, 102, true, 1_500_000_000L, 1_000_000L);
        // Every resting leg carries its omsOrderId (R11: keys and resting legs in bijection).
        orig.legIndex().put(1, 9100);
        orig.legIndex().put(2, 9200);
        orig.legIndex().put(3, 9300);

        ExpandableArrayBuffer b1 = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(7L); int l1 = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, b1);
        ExpandableArrayBuffer b2 = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(7L); int l2 = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, b2);
        assertEquals("length stable across two passes", l1, l2);
        assertArrayEquals("config-bearing snapshot must be byte-deterministic", bytes(b1, l1), bytes(b2, l2));

        // Fresh config-mode node restores: engines are rebuilt FROM the recorded config, books land.
        Engine restored = Engine.deferredUntilConfig();
        SnapshotCodec.Decoded decoded = SnapshotCodec.deserialize(b1, 0, l1, restored);

        assertTrue("config block detected", decoded.engineConfigPresent);
        assertEquals("no order lost in the rebuild", 0, decoded.rejectedOrders);
        assertEquals("whole payload consumed", l1, decoded.bytesConsumed);
        assertNotNull(restored.getEngineConfig());
        assertTrue("recorded config restored exactly",
                restored.getEngineConfig().equalsConfig(orig.getEngineConfig()));
        assertTrue(restored.getEngine(7) instanceof ArrayMatchingEngine);
        assertArrayEquals("bids market 7", orig.getEngine(7).getBidOrders(), restored.getEngine(7).getBidOrders());
        assertArrayEquals("asks market 7", orig.getEngine(7).getAskOrders(), restored.getEngine(7).getAskOrders());
        assertArrayEquals("bids market 42", orig.getEngine(42).getBidOrders(), restored.getEngine(42).getBidOrders());
        assertEquals(9100L, restored.getOrderIdToOmsOrderId().get(1L));

        // ...and the rebuilt engine re-serializes to the SAME bytes (replica-identical snapshots).
        ExpandableArrayBuffer b3 = new ExpandableArrayBuffer();
        int l3 = SnapshotCodec.serialize(restored, java.util.concurrent.TimeUnit.MICROSECONDS, b3);
        assertArrayEquals("fresh-from-snapshot rebuild must re-serialize byte-identically",
                bytes(b1, l1), bytes(b3, l3));
    }

    /** Direct-impl config round-trips too (impl byte 1 + per-level cap). */
    @Test
    public void directImplConfigRoundTrips() {
        Engine orig = com.match.application.engine.TestEngines.withGenesis(
                com.match.application.engine.TestEngines.config(2L, EngineConfigState.IMPL_DIRECT, 0, 100, 8,
                new EngineConfigState.MarketDef[]{
                        new EngineConfigState.MarketDef(7, "AAA-USD", 500_000_000L, 1_500_000_000L, 500_000L)}));

        ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        orig.setTradeIdGenerator(1L); int len = SnapshotCodec.serialize(orig, java.util.concurrent.TimeUnit.MICROSECONDS, b);

        Engine restored = Engine.deferredUntilConfig();
        SnapshotCodec.Decoded decoded = SnapshotCodec.deserialize(b, 0, len, restored);
        assertTrue(decoded.engineConfigPresent);
        assertTrue(restored.getEngine(7) instanceof DirectMatchingEngine);
        assertTrue(restored.getEngineConfig().equalsConfig(orig.getEngineConfig()));
    }

    /**
     * A pre-genesis image (no engines, numMarkets 0, no config) is envelope 4 with the virgin body and the time
     * trailer only (no config, identity or ledger block), restores and serves.
     */
    @Test
    public void preGenesisConfigModeImageCarriesTheEnvelopeAndServes() {
        LaunchModeServices.Service source = new LaunchModeServices.Service(true);
        assertTrue(source.engine().getEngines().isEmpty());
        ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        int len = SnapshotCodec.serialize(source.engine(), java.util.concurrent.TimeUnit.MICROSECONDS, b);
        assertEquals("pre-genesis image = envelope + 8 + 8 + 4 (numMarkets 0) + 4 (omsMap 0) + time trailer"
                + " (no book clocks)", 20 + 8 + 8 + 4 + 4 + SnapshotCodec.TIME_TRAILER_FIXED_LENGTH, len);
        assertEquals(SnapshotCodec.DURABLE_MAGIC, b.getLong(0));
        assertEquals("envelope 4", SnapshotCodec.ENVELOPE_V4, b.getInt(8));

        LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        assertTrue("the node serves the image", node.load(Arrays.copyOf(b.byteArray(), len)));
        assertEquals(0, node.failFast.get());
        assertTrue(node.engine().getEngines().isEmpty());
    }

    /**
     * A deferred node restoring a config-less image that carries resting orders: there is no config to build engines
     * from and an image before the genesis must be virgin, so the codec refuses the image before anything is
     * installed; the service fail-fasts once and never serves. LegacySnapshotRefusedTest has the text.
     */
    @Test
    public void restoreOfLegacyBooksWithoutAConfigIsRefused() {
        // The writer never writes such an image (it refuses a non-virgin engine without a config): hand-built.
        ExpandableArrayBuffer body = new ExpandableArrayBuffer();
        int p = 0;
        body.putLong(p, 3); p += 8;                       // orderIdGen
        body.putLong(p, 1); p += 8;                       // tradeIdGen
        body.putInt(p, 2); p += 4;                        // numMarkets
        body.putInt(p, Engine.MARKET_BTC_USD); p += 4;
        body.putInt(p, 1); p += 4;                        // one bid
        body.putLong(p, 1); p += 8; body.putLong(p, 100); p += 8;
        body.putLong(p, 6_000_000_000_000L); p += 8; body.putLong(p, 100_000_000L); p += 8;
        body.putInt(p, 0); p += 4;                        // no asks
        body.putInt(p, Engine.MARKET_ETH_USD); p += 4;
        body.putInt(p, 0); p += 4;                        // no bids
        body.putInt(p, 1); p += 4;                        // one ask
        body.putLong(p, 2); p += 8; body.putLong(p, 101); p += 8;
        body.putLong(p, 300_000_000_000L); p += 8; body.putLong(p, 100_000_000L); p += 8;
        body.putInt(p, 0); p += 4;                        // omsMap count
        final byte[] image = LaunchModeServices.envelopeV4(Arrays.copyOf(body.byteArray(), p));

        Engine deferred = Engine.deferredUntilConfig();
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(image), 0, image.length, deferred));
        assertTrue(refused.getMessage(), refused.getMessage().startsWith(
                "[SNAPSHOT] refused: an image without an engineConfig block must be virgin"));
        assertTrue("no engines conjured from nothing", deferred.getEngines().isEmpty());
        assertTrue("nothing installed", deferred.isVirgin());

        LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        final String[] err = new String[1];
        final boolean[] served = new boolean[1];
        err[0] = LaunchModeServices.stderrOf(() -> served[0] = node.load(image));
        assertFalse("the node refuses the image", served[0]);
        assertEquals("failFast once", 1, node.failFast.get());
        assertTrue(err[0], err[0].contains(
                "CRITICAL: snapshot refused: [SNAPSHOT] refused: an image without an engineConfig block must be virgin"));
    }

    /** The compiled caps the test-factory engines record at their genesis. */
    @Test
    public void compiledCapsAreTheDocumentedDefaults() {
        assertEquals(64, DirectIndexOrderBook.DEFAULT_MAX_ORDERS_PER_LEVEL);
        assertEquals(10_000, ArrayMatchingEngine.MAX_MATCHES_PER_ORDER);
        assertEquals(10_000, DirectMatchingEngine.MAX_MATCHES_PER_ORDER);
    }
}

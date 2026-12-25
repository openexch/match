// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.application.engine.MarketConfig;
import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.orderbook.DirectIndexOrderBook;
import com.match.application.orderbook.DirectMatchingEngine;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.config;
import static org.junit.Assert.*;

/**
 * The node-local checks (a) supported behaviour, (b) wire ceiling within the jar, (c) wire ceiling at or above the
 * order wire of the recorded behaviour. A failure halts the node and never rejects; record 5 is not written by a
 * node that failed the check. A genesis no level up to the term leader's carries is INVALID instead.
 */
public class EngineConfigCrossCheckTest {

    private static byte[] imageAt(EngineConfigState config) {
        try (BehaviourTwoHarness h = BehaviourTwoHarness.configMode()) {
            h.apply(config, 64L);
            final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
            final int len = SnapshotCodec.serialize(h.engine, java.util.concurrent.TimeUnit.MICROSECONDS, buf);
            return Arrays.copyOf(buf.byteArray(), len);
        }
    }

    /**
     * {@code image} (an empty-ledger image) with the identity block naming {@code behaviour}, resealed: what a jar
     * that runs that behaviour wrote (this jar refuses such a genesis, so it cannot write the image itself).
     */
    private static byte[] withRecordedBehaviour(final byte[] image, final long behaviour) {
        final byte[] out = image.clone();
        final org.agrona.concurrent.UnsafeBuffer b = new org.agrona.concurrent.UnsafeBuffer(out);
        final int identity = out.length - SnapshotCodec.timeTrailerLength(out) - 21 - 41;
        assertEquals("the identity block", 3, out[identity]);
        assertEquals("the empty ledger v2 block", 4, out[identity + 41]);
        b.putInt(identity + 5, (int) behaviour);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(out, SnapshotCodec.ENVELOPE_HEADER_LENGTH, out.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        b.putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());
        return out;
    }

    /**
     * {@code image} (an empty-ledger image) with the identity block's wire ceiling set to {@code maxWireVersion},
     * resealed: what a jar that decodes that ceiling wrote (this jar refuses such a genesis).
     */
    private static byte[] withRecordedCeiling(final byte[] image, final long maxWireVersion) {
        final byte[] out = image.clone();
        final org.agrona.concurrent.UnsafeBuffer b = new org.agrona.concurrent.UnsafeBuffer(out);
        final int identity = out.length - SnapshotCodec.timeTrailerLength(out) - 21 - 41;
        assertEquals("the identity block", 3, out[identity]);
        assertEquals("the recorded ceiling", 14, b.getInt(identity + 13));
        b.putInt(identity + 13, (int) maxWireVersion);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(out, SnapshotCodec.ENVELOPE_HEADER_LENGTH, out.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        b.putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());
        return out;
    }

    /** Run {@code r} with System.err captured; return what was printed. */
    private static String stderrOf(Runnable r) {
        final PrintStream prior = System.err;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setErr(new PrintStream(out, true));
        try {
            r.run();
        } finally {
            System.setErr(prior);
        }
        return out.toString();
    }

    @Test
    public void freshAtUnsupportedBehaviourIsInvalidAndHaltsNothing() {
        try (BehaviourTwoHarness h = BehaviourTwoHarness.configMode()) {
            assertEquals(Decision.REJECTED_INVALID, h.apply(config(1, 3, G, 14, 50_000), 64L));
            assertNull("nothing recorded", h.engine.getEngineConfig());
            assertFalse("no identity", h.engine.meIdentity().isBound());
            assertEquals("a deterministic refusal, not a node-local halt", 0, h.failFast.get());
            assertTrue("record 5 NOT written", h.drain().isEmpty());
        }
    }

    /**
     * A genesis above the jar's ceiling is INVALID, nothing bound, nothing halts (like a genesis at an unsupported
     * behaviour).
     */
    @Test
    public void aGenesisAboveTheJarsCeilingIsInvalidAndHaltsNothing() {
        try (BehaviourTwoHarness h = BehaviourTwoHarness.configMode()) {
            assertEquals(Decision.REJECTED_INVALID, h.apply(config(1, 2, G, 15, 50_000), 64L));
            assertNull("nothing recorded", h.engine.getEngineConfig());
            assertFalse("no identity", h.engine.meIdentity().isBound());
            assertEquals("a deterministic refusal, not a node-local halt", 0, h.failFast.get());
            assertTrue("record 5 NOT written", h.drain().isEmpty());
        }
    }

    @Test
    public void restoreOfUnsupportedBehaviourOrCeilingHaltsWithExit78() {
        final byte[] behaviourThree = withRecordedBehaviour(imageAt(config(1, 2, G, 14, 50_000)), 3);
        final byte[] ceilingFifteen = withRecordedCeiling(imageAt(config(1, 2, G, 14, 50_000)), 15);
        // (a restore runs into a fresh engine only: the production engine)
        for (byte[] img : new byte[][]{behaviourThree, ceilingFifteen}) {
            final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
            svc.restore(img);
            assertEquals(1, svc.failFast.get());
            assertEquals("the exit-78 seam (a restart cannot fix the jar)", 1, svc.failFastIncompatible.get());
        }
        // A behaviour-2 image with supported values is served.
        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        node.restore(imageAt(config(1, 2, G, 14, 50_000)));
        assertEquals("a supported behaviour-2 image is served", 0, node.failFast.get());
    }

    @Test
    public void severalFailingChecksHaltOnce() {
        final byte[] img = withRecordedBehaviour(withRecordedCeiling(imageAt(config(1, 2, G, 14, 50_000)), 15), 3); // (a), (b)
        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        final String err = stderrOf(() -> node.restore(img));
        assertEquals("fail-fast at most once per entry point", 1, node.failFast.get());
        assertEquals(1, node.failFastIncompatible.get());
        for (String check : new String[]{"(a)", "(b)"}) {
            assertTrue(check + " logged: " + err, err.contains("CRITICAL (snapshot-restore): " + check));
        }
        assertFalse("(c) is not asked of a behaviour this jar does not know, and there is no (d): " + err,
                err.contains("(c)") || err.contains("(d)"));
    }

    /**
     * A restore that dropped an order never serves: a behaviour-2 image whose BTC bid sits above the recorded
     * market's price ceiling restores with one order the book refused, the codec refuses the image (R11) and the
     * node fail-fasts once.
     */
    @Test
    public void aRestoreThatDroppedAnOrderIsRefused() {
        final Engine source = com.match.application.engine.TestEngines.withCompiledMarkets("array");
        source.getEngine(Engine.MARKET_BTC_USD).addOrderNoMatch(1, 1, true,
                com.match.domain.FixedPoint.fromDouble(60_000.0), com.match.domain.FixedPoint.fromDouble(1.0));
        source.legIndex().put(1, 9001);
        final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        final int len = SnapshotCodec.serialize(source, java.util.concurrent.TimeUnit.MICROSECONDS, buf);
        final byte[] image = Arrays.copyOf(buf.byteArray(), len);
        // the bid's price: walk the markets (envelope 20, generators 16, market count 4) to BTC's one bid
        final org.agrona.concurrent.UnsafeBuffer b = new org.agrona.concurrent.UnsafeBuffer(image);
        int at = 20 + 16;
        final int markets = b.getInt(at);
        at += 4;
        int price = -1;
        for (int m = 0; m < markets; m++) {
            final int id = b.getInt(at);
            final int bids = b.getInt(at + 4);
            if (id == Engine.MARKET_BTC_USD) {
                assertEquals(1, bids);
                price = at + 8 + 16;
            }
            at += 8 + bids * 32;
            at += 4 + b.getInt(at) * 32;
        }
        assertEquals(com.match.domain.FixedPoint.fromDouble(60_000.0), b.getLong(price));
        b.putLong(price, com.match.domain.FixedPoint.fromDouble(200_000.0)); // above the $150k ceiling
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(image, SnapshotCodec.ENVELOPE_HEADER_LENGTH, image.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        b.putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());

        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        final boolean[] served = new boolean[1];
        final String err = stderrOf(() -> served[0] = node.load(image));
        assertFalse("a node that dropped an order never serves: " + err, served[0]);
        assertEquals("failFast once", 1, node.failFast.get());
        assertTrue(err, err.contains("CRITICAL: snapshot refused:"));
        assertTrue(err, err.contains("R11"));
    }

    /** On a build that knows behaviour 3 (order wire 15): an image with it under ceiling 14 is not served. */
    @Test
    public void restoreOfACeilingBelowTheBehavioursWireHalts() {
        final byte[] uncovered = withRecordedBehaviour(imageAt(config(1, 2, G, 14, 50_000)), 3);
        final byte[] covered = withRecordedBehaviour(
                withRecordedCeiling(imageAt(config(1, 2, G, 14, 50_000)), 15), 3);
        for (final byte[] image : new byte[][]{uncovered, covered}) {
            try (BehaviourTwoHarness h = new BehaviourTwoHarness(com.match.application.engine.NextBuild.engine())) {
                SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(image), 0, image.length, h.engine);
                final boolean[] served = new boolean[1];
                final String err = stderrOf(() -> served[0] = h.sm.checkAfterRestore());
                assertEquals(err, image == covered, served[0]);
                assertEquals(image == covered ? 0 : 1, h.failFast.get());
                assertEquals(err, image != covered, err.contains("CRITICAL (snapshot-restore): (c)"));
            }
        }
    }
}

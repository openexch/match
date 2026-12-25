// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.application.engine.NextBuild;
import com.match.domain.FixedPoint;
import com.match.domain.commands.DurableCommandOutcome;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static org.junit.Assert.*;

/**
 * Frames above the RECORDED wire ceiling. Decided from the
 * header and the replicated ceiling only, so every replica journals the same record at the same
 * position whatever its jar. Before a genesis the ceiling is the generation's lowest wire.
 */
public class AboveCeilingFrameTest {

    private static final long POS = 4_160L;
    private static final long TS = 77_000L;

    private static Replica freshAtTwo() {
        final Replica r = new Replica();
        r.apply(new Entry(engineConfig(1, 2, G, 14, 50_000), 64L, 1_000L));
        return r;
    }

    @Test
    public void templateNineAboveCeilingIsJournaledInvalidOnEveryReplica() {
        final byte[] v15 = withHeaderVersion(durable(7, 0, 100, 9001, 0, 0, 59_000, 1, 2, 0), 15);
        try (Replica a = freshAtTwo(); Replica b = freshAtTwo()) {
            final List<byte[]> fa = a.apply(new Entry(v15, POS, TS));
            final List<byte[]> fb = b.apply(new Entry(v15, POS, TS));
            assertEquals("one record", 1, fa.size());
            assertArrayEquals("byte-equal on both replicas", fa.get(0), fb.get(0));

            final var o = BehaviourTwoHarness.record3(fa.get(0));
            assertEquals(DurableCommandOutcome.INVALID, o.result());
            assertEquals("appliedPosition = log position", POS, o.appliedPosition());
            assertEquals("egressSeq = log position", POS, o.egressSeq());
            assertEquals("clusterTimeUs = dispatch timestamp", TS, o.clusterTimeUs());
            assertEquals(0L, o.orderId());
            assertEquals(-1, o.status());
            assertEquals(0, o.reason());
            assertEquals(0, o.oldCancelled());
            assertEquals("ledger size unchanged", 0, o.ledgerSize());
            assertEquals(2L, o.behaviorVersion());
            assertEquals(G, o.meEpoch());
            // The 14 intent fields are echoed.
            // BehaviourTwoLog.durable mints core-shaped ids (idHigh = omsOrderId, attempt << 2 | kind).
            assertEquals(9001L, o.commandIdHigh());
            assertEquals(7L << 2, o.commandIdLow());
            assertEquals(100L, o.userId());
            assertEquals(9001L, o.omsOrderId());
            assertEquals(0L, o.oldOrderId());
            assertEquals(FixedPoint.fromDouble(59_000), o.price());
            assertEquals(FixedPoint.fromDouble(1), o.quantity());
            assertEquals(0L, o.budget());
            assertEquals(BehaviourTwoHarness.MARKET, o.marketId());
            assertEquals(0, o.commandKind());
            assertEquals(0, o.orderType());
            assertEquals(0, o.orderSide());
            assertEquals(2, o.timeInForce());
            assertEquals(0L, o.expectedOldRemaining());

            for (Replica r : new Replica[]{a, b}) {
                assertEquals(1, r.demuxer.aboveCeilingInvalidCount());
                assertEquals(0, r.demuxer.schemaRejectCount());
                assertEquals(0, r.demuxer.decodeRejectCount());
                assertEquals("never recorded in the ledger", 0, r.h.engine.ledgerV2().size());
                assertTrue("no apply", r.h.engine.getEngine(BehaviourTwoHarness.MARKET).isBidEmpty());
                assertEquals(0, r.h.failFast.get());
            }

            // The next v14 frame applies.
            final List<byte[]> next = a.apply(new Entry(durableCreate(8, 100, 9002, 0, 59_000, 1), POS + 128, TS + 1));
            assertEquals(DurableCommandOutcome.APPLIED, BehaviourTwoHarness.record3(next.get(0)).result());
            assertEquals(1, a.h.engine.ledgerV2().size());
            assertFalse(a.h.engine.getEngine(BehaviourTwoHarness.MARKET).isBidEmpty());
        }
    }

    /**
     * Above the ceiling the root is a minimum, not the exact block: a later version may lengthen the block or append
     * fields this build cannot name. A longer block and trailing bytes both journal INVALID like the exact root; only a
     * block shorter than the known root is a shape refusal (nothing journaled).
     */
    @Test
    public void aboveCeilingTheRootIsAMinimumNotTheExactBlock() {
        final byte[] exact = withHeaderVersion(durable(7, 0, 100, 9001, 0, 0, 59_000, 1, 2, 0), 15);
        final int header = com.match.infrastructure.generated.MessageHeaderDecoder.ENCODED_LENGTH;
        final int root = Short.toUnsignedInt(java.nio.ByteBuffer.wrap(exact)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(0));

        final byte[] longerBlock = new byte[exact.length + 8];
        System.arraycopy(exact, 0, longerBlock, 0, header + root);
        System.arraycopy(exact, header + root, longerBlock, header + root + 8, exact.length - header - root);
        java.nio.ByteBuffer.wrap(longerBlock).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(0, (short) (root + 8));
        final byte[] trailing = java.util.Arrays.copyOf(exact, exact.length + 3);

        for (byte[] frame : new byte[][]{longerBlock, trailing}) {
            try (Replica r = freshAtTwo()) {
                final List<byte[]> f = r.apply(new Entry(frame, POS, TS));
                assertEquals("one record", 1, f.size());
                assertEquals(DurableCommandOutcome.INVALID, BehaviourTwoHarness.record3(f.get(0)).result());
                assertEquals(9001L, BehaviourTwoHarness.record3(f.get(0)).omsOrderId());
                assertEquals(1, r.demuxer.aboveCeilingInvalidCount());
                assertEquals("not a shape refusal", 0, r.demuxer.frameShapeRejectCount());
                assertEquals(0, r.h.failFast.get());
            }
        }

        final byte[] shorterBlock = exact.clone();
        java.nio.ByteBuffer.wrap(shorterBlock).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(0, (short) (root - 1));
        try (Replica r = freshAtTwo()) {
            assertEquals("nothing journaled", 0, r.apply(new Entry(shorterBlock, POS, TS)).size());
            assertEquals(1, r.demuxer.frameShapeRejectCount());
            assertEquals(0, r.demuxer.aboveCeilingInvalidCount());
            assertEquals(0, r.h.engine.ledgerV2().size());
        }
    }

    @Test
    public void otherTemplatesAboveCeilingAreCountedDrops() {
        try (Replica r = freshAtTwo()) {
            r.apply(new Entry(withHeaderVersion(retiredTemplate(2), 15), POS, TS));
            r.apply(new Entry(withHeaderVersion(engineConfig(2, 2, G, 14, 50_000), 15), POS + 128, TS));
            assertEquals(2, r.demuxer.aboveCeilingDropCount());
            assertEquals(0, r.demuxer.schemaRejectCount());
            assertEquals("the above-ceiling EngineConfig never reached the table", 1L,
                    r.h.engine.getEngineConfig().configVersion);
            assertEquals(1, r.h.decisions.size());
            assertTrue("no journal", r.h.drain().isEmpty());

            // Invalid intent above the ceiling -> decode reject, no journal (the UPDATE-only rule included).
            r.apply(new Entry(withHeaderVersion(durable(9, 0, 100, 9001, 0, 0, 59_000, 1, 0, 5), 15), POS + 256, TS));
            assertEquals("UPDATE-only field above the ceiling", 1, r.demuxer.decodeRejectCount());
            r.apply(new Entry(withHeaderVersion(durable(10, 0, 100, 9001, 0, 0, 59_000, 1, 3, 0), 15), POS + 384, TS));
            assertEquals("tif 3 above the ceiling", 2, r.demuxer.decodeRejectCount());
            assertEquals(0, r.demuxer.aboveCeilingInvalidCount());
            assertTrue(r.h.drain().isEmpty());
            assertEquals(0, r.h.engine.ledgerV2().size());
            assertEquals(0, r.demuxer.applyErrorCount());
        }
    }

    /**
     * A later jar (supported version 15) at recorded ceiling 14 journals a v15
     * template 9 as INVALID, byte-equal to a v14 member at the same position. The rule reads the
     * header and the recorded ceiling, never the jar's own version.
     */
    @Test
    public void aLaterJarAtTheRecordedCeilingJournalsInvalidLikeTheOthers() {
        final byte[] v15 = withHeaderVersion(durable(7, 0, 100, 9001, 0, 0, 59_000, 1, 0, 0), 15);
        try (Replica v14Jar = freshAtTwo();
             Replica v15Jar = new Replica(com.match.application.engine.Engine.deferredUntilConfig(), 15)) {
            v15Jar.apply(new Entry(engineConfig(1, 2, G, 14, 50_000), 64L, 1_000L));
            final List<byte[]> f14 = v14Jar.apply(new Entry(v15, POS, TS));
            final List<byte[]> f15 = v15Jar.apply(new Entry(v15, POS, TS));
            assertEquals(1, f15.size());
            assertEquals(DurableCommandOutcome.INVALID, BehaviourTwoHarness.record3(f15.get(0)).result());
            assertArrayEquals("same record on both jars", f14.get(0), f15.get(0));
            assertEquals(1, v15Jar.demuxer.aboveCeilingInvalidCount());
            assertEquals(0, v15Jar.h.engine.ledgerV2().size());
            assertEquals(0, v15Jar.h.failFast.get());

            // Other templates above the ceiling: the same counted drop on the later jar.
            v15Jar.apply(new Entry(withHeaderVersion(retiredTemplate(2), 15), POS + 128, TS));
            assertEquals(1, v15Jar.demuxer.aboveCeilingDropCount());
            assertEquals(0, v15Jar.demuxer.schemaRejectCount());
        }
        // Control: with ceiling 15 recorded the later jar applies the v15 frame (the seam is
        // not a drop of everything above 14). The genesis records 14 (this build refuses a genesis above the
        // ceiling its state machine decodes); the BUMP to 15 after it is replicated.
        try (Replica v15Jar = new Replica(com.match.application.engine.NextBuild.inTermOf(com.match.application.engine.NextBuild.engine(), 32L,
                com.match.application.engine.NextBuild.LEVEL), 15)) {
            v15Jar.apply(new Entry(engineConfig(1, 2, G, 14, 50_000), 64L, 1_000L));
            v15Jar.apply(new Entry(engineConfig(2, 2, G, 15, 50_000), 96L, 1_000L));
            assertEquals(15L, v15Jar.h.engine.getEngineConfig().maxWireVersion);
            final List<byte[]> f = v15Jar.apply(new Entry(v15, POS, TS));
            assertEquals(DurableCommandOutcome.APPLIED, BehaviourTwoHarness.record3(f.get(0)).result());
            assertEquals(1, v15Jar.h.engine.ledgerV2().size());
        }
    }

    // ---- before a genesis: this build beside the next one ----

    /** This build and the next one, both before the genesis, in a term whose leader runs {@code level}. */
    private static List<Replica> bothBuilds(final int level) {
        return List.of(new Replica(NextBuild.inTermOf(Engine.deferredUntilConfig(), 32L, level)),
                new Replica(NextBuild.inTermOf(NextBuild.engine(), 32L, level), NextBuild.ORDER_WIRE));
    }

    /** Header 15 is in the next build's range and above this one's: both drop it, and the same genesis at 14 goes. */
    @Test
    public void aGenesisAboveTheLowestWireIsDroppedByBothBuilds() {
        for (int level = 0; level <= NextBuild.LEVEL; level++) {
            final List<byte[]> after = new ArrayList<>();
            for (final Replica r : bothBuilds(level)) {
                try (r) {
                    final String at = "level " + level + ", " + r.h.engine.behaviors();
                    r.h.engine.advanceLogTime(TS); // the time of an entry counts on every member, dropped or not
                    final byte[] before = r.snapshot();
                    assertEquals(at, 0, r.apply(new Entry(
                            withHeaderVersion(engineConfig(1, 2, G, 14, 50_000), 15), POS, TS)).size());
                    assertTrue(at + ": never reached the table", r.h.decisions.isEmpty());
                    assertTrue(at, r.h.engine.isVirgin());
                    assertArrayEquals(at + ": no state changed", before, r.snapshot());
                    assertEquals(at, 1, r.demuxer.aboveCeilingDropCount());
                    assertEquals(at, 0, r.demuxer.schemaRejectCount());
                    assertEquals(at, 0, r.h.failFast.get());

                    assertEquals(at + ": record 5", 1,
                            r.apply(new Entry(engineConfig(1, 2, G, 14, 50_000), POS + 128, TS)).size());
                    assertEquals(at, List.of(EngineConfigStateMachine.Decision.FRESH), r.h.decisions);
                    after.add(r.snapshot());
                }
            }
            assertArrayEquals("both builds hold the same state", after.get(0), after.get(1));
        }
    }

    /** The same for a template that is served before a genesis: the question for the journal head. */
    @Test
    public void aHeadRequestAboveTheLowestWireIsDroppedByBothBuilds() {
        for (int level = 0; level <= NextBuild.LEVEL; level++) {
            for (final Replica r : bothBuilds(level)) {
                try (r) {
                    final String at = "level " + level + ", " + r.h.engine.behaviors();
                    final List<Long> asked = new ArrayList<>();
                    r.demuxer.setJournalHeadRequestHandler((session, term, timeUs) -> asked.add(term));
                    r.apply(new Entry(withHeaderVersion(JournalHeadRequestTest.headRequest(3, 5), 15), POS, TS));
                    assertTrue(at, asked.isEmpty());
                    assertEquals(at, 1, r.demuxer.aboveCeilingDropCount());
                    assertEquals(at, 0, r.demuxer.schemaRejectCount());
                    r.apply(new Entry(JournalHeadRequestTest.headRequest(4, 5), POS + 128, TS));
                    assertEquals(at, List.of(4L), asked);
                }
            }
        }
    }

    /** An order above the lowest wire has no epoch to be journaled under: the same drop as an order at 14. */
    @Test
    public void anOrderAboveTheLowestWireIsThePreGenesisDropOnBothBuilds() {
        for (final Replica r : bothBuilds(NextBuild.LEVEL)) {
            try (r) {
                final byte[] order = durableCreate(7, 100, 9001, 0, 59_000, 1);
                assertEquals(0, r.apply(new Entry(withHeaderVersion(order, 15), POS, TS)).size());
                assertEquals(0, r.apply(new Entry(order, POS + 128, TS)).size());
                assertEquals("both the same drop", 2, r.demuxer.preConfigOrderRejectCount());
                assertEquals(0, r.demuxer.schemaRejectCount());
                assertEquals(0, r.demuxer.aboveCeilingInvalidCount());
                assertEquals(0, r.demuxer.aboveCeilingDropCount());
                assertTrue(r.h.engine.isVirgin());
            }
        }
    }
}

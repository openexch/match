// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.determinism.RecordingEventSink;
import com.match.domain.FixedPoint;
import com.match.domain.commands.DurableOrderIntent;
import com.match.domain.commands.MutableDurableIntent;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.order;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.releaseFrame;
import static org.junit.Assert.*;

/**
 * This build runs behaviour 2 only (v1.0.0 starts from a clean genesis):
 * <ul>
 *   <li>before the genesis every order and release command is refused and nothing changes, on the demuxer and on
 *       every engine entry point behind it;</li>
 *   <li>a genesis records behaviour 2: an EngineConfig at behaviour 1 or 3 there is INVALID;</li>
 *   <li>a genesis needs a virgin engine;</li>
 *   <li>an image that records behaviour 1 is refused before anything is installed, and an image taken before the
 *       genesis must be virgin.</li>
 * </ul>
 */
public class BehaviourTwoOnlyTest {

    private static final int FORWARDER = MeSessionAuthorityTest.FORWARDER;
    private static final int GATEWAY = MeSessionAuthorityTest.GATEWAY;
    private static final int ADMIN = MeSessionAuthorityTest.ADMIN;

    // ---- before the genesis ----

    @Test
    public void commandsBeforeAnyConfigAreRefusedAndNothingChanges() {
        try (Replica r = new Replica()) {
            final byte[] before = r.snapshot();
            long p = 64;
            // the durable lane, from the class that may send it
            final List<byte[]> durable = List.of(
                    durableCreate(0, 100, 9001, 0, 59_000, 1),
                    durable(1, 1, 100, 9001, 1, 0, 0, 0, 0, 0),
                    durable(2, 2, 100, 9001, 1, 0, 58_000, 1, 0, FixedPoint.fromDouble(1)),
                    withHeaderVersion(durableCreate(3, 100, 9001, 0, 59_000, 1), 11),
                    releaseFrame(1, order(9001)));
            for (final byte[] f : durable) {
                assertTrue("nothing journaled", MeSessionAuthorityTest.applyAs(r, FORWARDER, new Entry(f, p += 128, p))
                        .isEmpty());
            }
            // the legacy lane, from a gateway
            for (final byte[] f : List.of(createOrder(100, 9001, 0, 59_000, 1), cancelOrder(100, 1),
                    updateOrder(100, 1, 0, 58_000, 1))) {
                assertTrue(MeSessionAuthorityTest.applyAs(r, GATEWAY, new Entry(f, p += 128, p)).isEmpty());
            }
            assertEquals("every durable and release frame refused before the genesis", durable.size(),
                    r.demuxer.preConfigOrderRejectCount());
            assertEquals(3, r.demuxer.legacyLaneRejectCount());
            assertEquals(0, r.demuxer.unauthorizedRejectCount());
            assertEquals(0, r.demuxer.decodeRejectCount());
            assertEquals(0, r.demuxer.applyErrorCount());
            assertEquals(0, r.demuxer.createOrderCount());
            assertEquals("the engine belt was never reached", 0, r.h.engine.unconfiguredRefusalCount());
            assertTrue("nothing changed", r.h.engine.isVirgin());
            assertTrue(r.h.engine.getEngines().isEmpty());
            assertEquals(0L, r.h.engine.meIdentity().nextJournalSeq());
            assertArrayEquals("the log time alone moved", LaunchModeServices.stateWithoutLogTime(before),
                    LaunchModeServices.stateWithoutLogTime(r.snapshot()));

            // Positive control: after the genesis the same create is applied.
            MeSessionAuthorityTest.applyAs(r, ADMIN, new Entry(engineConfig(1, 2, G, 13, 1_000), p += 128, p));
            assertEquals(List.of(Decision.FRESH), r.h.decisions);
            assertFalse(MeSessionAuthorityTest.applyAs(r, FORWARDER,
                    new Entry(durableCreate(0, 100, 9001, 0, 59_000, 1), p += 128, p)).isEmpty());
            assertEquals(1, r.demuxer.createOrderCount());
            assertFalse(r.h.engine.getEngine(1).isBidEmpty());
        }
    }

    /** The engine belt: every entry that changes replicated state refuses before the genesis, counted, nothing published. */
    @Test
    public void everyEngineEntryRefusesBeforeTheGenesis() {
        final Engine engine = Engine.deferredUntilConfig();
        final RecordingEventSink sink = new RecordingEventSink();
        sink.recordOutcomes();
        engine.setEventPublisher(sink);
        final DurableOrderIntent create = new DurableOrderIntent(9001, 0, 100, 9001, 0,
                FixedPoint.fromDouble(59_000), FixedPoint.fromDouble(1), 0, 1, 0, 0, 0);
        final MutableDurableIntent view = new MutableDurableIntent().set(9001, 0, 100, 9001, 0,
                FixedPoint.fromDouble(59_000), FixedPoint.fromDouble(1), 0, 1, 0, 0, 0, 0, 0);
        assertEquals(Engine.REFUSED_UNCONFIGURED, engine.acceptDurableV2(view, 1_000L));
        assertNull("the record-returning entry refuses too", engine.acceptDurable(create, 1_001L));
        assertEquals(Engine.REFUSED_UNCONFIGURED, engine.journalInvalidWire(view, 1_002L));
        engine.journalInvalid(view, 1_003L);
        engine.applyRelease(1, 1, new long[] {9001}, new long[] {0}, new int[] {1});
        assertEquals(5, engine.unconfiguredRefusalCount());
        assertTrue("nothing changed", engine.isVirgin());
        assertEquals("nothing published", List.of(), sink.events());
    }

    // ---- the genesis ----

    @Test
    public void aGenesisAtBehaviourOneOrThreeIsInvalid() {
        for (final long t : new long[] {1, 3}) {
            try (Replica r = new Replica()) {
                assertTrue(MeSessionAuthorityTest.applyAs(r, ADMIN,
                        new Entry(engineConfig(1, t, G, 13, 1_000), 64L, 1_000L)).isEmpty());
                assertEquals("behaviour " + t, List.of(Decision.REJECTED_INVALID), r.h.decisions);
                assertNull(r.h.engine.getEngineConfig());
                assertTrue(r.h.engine.isVirgin());
                assertEquals("a refused genesis halts nothing", 0, r.h.failFast.get());
                // the behaviour-2 genesis then binds
                assertEquals(1, MeSessionAuthorityTest.applyAs(r, ADMIN,
                        new Entry(engineConfig(1, 2, G, 13, 1_000), 192L, 1_001L)).size());
                assertEquals(Decision.FRESH, r.h.decisions.get(1));
                assertEquals(G, r.h.engine.meIdentity().meEpoch());
            }
        }
    }

    @Test
    public void aGenesisOnANonVirginEngineIsInvalid() {
        try (Replica r = new Replica()) {
            r.h.engine.setTradeIdGenerator(9);
            assertTrue(MeSessionAuthorityTest.applyAs(r, ADMIN,
                    new Entry(engineConfig(1, 2, G, 13, 1_000), 64L, 1_000L)).isEmpty());
            assertEquals(List.of(Decision.REJECTED_INVALID), r.h.decisions);
            assertEquals(1, r.h.sm.nonVirginGenesisCount());
            assertNull(r.h.engine.getEngineConfig());
            assertFalse(r.h.engine.meIdentity().isBound());
        }
    }

    // ---- images ----

    /** The committed behaviour-1 image (the last build that ran behaviour 1 wrote it) never serves. */
    @Test
    public void aSnapshotRecordingBehaviourOneIsRefusedAndTheNodeNeverServes() throws Exception {
        final byte[] behaviourOne = Files.readAllBytes(
                Path.of("src", "test", "resources", "snapshot-layouts", "match-envelope3-behaviour1.image"));
        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        final boolean[] served = new boolean[1];
        final String err = LaunchModeServices.stderrOf(() -> served[0] = node.load(behaviourOne));
        assertFalse("refused", served[0]);
        assertEquals("failFast once", 1, node.failFast.get());
        assertTrue(err, err.contains("CRITICAL: snapshot refused"));
        assertTrue(err, err.contains("layout v3 (tag 3) refused"));
        assertTrue("nothing installed", node.engine().isVirgin());
    }

    /** An image before the genesis restores only when it is virgin; one that holds state is refused. */
    @Test
    public void anImageWithoutAConfigMustBeVirgin() {
        final org.agrona.ExpandableArrayBuffer body = new org.agrona.ExpandableArrayBuffer();
        int p = 0;
        body.putLong(p, 1); p += 8;     // orderIdGen
        body.putLong(p, 1); p += 8;     // tradeIdGen
        body.putInt(p, 0); p += 4;      // no market
        body.putLong(p, 0); p += 8;     // timer
        body.putInt(p, 0); p += 4;      // empty omsMap
        final byte[] virgin = LaunchModeServices.envelopeV4(java.util.Arrays.copyOf(body.byteArray(), p));
        final Engine restored = Engine.deferredUntilConfig();
        SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(virgin), 0, virgin.length, restored);
        assertTrue("the virgin image restores", restored.isVirgin());

        body.putLong(8, 2);             // a trade id was allocated: state with no config to own it
        final byte[] moved = LaunchModeServices.envelopeV4(java.util.Arrays.copyOf(body.byteArray(), p));
        final Engine target = Engine.deferredUntilConfig();
        final String why = assertThrows(IllegalStateException.class, () -> SnapshotCodec.deserialize(
                new org.agrona.concurrent.UnsafeBuffer(moved), 0, moved.length, target)).getMessage();
        assertTrue(why, why.contains("an image without an engineConfig block must be virgin"));
        assertTrue("nothing installed", target.isVirgin());
    }
}

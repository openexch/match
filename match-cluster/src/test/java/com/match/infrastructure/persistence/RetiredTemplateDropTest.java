// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.determinism.RecordingEventSink;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static org.junit.Assert.*;

/**
 * A frame whose template id this build does not serve on ingress (the retired ids 1, 2, 3, 7 and 28, an egress-only
 * id, any unknown id) is dropped after the header gates, the above-ceiling check and the class rows, before and
 * after the genesis: counted ({@code match_ingress_unknown_template_drops_total}) and logged, no mutation, no egress,
 * no journal.
 */
public class RetiredTemplateDropTest {

    /** Retired ids, an egress-only id (ClusterHeartbeat 21) and an id no schema ever named. */
    private static final int[] NOT_SERVED = {1, 2, 3, 7, 28, 21, 999};

    private static List<byte[]> notServed() {
        final java.util.ArrayList<byte[]> out = new java.util.ArrayList<>();
        for (int t : NOT_SERVED) {
            out.add(retiredTemplate(t));
        }
        return out;
    }

    @Test
    public void notServedTemplatesAreCountedDropsAfterTheGenesis() {
        try (Run r = fresh(1_000)) {
            final long leg = appliedOrderId(r.send(create(77, 0, 100, 0, 59_000, 1)));
            assertTrue(leg > 0);
            final byte[] before = r.r.snapshot();
            final long gen = r.engine().getOrderIdGenerator();
            final List<byte[]> frames = notServed();
            for (int i = 0; i < frames.size(); i++) {
                final String what = "template " + NOT_SERVED[i];
                assertTrue(what + ": no journal", r.send(frames.get(i)).isEmpty());
                assertEquals(what + ": counted", i + 1, r.r.demuxer.unknownTemplateDropCount());
            }
            // the dropped frames are log entries: they move the log time and nothing else
            assertArrayEquals("books, omsMap, ledger and generators unchanged",
                    LaunchModeServices.stateWithoutLogTime(before), LaunchModeServices.stateWithoutLogTime(r.r.snapshot()));
            assertEquals(gen, r.engine().getOrderIdGenerator());
            assertEquals("the durable leg still rests", 1, resting(r.engine()));
            assertEquals(0, r.r.demuxer.decodeRejectCount());
            assertEquals(0, r.r.demuxer.schemaRejectCount());
            assertEquals(0, r.r.demuxer.applyErrorCount());
        }
        // Egress: nothing reaches the sink for a dropped frame.
        final Engine engine = Engine.deferredUntilConfig();
        final RecordingEventSink sink = new RecordingEventSink();
        engine.setEventPublisher(sink);
        final EngineConfigStateMachine sm = new EngineConfigStateMachine(engine, () -> { }, null);
        final SbeDemuxer demuxer = new SbeDemuxer(engine);
        demuxer.setEngineConfigHandler(sm::onEngineConfig);
        long position = 64;
        for (byte[] f : List.of(engineConfig(1, 2, G, 15, 1_000), create(78, 0, 100, 0, 59_000, 1))) {
            engine.setCurrentLogPosition(position += 128);
            demuxer.dispatchTrusted(new UnsafeBuffer(f), 0, f.length, position);
        }
        final int events = sink.events().size();
        assertEquals("the durable create published its NEW", 1, events);
        for (byte[] f : notServed()) {
            engine.setCurrentLogPosition(position += 128);
            demuxer.dispatchTrusted(new UnsafeBuffer(f), 0, f.length, position);
        }
        assertEquals("no egress for the dropped frames", events, sink.events().size());
        assertEquals(NOT_SERVED.length, demuxer.unknownTemplateDropCount());
    }

    /** Before the genesis: the same counted drop, not the pre-genesis refusal of an order command. */
    @Test
    public void notServedTemplatesAreCountedDropsBeforeTheGenesis() {
        try (Replica pre = new Replica()) {
            final byte[] before = pre.snapshot();
            long p = 64;
            for (byte[] f : notServed()) {
                pre.apply(new Entry(f, p += 128, p));
            }
            assertEquals(NOT_SERVED.length, pre.demuxer.unknownTemplateDropCount());
            assertEquals(0, pre.demuxer.preConfigOrderRejectCount());
            assertTrue(pre.h.engine.isVirgin());
            assertArrayEquals(LaunchModeServices.stateWithoutLogTime(before),
                    LaunchModeServices.stateWithoutLogTime(pre.snapshot()));
        }
    }

    /** The drop is visible: the first one (and one in every 1000) names the template on stderr. */
    @Test
    public void theDropIsLogged() {
        final Engine engine = Engine.deferredUntilConfig();
        final SbeDemuxer demuxer = new SbeDemuxer(engine);
        final byte[] f = retiredTemplate(1);
        final String log = MeSessionAuthorityTest.captureErr(
                () -> demuxer.dispatchTrusted(new UnsafeBuffer(f), 0, f.length, 64));
        assertTrue(log, log.contains("INGRESS REFUSED (unknown template): templateId=1 version="));
        assertTrue(log, log.contains(" clusterSessionId=-1 is not served on ingress; unknownTemplateDrops=1"));
    }

    /** Every class that may send ingress meets the same counted drop, never the class rows. */
    @Test
    public void theDropIsClassIndependent() {
        for (int c : new int[] {MeSessionAuthorityTest.GATEWAY, MeSessionAuthorityTest.FORWARDER,
                MeSessionAuthorityTest.ADMIN, MeSessionAuthorityTest.REPLICA}) {
            try (Run r = fresh(1_000)) {
                appliedOrderId(MeSessionAuthorityTest.sendAs(r, MeSessionAuthorityTest.FORWARDER,
                        create(77, 0, 100, 0, 59_000, 1)));
                final byte[] before = r.r.snapshot();
                for (byte[] f : retiredTemplates()) {
                    assertTrue("class " + c + ": no journal", MeSessionAuthorityTest.sendAs(r, c, f).isEmpty());
                }
                assertEquals("class " + c, RETIRED_TEMPLATES.length, r.r.demuxer.unknownTemplateDropCount());
                assertEquals("class " + c + ": the drop, not the class rows", 0, r.r.demuxer.unauthorizedRejectCount());
                assertArrayEquals(LaunchModeServices.stateWithoutLogTime(before),
                        LaunchModeServices.stateWithoutLogTime(r.r.snapshot()));
            }
        }
    }
}

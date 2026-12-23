// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.journal.SettlementJournal;
import com.openexchange.cluster.NodeReadiness;
import com.openexchange.cluster.auth.ClusterSessionClass;
import com.openexchange.cluster.time.ClusterTimeUnitSetting;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.Header;
import io.aeron.protocol.DataHeaderFlyweight;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.NoOpIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.durableCreate;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * R1.6: the member halts FATAL (the exit-1 seam), names the reason and applies nothing more when the cluster time
 * unit is missing or wrong: an entry before the bind, a later term event of another unit, a snapshot of another
 * unit than the configured one. Every halt on a started member leaves the {@code cluster-time-unit} readiness reason,
 * also after the callback failure latches (a halt in the onStart restore step comes before readiness has started).
 */
public class ClusterTimeHaltTest {

    /** 2023-11-14T22:13:20Z in epoch microseconds, the configured cluster time unit. */
    private static final long T0 = 1_700_000_000_000_000L;
    private static final int POSITION_BITS_TO_SHIFT = 16;
    private static final int CEILING = com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION;

    /** The configured unit {@code CLUSTER_TIME_UNIT=us}, the only one this build accepts. */
    private static ClusterTimeUnitSetting configuredUs() {
        return ClusterTimeUnitSetting.from(k -> ClusterTimeUnitSetting.ENV.equals(k) ? "us" : null, k -> null);
    }

    /** A started service on a stub cluster with a journal; {@code configured} null = no ClusterConfig cross-check. */
    private static final class Node {
        final MeStubCluster cluster = new MeStubCluster();
        final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
        final SettlementJournal journal = new SettlementJournal(1 << 20);
        int termOffset;

        Node(final ClusterTimeUnitSetting configured) {
            if (configured != null) {
                svc.service.clusterTimeUnit(configured);
            }
            svc.service.setSettlementJournal(journal);
            cluster.role = Cluster.Role.FOLLOWER;
        }

        Node start() {
            svc.service.onStart(cluster, null);
            svc.service.onRoleChange(cluster.role);
            return this;
        }

        void term(final long term, final long timestamp, final TimeUnit unit) {
            svc.service.onNewLeadershipTermEvent(term, cluster.nextPosition(), timestamp, 0, 0, 7, unit, 0);
        }

        void apply(final ClusterSessionClass c, final long timestamp, final byte[] frame) {
            svc.service.onSessionMessage(TestAuth.session(1, c), timestamp, new UnsafeBuffer(frame), 0, frame.length,
                    header(termOffset, 128));
            termOffset += 128;
        }

        /** Drain the journal ring; returns the records read since the last drain. */
        int journaled() {
            return journal.ringBuffer().read((t, b, i, n) -> { }, Integer.MAX_VALUE);
        }

        byte[] snapshot() {
            final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
            final int len = svc.service.encodeSnapshot(buf);
            return Arrays.copyOf(buf.byteArray(), len);
        }

        String readiness() {
            try {
                final Field f = AppClusteredService.class.getDeclaredField("readiness");
                f.setAccessible(true);
                final NodeReadiness r = (NodeReadiness) f.get(svc.service);
                assertFalse("a halted member is not ready", r.ready());
                return r.describe();
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        /** The halt latched: one FATAL seam run, the named readiness reason, and the next entry is refused. */
        void assertHalted(final String what) {
            assertEquals(what + ": the FATAL seam ran once", 1, svc.failFast.get());
            final String readiness = readiness();
            assertTrue(what + ": readiness names the reason: " + readiness, readiness.contains("cluster-time-unit"));
            final long logTime = svc.engine().logTime();
            journaled(); // drain what was applied before the halt
            final IllegalStateException next = assertThrows(IllegalStateException.class, () -> apply(
                    ClusterSessionClass.FORWARDER, T0 + 9_000, durableCreate(7, 107, 7, 0, 60_000, 1)));
            assertTrue(next.getMessage(), next.getMessage().contains("Application callback already failed"));
            assertEquals(what + ": nothing applied after the halt", logTime, svc.engine().logTime());
            assertEquals(what + ": nothing journaled after the halt", 0, journaled());
            assertTrue(what + ": the readiness reason survives the latch", readiness().contains("cluster-time-unit"));
        }
    }

    @Test
    public void aSessionMessageBeforeTheBindHalts() {
        final Node n = new Node(configuredUs()).start();
        final String[] message = new String[1];
        final String stderr = LaunchModeServices.stderrOf(() -> message[0] = assertThrows(IllegalStateException.class,
                () -> n.apply(ClusterSessionClass.ADMIN, T0, engineConfig(1, 2, G, CEILING, 64))).getMessage());
        assertEquals("[CLUSTER-TIME] session message before the cluster time unit was bound (no snapshot and no term"
                + " event)", message[0]);
        assertTrue(stderr, stderr.contains("FATAL " + message[0]));
        assertNull("nothing bound", n.svc.service.clusterTime());
        assertEquals("no config applied", null, n.svc.engine().getEngineConfig());
        n.assertHalted("session message before the bind");
    }

    @Test
    public void aTimerBeforeTheBindHalts() {
        final Node n = new Node(configuredUs()).start();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> n.svc.service.onTimerEvent(1L, T0));
        assertEquals("[CLUSTER-TIME] timer event before the cluster time unit was bound (no snapshot and no term"
                + " event)", e.getMessage());
        n.assertHalted("timer before the bind");
    }

    @Test
    public void aSessionOpenBeforeTheBindHalts() {
        final Node n = new Node(configuredUs()).start();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> n.svc.service.onSessionOpen(TestAuth.session(1, ClusterSessionClass.ADMIN), T0));
        assertEquals("[CLUSTER-TIME] session open before the cluster time unit was bound (no snapshot and no term"
                + " event)", e.getMessage());
        assertEquals("the entry's time was not applied", 0L, n.svc.engine().logTime());
        n.assertHalted("session open before the bind");
    }

    @Test
    public void aSessionCloseBeforeTheBindHalts() {
        final Node n = new Node(configuredUs()).start();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> n.svc.service.onSessionClose(TestAuth.session(1, ClusterSessionClass.ADMIN), T0,
                        io.aeron.cluster.codecs.CloseReason.CLIENT_ACTION));
        assertEquals("[CLUSTER-TIME] session close before the cluster time unit was bound (no snapshot and no term"
                + " event)", e.getMessage());
        assertEquals("the entry's time was not applied", 0L, n.svc.engine().logTime());
        n.assertHalted("session close before the bind");
    }

    /** A snapshot records the bound unit; with none bound there is nothing to record, and the member halts. */
    @Test
    public void aSnapshotBeforeTheBindHalts() {
        final Node n = new Node(configuredUs()).start();
        final IllegalStateException e = assertThrows(IllegalStateException.class, n::snapshot);
        assertEquals("[CLUSTER-TIME] snapshot before the cluster time unit was bound (no snapshot and no term"
                + " event)", e.getMessage());
        assertEquals(1, n.svc.failFast.get());
        assertTrue(n.readiness(), n.readiness().contains("cluster-time-unit"));
    }

    @Test
    public void aLaterTermEventOfAnotherUnitHaltsAgainstTheConfiguredUnit() {
        final Node n = new Node(configuredUs()).start();
        n.term(1, T0, TimeUnit.MICROSECONDS);
        n.apply(ClusterSessionClass.ADMIN, T0 + 100, engineConfig(1, 2, G, CEILING, 64));
        assertEquals(0, n.svc.failFast.get());
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> n.term(2, T0 + 200, TimeUnit.MILLISECONDS));
        assertEquals("[CLUSTER-TIME] log unit MILLISECONDS != configured MICROSECONDS (CLUSTER_TIME_UNIT=us)"
                + " (term 2 event)", e.getMessage());
        assertTrue(e.getMessage(), e.getMessage().endsWith("(term 2 event)"));
        assertEquals("the term event's time was not applied", T0 + 100, n.svc.engine().logTime());
        n.assertHalted("term event of another unit");
    }

    @Test
    public void aLaterTermEventOfAnotherUnitHaltsAgainstTheBoundUnit() {
        final Node n = new Node(null).start(); // no configured unit: the bound one is the reference
        n.term(1, T0, TimeUnit.MICROSECONDS);
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> n.term(2, T0 + 200, TimeUnit.NANOSECONDS));
        assertEquals("[CLUSTER-TIME] log unit NANOSECONDS != bound MICROSECONDS (term 2 event)", e.getMessage());
        n.assertHalted("term event against the bound unit");
    }

    @Test
    public void aSnapshotOfAnotherUnitThanTheConfiguredOneHaltsAtTheBind() {
        final Node writer = new Node(configuredUs()).start();
        writer.term(1, T0, TimeUnit.MICROSECONDS);
        writer.apply(ClusterSessionClass.ADMIN, T0 + 100, engineConfig(1, 2, G, CEILING, 64));
        final byte[] image = writer.snapshot();

        final Node n = new Node(configuredUs());
        n.cluster.unit = TimeUnit.MILLISECONDS; // the container read MILLISECONDS from the snapshot
        n.svc.service.restoreRepublish = false;
        final IllegalStateException[] thrown = new IllegalStateException[1];
        final String stderr = LaunchModeServices.stderrOf(() -> thrown[0] = assertThrows(IllegalStateException.class,
                () -> n.svc.service.restoreSnapshot(new EpochHelloNode.OneShotSource(image), NoOpIdleStrategy.INSTANCE,
                        n.cluster.logPosition, n.cluster.timeUnit())));
        final IllegalStateException e = thrown[0];
        assertTrue(stderr, stderr.contains("FATAL " + e.getMessage()));
        assertEquals("[CLUSTER-TIME] log unit MILLISECONDS != configured MICROSECONDS (CLUSTER_TIME_UNIT=us)"
                + " (snapshot)", e.getMessage());
        assertEquals(1, n.svc.failFast.get());
        assertNull("nothing bound", n.svc.service.clusterTime());
        assertTrue("the bind halts before the image is decoded: nothing installed", n.svc.engine().isVirgin());
        // The readiness reason is recorded, but the kit's NodeReadiness reports "starting" for every reason until
        // readiness.started(), which onStart runs after the restore step; the exit-1 seam is the signal here.
        assertTrue(n.readiness(), n.readiness().contains("recovery=starting"));
    }

    /** The same image and the configured unit bind from the snapshot (the halt above is the unit, not the image). */
    @Test
    public void aSnapshotOfTheConfiguredUnitBinds() {
        final Node writer = new Node(configuredUs()).start();
        writer.term(1, T0, TimeUnit.MICROSECONDS);
        writer.apply(ClusterSessionClass.ADMIN, T0 + 100, engineConfig(1, 2, G, CEILING, 64));
        final byte[] image = writer.snapshot();
        final Node n = new Node(configuredUs());
        n.svc.service.restoreRepublish = false;
        n.svc.service.restoreSnapshot(new EpochHelloNode.OneShotSource(image), NoOpIdleStrategy.INSTANCE,
                n.cluster.logPosition, n.cluster.timeUnit());
        assertEquals(0, n.svc.failFast.get());
        assertEquals("snapshot", n.svc.service.clusterTimeSource());
        assertEquals(TimeUnit.MICROSECONDS, n.svc.service.clusterTime().unit());
        assertEquals("the image restored", T0 + 100, n.svc.engine().logTime());
    }

    private static Header header(final int termOffset, final int frameLength) {
        final Header header = new Header(0, POSITION_BITS_TO_SHIFT);
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[DataHeaderFlyweight.HEADER_LENGTH]);
        buffer.putInt(DataHeaderFlyweight.FRAME_LENGTH_FIELD_OFFSET, frameLength);
        buffer.putInt(DataHeaderFlyweight.TERM_OFFSET_FIELD_OFFSET, termOffset);
        buffer.putInt(DataHeaderFlyweight.TERM_ID_FIELD_OFFSET, 0);
        header.buffer(buffer);
        header.offset(0);
        return header;
    }
}

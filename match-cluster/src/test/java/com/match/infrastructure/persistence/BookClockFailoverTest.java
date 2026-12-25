// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.websocket.PublisherRig;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.Header;
import io.aeron.protocol.DataHeaderFlyweight;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.durableCreate;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfigWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * A quiet market is published with the same (bookVersion, clusterTimeUs) by a member restored from a snapshot and by
 * a member that never restarted. Member A applies the whole log; its image at position P is what member B restores.
 * After the snapshot's last entry touched only market 2, market 1's last change is at (v1, t1) with t1 below the
 * image's log time L and v1 below P. Before the book clocks rode the snapshot, the restored member labelled market 1
 * (P, L) while A kept (v1, t1), so a failover between them moved the book's cluster time backwards at every consumer.
 */
public class BookClockFailoverTest {

    private static final int POSITION_BITS_TO_SHIFT = 16;
    private static final int BID = 0;
    private static final long T = 1_000_000L; // the stub cluster's time: the term events
    private static final long T_CONFIG = T + 100, T_MARKET_1 = T + 200, T_MARKET_2 = T + 900;

    /** Member A: the log applied entry by entry through onSessionMessage, as a follower. */
    private static EpochHelloNode neverRestarted(final long sessionId) {
        final EpochHelloNode a = new EpochHelloNode(sessionId);
        a.cluster.role = Cluster.Role.FOLLOWER;
        MeStubCluster.attach(a.s, a.cluster);
        routeEngineConfig(a.s); // what onStart wires: EngineConfig entries reach the decision table
        a.s.onNewLeadershipTermEvent(1, a.cluster.nextPosition(), T, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
        int termOffset = 0;
        termOffset = apply(a, ClusterSessionClass.ADMIN, T_CONFIG, termOffset,
                engineConfigWith(1, 2, G, 14, 50_000, false, 4096, 100, 0, EpochHelloNode.MARKETS));
        termOffset = apply(a, ClusterSessionClass.FORWARDER, T_MARKET_1, termOffset,
                durableCreate(1, 100, 9001, BID, 59_000, 1));
        apply(a, ClusterSessionClass.FORWARDER, T_MARKET_2, termOffset,
                DurableLedgerV2Test.createOn(2, 9002, 0, 101, BID, 60_000, 1));
        a.rig = new PublisherRig(a.svc.engine(), PublisherRig.broadcasterOf(a.s), EpochHelloNode.MARKETS);
        return a;
    }

    private static void routeEngineConfig(final AppClusteredService s) {
        try {
            final java.lang.reflect.Field d = AppClusteredService.class.getDeclaredField("sbeDemuxer");
            final java.lang.reflect.Field m = AppClusteredService.class.getDeclaredField("engineConfigStateMachine");
            d.setAccessible(true);
            m.setAccessible(true);
            final com.match.application.engine.EngineConfigStateMachine machine =
                    (com.match.application.engine.EngineConfigStateMachine) m.get(s);
            ((SbeDemuxer) d.get(s)).setEngineConfigHandler(machine::onEngineConfig);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static int apply(final EpochHelloNode n, final ClusterSessionClass c, final long timestamp,
                             final int termOffset, final byte[] frame) {
        n.s.onSessionMessage(TestAuth.session(1, c), timestamp, new UnsafeBuffer(frame), 0, frame.length,
                header(termOffset, 128));
        assertEquals("the entry was applied without a fault", 0, n.svc.failFast.get());
        return termOffset + 128;
    }

    /** The first BookSnapshot of market 1 the node sends its session after a promotion and two leader flushes. */
    private static PublisherRig.BookFrame resnapshotAsLeader(final EpochHelloNode n, final long term) {
        n.open();
        n.rig.flushAll();
        n.promote(term);
        for (int i = 0; i < 2; i++) {
            n.rig.flushAll();
            n.busyFlush();
        }
        final PublisherRig.BookFrame snap = n.received(1).stream().filter(PublisherRig.BookFrame::isSnapshot)
                .findFirst().orElse(null);
        assertNotNull("a BookSnapshot of market 1 after the promotion", snap);
        return snap;
    }

    @Test
    public void restoredAndNeverRestartedMembersPublishAQuietMarketIdentically() {
        final EpochHelloNode a = neverRestarted(91);
        final byte[] image = a.snapshot();
        final long p = a.cluster.logPosition;
        final long logTime = a.svc.engine().logTime();
        final long v1 = a.bookVersion(1);
        final long t1 = a.svc.engine().getEngine(1).getBookTime();
        assertEquals("the image's log time is the last entry's", T_MARKET_2, logTime);
        assertEquals("market 1 last changed at its own command", T_MARKET_1, t1);
        assertTrue("market 1's version is below the later entries' positions: " + v1, v1 > 0 && v1 < a.bookVersion(2));
        assertNotEquals("the image's position is not market 1's version", p, v1);

        // B: restored by the onStart step from A's image (the restored leader of the scenario)
        final EpochHelloNode b = new EpochHelloNode(92).restoreByOnStartStep(image);
        b.attach(Cluster.Role.FOLLOWER, 1);
        assertEquals("restored book version", v1, b.bookVersion(1));
        assertEquals("restored book time", t1, b.svc.engine().getEngine(1).getBookTime());

        final PublisherRig.BookFrame restored = resnapshotAsLeader(b, 2);
        final PublisherRig.BookFrame live = resnapshotAsLeader(a, 3); // the failover from B to A
        assertEquals("(bookVersion, clusterTimeUs) of the never-restarted member", List.of(v1, t1),
                List.of(live.bookVersion, live.clusterTimeUs));
        assertEquals("the restored member publishes the same pair", List.of(live.bookVersion, live.clusterTimeUs),
                List.of(restored.bookVersion, restored.clusterTimeUs));
        assertEquals("the same levels", live.bids, restored.bids);
        // and the market that moved last: the same pair too
        final PublisherRig.BookFrame live2 = a.received(2).stream().filter(PublisherRig.BookFrame::isSnapshot)
                .findFirst().orElseThrow();
        final PublisherRig.BookFrame restored2 = b.received(2).stream().filter(PublisherRig.BookFrame::isSnapshot)
                .findFirst().orElseThrow();
        assertEquals(List.of(live2.bookVersion, live2.clusterTimeUs),
                List.of(restored2.bookVersion, restored2.clusterTimeUs));
        assertEquals(T_MARKET_2, restored2.clusterTimeUs);
    }

    /** The image carries the book clocks: the same image restored twice writes itself again, byte for byte. */
    @Test
    public void theBookClocksRoundTripThroughTheImage() {
        final EpochHelloNode a = neverRestarted(93);
        final byte[] image = a.snapshot();
        final EpochHelloNode b = new EpochHelloNode(94).restoreByCodec(image);
        org.junit.Assert.assertArrayEquals(image, b.snapshot());
        for (final int m : EpochHelloNode.MARKETS) {
            assertEquals("market " + m + " version", a.bookVersion(m), b.bookVersion(m));
            assertEquals("market " + m + " time", a.svc.engine().getEngine(m).getBookTime(),
                    b.svc.engine().getEngine(m).getBookTime());
        }
    }

    /** A data frame header whose {@link Header#position()} is the end of a frame of that length. */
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

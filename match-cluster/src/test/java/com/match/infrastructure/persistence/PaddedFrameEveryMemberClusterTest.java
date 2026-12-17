// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The ingress gate judges a frame where every member applies the log, so every member must judge it alike. A padded
 * order (a root block one byte longer than its version's, and a frame with one trailing byte) is refused by every
 * member of a three-member cluster, including a follower that was down while the frames were appended and reads them
 * when it catches up; the members hold the same book and report one snapshot state. A member restarted after a
 * snapshot taken past the padded frames loads that snapshot (it never judges them again) and reaches the same state.
 *
 * <p>A build that accepted the longer block (g2) would book the order: such a build may never share a log with this
 * one, which is what the generation of {@link MatchMemberCompat#MEMBER_COMPAT} states (the validator refuses another
 * generation at connect, at a log term and at a snapshot).</p>
 */
public class PaddedFrameEveryMemberClusterTest {

    private static final int PORT_BASE = 27_000;
    private static final int TUPLE = 4;

    @Test
    public void theExactLayoutIsAGenerationBoundary() {
        final MemberCompat own = MatchMemberCompat.MEMBER_COMPAT;
        assertTrue("the exact ingress layout starts in generation 3", own.generation() >= 3);
        for (final int level : new int[] {0, 1, own.level(), own.level() + 1, MemberCompat.MAX_LEVEL}) {
            assertFalse("a g2 build (accepts a longer block) never shares a cluster with " + own,
                    own.compatibleWith(MemberCompat.of(2, level)));
        }
    }

    /** {@code frame} with its declared root block one byte longer and one byte more at the end. */
    private static byte[] longerBlock(final byte[] frame) {
        final byte[] padded = Arrays.copyOf(frame, frame.length + 1);
        final ByteBuffer b = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(0, (short)((b.getShort(0) & 0xFFFF) + 1));
        return padded;
    }

    private static int resting(final MeClusterHarness.Member m) {
        final com.match.application.engine.Engine e = m.engine();
        return (e.getEngine(BehaviourTwoHarness.MARKET).getBidOrders().length
                + e.getEngine(BehaviourTwoHarness.MARKET).getAskOrders().length) / TUPLE;
    }

    @Test
    public void aPaddedOrderIsRefusedByEveryMemberAndByAMemberThatCatchesUp() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "padded-frame")) {
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, 13, 1_000), 10_000) > 0);
                assertTrue(MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
                assertTrue(MeClusterHarness.offer(forwarder, create(1_001, 0, 100, 0, 59_000, 1), 10_000) > 0);
                assertTrue(h.awaitQuiescence(forwarder, 30_000));

                // a follower is down while the padded frames are appended: it meets them when it catches up
                final MeClusterHarness.Member late = h.members[(leader.id + 1) % MeClusterHarness.MEMBERS];
                late.close();

                // resting bids at distinct prices: a build that accepted them would book both
                assertTrue(MeClusterHarness.offer(forwarder, longerBlock(create(1_002, 0, 101, 0, 58_000, 1)),
                        10_000) > 0);
                final byte[] trailing = Arrays.copyOf(create(1_003, 0, 102, 0, 57_000, 1),
                        create(1_003, 0, 102, 0, 57_000, 1).length + 1);
                assertTrue(MeClusterHarness.offer(forwarder, trailing, 10_000) > 0);
                assertTrue(MeClusterHarness.offer(forwarder, create(1_004, 0, 103, 0, 56_000, 1), 10_000) > 0);

                late.start();
                assertTrue("member " + late.id + " joined", h.awaitJoined(late, leader, admin, 30_000));
                assertTrue(MeClusterHarness.offer(forwarder, create(1_005, 0, 104, 0, 55_000, 1), 10_000) > 0);
                assertTrue("every member journaled the same records", h.awaitQuiescence(forwarder, 30_000));

                for (MeClusterHarness.Member m : h.members) {
                    assertTrue("member " + m.id + " refused both padded frames",
                            MeClusterHarness.await(admin, () -> m.demuxer().frameShapeRejectCount() == 2, 20_000));
                    assertEquals("member " + m.id + " booked the three exact orders only", 3, resting(m));
                }

                h.snapshot(leader, admin);
                final long[][] series = h.awaitSnapshotSeries(admin, -1, 30_000);
                assertNotNull(series[0]);
                assertTrue("a known hash", series[0][1] >= 0);
                for (int i = 1; i < series.length; i++) {
                    assertArrayEquals("member " + i + " reports member 0's {position, hash}", series[0], series[i]);
                }
                assertEquals("equal journals on every member", 0, h.unionMismatches.get());

                // a member restarted after that snapshot loads it: it never judges the padded frames again
                final MeClusterHarness.Member joiner = h.members[(leader.id + 2) % MeClusterHarness.MEMBERS];
                joiner.close();
                assertTrue(MeClusterHarness.offer(forwarder, create(1_006, 0, 105, 0, 54_000, 1), 10_000) > 0);
                joiner.start();
                assertTrue("member " + joiner.id + " joined", h.awaitJoined(joiner, leader, admin, 30_000));
                assertTrue("every member journaled the same records", h.awaitQuiescence(forwarder, 30_000));
                assertEquals("member " + joiner.id + " started from the snapshot after the padded frames", 0,
                        joiner.demuxer().frameShapeRejectCount());
                for (MeClusterHarness.Member m : h.members) {
                    assertEquals("member " + m.id + " holds the four exact orders", 4, resting(m));
                }
                h.snapshot(leader, admin);
                final long[][] after = h.awaitSnapshotSeries(admin, series[0][0], 30_000);
                assertNotNull(after[0]);
                for (int i = 1; i < after.length; i++) {
                    assertArrayEquals("member " + i + " reports member 0's {position, hash} after the restart",
                            after[0], after[i]);
                }
                assertEquals("equal journals on every member", 0, h.unionMismatches.get());
            }
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.publisher.MarketDataBroadcaster;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.service.Cluster;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Settlement egress (24 OrderStatusBatch, 26 TradeExecutionBatch, 27 OpenOrdersSnapshot: user and order ids) reaches
 * only FORWARDER and ADMIN sessions; market data reaches every session. The class comes from the session's principal
 * at session open and, after a restart, from the sessions the container restored, so the split holds on a member
 * that becomes leader. With no entitled session the settlement queue is kept and delivered, in order, when one
 * connects. The keep-warm is timed on the stream every session receives, so a GATEWAY session keeps hearing from the
 * ME while only settlement egress flows.
 */
public class MeSettlementEgressEntitlementTest {

    private static final int CLUSTER_HEARTBEAT = 21;
    private static final int BOOK_SNAPSHOT = 22;
    private static final int[] SETTLEMENT = {24, 26, 27};

    /** An 8-byte SBE header of {@code templateId} and an 8-byte sequence marker. */
    private static UnsafeBuffer frame(final int templateId, final long seq) {
        final UnsafeBuffer b = new UnsafeBuffer(new byte[16]);
        b.putShort(0, (short) 8, ByteOrder.LITTLE_ENDIAN);
        b.putShort(2, (short) templateId, ByteOrder.LITTLE_ENDIAN);
        b.putShort(4, (short) 1, ByteOrder.LITTLE_ENDIAN);
        b.putShort(6, (short) 14, ByteOrder.LITTLE_ENDIAN);
        b.putLong(8, seq, ByteOrder.LITTLE_ENDIAN);
        return b;
    }

    private static int templateOf(final byte[] f) {
        return new UnsafeBuffer(f).getShort(2, ByteOrder.LITTLE_ENDIAN) & 0xFFFF;
    }

    private static boolean isSettlement(final int template) {
        for (int t : SETTLEMENT) {
            if (t == template) {
                return true;
            }
        }
        return false;
    }

    /** The settlement sequence markers a session received, in arrival order. */
    private static List<Long> settlementSeqs(final TestAuth.StubSession s) {
        final List<Long> seqs = new ArrayList<>();
        for (byte[] f : s.offered) {
            if (isSettlement(templateOf(f))) {
                seqs.add(new UnsafeBuffer(f).getLong(8, ByteOrder.LITTLE_ENDIAN));
            }
        }
        return seqs;
    }

    private static long count(final TestAuth.StubSession s, final int template) {
        return s.offered.stream().filter(f -> templateOf(f) == template).count();
    }

    private static TestAuth.StubSession session(final long id, final ClusterSessionClass c) {
        return new TestAuth.StubSession(id, TestAuth.principal(c));
    }

    /** Enqueue the settlement frames 1..n (cycling 24, 26, 27) and one book snapshot. */
    private static List<Long> enqueue(final MarketDataBroadcaster b, final long from, final int n) {
        final List<Long> seqs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final long seq = from + i;
            b.broadcastReliable(frame(SETTLEMENT[i % SETTLEMENT.length], seq), 0, 16);
            seqs.add(seq);
        }
        b.broadcast(frame(BOOK_SNAPSHOT, -1), 0, 16);
        return seqs;
    }

    @Test
    public void gatewayGetsMarketDataOnly_forwarderAndAdminGetEverySettlementFrameInOrder() {
        final MeStubCluster c = new MeStubCluster();
        final AppClusteredService s = MeStubCluster.attach(new AppClusteredService(), c);
        final TestAuth.StubSession gateway = session(1, ClusterSessionClass.GATEWAY);
        final TestAuth.StubSession forwarder = session(2, ClusterSessionClass.FORWARDER);
        final TestAuth.StubSession admin = session(4, ClusterSessionClass.ADMIN);
        s.onSessionOpen(gateway, c.time);
        s.onSessionOpen(forwarder, c.time);
        s.onSessionOpen(admin, c.time);

        final List<Long> expected = enqueue(s.egressBroadcaster(), 1, 30);
        s.egressBroadcaster().flush();

        assertEquals("the gateway receives the market data", 1, count(gateway, BOOK_SNAPSHOT));
        assertEquals("the gateway receives no settlement frame", List.of(), settlementSeqs(gateway));
        assertEquals("the forwarder receives every settlement frame, in order", expected, settlementSeqs(forwarder));
        assertEquals("the admin session receives every settlement frame, in order", expected, settlementSeqs(admin));
        assertEquals(1, count(forwarder, BOOK_SNAPSHOT));
        assertTrue("delivery to an entitled session stamps the settlement age", s.lastSettlementEgressMs() > 0);
    }

    @Test
    public void withOnlyAGatewaySettlementIsKeptAndDeliveredWhenAForwarderConnects() {
        final MeStubCluster c = new MeStubCluster();
        final AppClusteredService s = MeStubCluster.attach(new AppClusteredService(), c);
        final TestAuth.StubSession gateway = session(1, ClusterSessionClass.GATEWAY);
        s.onSessionOpen(gateway, c.time);

        final List<Long> expected = new ArrayList<>(enqueue(s.egressBroadcaster(), 1, 7));
        s.egressBroadcaster().flush();
        assertEquals("market data still reaches the gateway", 1, count(gateway, BOOK_SNAPSHOT));
        assertEquals("no settlement frame reaches the gateway", List.of(), settlementSeqs(gateway));
        assertEquals("a gateway-only cluster does not count as settlement delivered", 0L, s.lastSettlementEgressMs());

        expected.addAll(enqueue(s.egressBroadcaster(), 8, 5));
        s.egressBroadcaster().flush();
        assertEquals(List.of(), settlementSeqs(gateway));
        assertEquals(0L, s.lastSettlementEgressMs());

        final TestAuth.StubSession forwarder = session(2, ClusterSessionClass.FORWARDER);
        s.onSessionOpen(forwarder, c.time);
        s.egressBroadcaster().flush();
        assertEquals("the forwarder receives the kept settlement frames, in order", expected, settlementSeqs(forwarder));
        assertEquals("still none for the gateway", List.of(), settlementSeqs(gateway));
        assertTrue(s.lastSettlementEgressMs() > 0);
    }

    @Test
    public void entitlementHoldsOnAFollowerPromotedToLeader() {
        final MeStubCluster c = new MeStubCluster();
        c.role = Cluster.Role.FOLLOWER;
        final AppClusteredService s = MeStubCluster.attach(new AppClusteredService(), c);
        // Sessions open on every member (a logged event); the follower keeps settlement egress as a warm standby.
        final TestAuth.StubSession gateway = session(1, ClusterSessionClass.GATEWAY);
        final TestAuth.StubSession forwarder = session(2, ClusterSessionClass.FORWARDER);
        s.onSessionOpen(gateway, c.time);
        s.onSessionOpen(forwarder, c.time);
        final List<Long> expected = new ArrayList<>();
        for (long seq = 1; seq <= 6; seq++) {
            s.egressBroadcaster().broadcastReliable(frame(SETTLEMENT[(int) (seq % 3)], seq), 0, 16);
            expected.add(seq);
        }

        c.role = Cluster.Role.LEADER;
        s.onRoleChange(Cluster.Role.LEADER);
        s.egressBroadcaster().broadcast(frame(BOOK_SNAPSHOT, -1), 0, 16);
        s.egressBroadcaster().flush();

        assertEquals("the new leader delivers the standby settlement to the forwarder", expected,
                settlementSeqs(forwarder));
        assertEquals("and none to the gateway", List.of(), settlementSeqs(gateway));
        assertEquals(1, count(gateway, BOOK_SNAPSHOT));
    }

    @Test
    public void entitlementHoldsForSessionsRestoredFromTheContainerSnapshot() {
        final MeStubCluster c = new MeStubCluster();
        final TestAuth.StubSession gateway = session(11, ClusterSessionClass.GATEWAY);
        final TestAuth.StubSession forwarder = session(12, ClusterSessionClass.FORWARDER);
        c.sessions.add(gateway); // restored by the container before onStart; no onSessionOpen
        c.sessions.add(forwarder);
        final AppClusteredService s = new AppClusteredService();
        s.failFast = () -> { throw new AssertionError("failFast"); };
        try {
            s.onStart(c, null);
            s.onRoleChange(c.role);
            s.onNewLeadershipTermEvent(4, c.nextPosition(), c.time, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
            assertEquals("non-vacuous: both sessions came from the container", 2, s.restoredSessionCount());

            final List<Long> expected = enqueue(s.egressBroadcaster(), 1, 9);
            s.egressBroadcaster().flush();

            assertEquals("the restored forwarder receives every settlement frame, in order", expected,
                    settlementSeqs(forwarder));
            assertEquals("the restored gateway receives none", List.of(), settlementSeqs(gateway));
            assertEquals("the restored gateway receives the market data", 1, count(gateway, BOOK_SNAPSHOT));
        } finally {
            s.onTerminate(c);
        }
    }

    @Test
    public void aGatewayGetsTheKeepWarmWhileOnlySettlementEgressFlows() throws Exception {
        final MeStubCluster c = new MeStubCluster();
        final TestAuth.StubSession gateway = session(11, ClusterSessionClass.GATEWAY);
        final TestAuth.StubSession forwarder = session(12, ClusterSessionClass.FORWARDER);
        c.sessions.add(gateway);
        c.sessions.add(forwarder);
        final AppClusteredService s = new AppClusteredService();
        s.failFast = () -> { throw new AssertionError("failFast"); };
        try {
            s.onStart(c, null);
            s.onRoleChange(c.role);
            s.onNewLeadershipTermEvent(4, c.nextPosition(), c.time, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
            s.onTimerEvent(s.lastArmedFlushTimerId(), c.time + 250); // first fire: the keep-warm to both
            assertEquals(1, count(gateway, CLUSTER_HEARTBEAT));

            Thread.sleep(1_100); // past the keep-warm interval
            s.egressBroadcaster().broadcastReliable(frame(24, 1), 0, 16); // settlement only, no market data
            s.onTimerEvent(s.lastArmedFlushTimerId(), c.time + 500);

            assertEquals("the forwarder received the settlement frame", List.of(1L), settlementSeqs(forwarder));
            assertEquals("the gateway still hears from the ME: a keep-warm, since no market data went out",
                    2, count(gateway, CLUSTER_HEARTBEAT));
            assertEquals(List.of(), settlementSeqs(gateway));
        } finally {
            s.onTerminate(c);
        }
    }
}

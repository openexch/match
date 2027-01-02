// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.EngineConfigStateMachine;
import com.match.application.engine.NextBuild;
import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.nio.ByteOrder;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.record5;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.*;

/** A live switch on three members of a build with two behaviours ({@link NextBuild}), and what is left of it later. */
public class BehaviorSwitchClusterTest {

    private static final int PORT_BASE = 29_500;

    private static void send(final AeronCluster client, final byte[] frame) {
        assertTrue("the frame was offered", MeClusterHarness.offer(client, frame, 10_000) > 0);
    }

    /** The genesis on every member: orders come from another session, so nothing else puts them behind it in the log. */
    private static void genesis(final MeClusterHarness h, final AeronCluster admin) {
        send(admin, engineConfig(1, 2, G, 15, 1_000));
        assertTrue("record 5 of the genesis on every member", MeClusterHarness.await(admin,
                () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
    }

    private static void orders(final MeClusterHarness h, final AeronCluster forwarder, final int first, final int n) {
        for (int i = first; i < first + n; i++) {
            send(forwarder, create(i, 0, 100 + i % 3, i % 2, 59_000, 1));
        }
        final int last = first + n - 1;
        assertTrue("order " + last + " has its outcome", MeClusterHarness.await(forwarder,
                () -> h.outcomes.containsKey(MeClusterHarness.key(last, 0)), 30_000));
        assertTrue(h.awaitQuiescence(forwarder, 30_000));
    }

    private static int version(final byte[] frame) {
        return new UnsafeBuffer(frame).getShort(6, ByteOrder.LITTLE_ENDIAN);
    }

    /** Members of the next build at its level, except {@code older}, which runs the build before it (-1: none). */
    private static void install(final MeClusterHarness h, final int older) {
        h.serviceFactory = id -> id == older ? AppClusteredService.withEngine(NextBuild.olderEngine())
                : AppClusteredService.withEngine(NextBuild.engine());
        h.beforeLaunch = (m, s) -> s.memberCompat = level(m.id == older);
        h.afterConfig = m -> {
            m.cfg.memberCompat(level(m.id == older), MemberCompat.testRefusal("rig"));
            if (older >= 0) {
                m.cfg.consensusModuleContext().appointedLeaderId((older + 1) % MeClusterHarness.MEMBERS);
            }
        };
    }

    private static MemberCompat level(final boolean older) {
        return NextBuild.leader(older ? 0 : NextBuild.LEVEL);
    }

    @Test
    public void aSwitchSurvivesASnapshotARestartAndALeaderChange() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "behavior-switch")) {
            install(h, -1);
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                genesis(h, admin);
                orders(h, forwarder, 1, 6);
                h.union.values().forEach(f -> assertEquals("before the switch", 3, version(f)));

                send(admin, engineConfig(2, 3, G, 16, 1_000));
                assertTrue("record 5 of the switch on every member", MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= 2 * MeClusterHarness.MEMBERS, 20_000));
                final long at = h.union.lastKey();
                assertEquals(EngineConfigStateMachine.JOURNAL_DECISION_SWITCH,
                        record5(h.union.get(at)).decisionRaw());
                orders(h, forwarder, 11, 6);
                h.union.tailMap(at).values().forEach(f -> assertEquals("from the switch on", 4, version(f)));

                h.snapshot(leader, admin);
                final long[][] series = h.awaitSnapshotSeries(admin, -1, 30_000);
                assertArrayEquals("equal images", series[0], series[1]);
                assertArrayEquals("equal images", series[0], series[2]);
                for (final MeClusterHarness.Member m : h.members) {
                    assertTrue(MeClusterHarness.await(admin, () -> m.newestSnapshot() > 0, 30_000));
                }

                for (final MeClusterHarness.Member m : h.members) {
                    if (m != leader) {
                        m.close();
                        m.start();
                        assertTrue("member " + m.id + " joined", h.awaitJoined(m, leader, admin, 30_000));
                        assertEquals("behaviour 3 from the image", 3L, m.engine().meIdentity().behaviorVersion());
                        assertEquals(NextBuild.LEVEL, m.engine().termLevel());
                        assertEquals(leader.engine().termPosition(), m.engine().termPosition());
                    }
                }
                orders(h, forwarder, 21, 6);

                leader.close();
                final MeClusterHarness.Member next = h.awaitLeader(leader, 30_000);
                assertTrue("the client follows", MeClusterHarness.await(forwarder,
                        () -> forwarder.leaderMemberId() == next.id, 60_000));
                orders(h, forwarder, 31, 4);
                h.union.tailMap(at).values().forEach(f -> assertEquals("still behaviour 3", 4, version(f)));
                assertEquals("every member journaled the same bytes", 0, h.unionMismatches.get());
                for (final MeClusterHarness.Member m : h.members) {
                    assertEquals("member " + m.id, 0, m.failFast.get());
                }
            }
        }
    }

    /** A member still on this build, under a leader of the next one: it stops at the switch and the others go on. */
    @Test
    public void aMemberWithoutTheBehaviourStopsAndTheOthersSwitch() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE + 1_000, "behavior-switch-old-member")) {
            install(h, 2);
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            assertEquals("a member of the next build leads", 0, leader.id);
            final MeClusterHarness.Member older = h.members[2];
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                genesis(h, admin);
                orders(h, forwarder, 1, 4);
                final long before = older.lastJournalSeq.get();
                assertEquals("the three agree up to here", 0, h.unionMismatches.get());

                send(admin, engineConfig(2, 3, G, 16, 1_000));
                assertTrue("the older member stops", MeClusterHarness.await(admin, () -> older.failFast.get() > 0,
                        20_000));
                assertEquals(1, older.failFast.get());
                assertEquals("it recorded nothing", 2L, older.engine().meIdentity().behaviorVersion());
                assertEquals("and journaled nothing", before, older.lastJournalSeq.get());
                older.close();

                assertTrue(MeClusterHarness.await(admin, () -> h.engineConfigRecords.get() >= 3 + 2, 20_000));
                orders(h, forwarder, 11, 4);
                for (final MeClusterHarness.Member m : List.of(h.members[0], h.members[1])) {
                    assertEquals(3L, m.engine().meIdentity().behaviorVersion());
                    assertEquals(0, m.failFast.get());
                }
                assertEquals(0, h.unionMismatches.get());
            }
        }
    }

    /** The same at the genesis: the older member creates nothing and stops, the others start at behaviour 3. */
    @Test
    public void aGenesisAnOlderMemberDoesNotKnowStopsItAndTheOthersStart() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE + 2_000, "behavior-genesis-old-member")) {
            install(h, 2);
            h.startAll();
            assertEquals("a member of the next build leads", 0, h.awaitLeader(null, 30_000).id);
            final MeClusterHarness.Member older = h.members[2];
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                send(admin, engineConfig(1, 3, G, 16, 1_000));
                assertTrue("the older member stops", MeClusterHarness.await(admin, () -> older.failFast.get() > 0,
                        20_000));
                assertEquals(1, older.failFast.get());
                assertNull("it recorded nothing", older.engine().getEngineConfig());
                assertFalse("it bound nothing", older.engine().meIdentity().isBound());
                older.close();

                assertTrue("record 5 on the other two", MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= 2, 20_000));
                orders(h, forwarder, 1, 4);
                assertEquals("and none from the older one", 2, h.engineConfigRecords.get());
                for (final MeClusterHarness.Member m : List.of(h.members[0], h.members[1])) {
                    assertEquals(3L, m.engine().meIdentity().behaviorVersion());
                    assertEquals(0, m.failFast.get());
                }
                assertEquals(0, h.unionMismatches.get());
            }
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The archive pings each session and ends one whose client does not read: with a quiet client that takes weeks, by the
 * length of the control channel's term and the time between two pings. A snapshot after that must not depend on a session
 * from the snapshot before it.
 */
public class SnapshotAfterEndedSessionClusterTest {

    private static final int PORT_BASE = 25_600;
    private static final String CONTROL_CHANNEL = "aeron:ipc?term-length=64k";

    /** The member archive ends a session that is not read after 10 s: 32 KiB of pings of 64 bytes, and 5 s more. */
    static void endQuietSessionsSoon(final ClusterConfig cfg) {
        cfg.archiveContext().localControlChannel(CONTROL_CHANNEL)
                .sessionLivenessCheckIntervalNs(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10));
        for (final AeronArchive.Context c : List.of(cfg.consensusModuleContext().archiveContext(),
                cfg.clusteredServiceContext().archiveContext())) {
            c.controlRequestChannel(CONTROL_CHANNEL).controlResponseChannel(CONTROL_CHANNEL);
        }
    }

    @Test
    public void aSnapshotAfterTheArchiveEndedAQuietSessionSucceedsOnEveryMember() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "snapshot-ended-session")) {
            h.afterConfig = m -> endQuietSessionsSoon(m.cfg);
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
                assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, 15, 1_000), 10_000) > 0);
                assertTrue(MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
            }
            final List<AeronArchive> quiet = new ArrayList<>();
            try (AeronCluster client = h.connect(ClusterSessionClass.FORWARDER)) {
                orders(h, client, 100);
                h.snapshot(leader, client);
                final long first = agreed(h.awaitSnapshotSeries(client, 0, 30_000), 0);

                // a client opened after the snapshot that reads nothing: when the archive has ended it, it has ended
                // every older one that reads nothing too
                for (final MeClusterHarness.Member m : h.members) {
                    quiet.add(AeronArchive.connect(m.cfg.clusteredServiceContext().archiveContext().clone()));
                    final long own = quiet.get(quiet.size() - 1).archiveId();
                    assertNotEquals("member " + m.id + ": the archive names itself", Aeron.NULL_VALUE, own);
                    assertEquals("member " + m.id + " waits on its own archive's counter", own,
                            m.service.memberArchiveId());
                }
                assertTrue("the archive of each member ended the quiet session", MeClusterHarness.await(client,
                        () -> quiet.stream().noneMatch(a -> a.controlResponsePoller().subscription().isConnected()),
                        60_000));

                orders(h, client, 200);
                h.snapshot(leader, client);
                agreed(h.awaitSnapshotSeries(client, first, 30_000), first);
                orders(h, client, 300);
                for (final MeClusterHarness.Member m : h.members) {
                    assertEquals("member " + m.id + " goes on", 0, m.failFast.get());
                }
            } finally {
                org.agrona.CloseHelper.quietCloseAll(quiet);
            }
        }
    }

    private static void orders(final MeClusterHarness h, final AeronCluster client, final long from) {
        final long before = h.union.isEmpty() ? 0 : h.union.lastKey();
        for (int i = 0; i < 5; i++) {
            assertTrue("offered", MeClusterHarness.offer(client, create(from + i, 0, 100, 0, 59_000, 1), 10_000) > 0);
        }
        assertTrue("the orders reached the journal of every member",
                MeClusterHarness.await(client, () -> !h.union.isEmpty() && h.union.lastKey() > before, 20_000)
                        && h.awaitQuiescence(client, 20_000));
    }

    private static long agreed(final long[][] series, final long after) {
        for (final long[] s : series) {
            assertNotNull("a member shows no snapshot", s);
            assertTrue("a new snapshot on each member: " + s[0] + " after " + after, s[0] > after);
            assertEquals("at one position", series[0][0], s[0]);
            assertEquals("with one state", series[0][1], s[1]);
        }
        return series[0][0];
    }
}

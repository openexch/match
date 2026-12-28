// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.*;

/**
 * Three ME members and a client that keeps its session alive without reading its egress. The leader has the cluster
 * close it: the close goes through the log, so every member drops the session, the members' journals and ledgers stay
 * equal, the other client keeps its session, and the closed client connects again.
 */
public class MeStalledSessionClusterTest {

    private static long metric(final MeClusterHarness.Member m, final String name) {
        final Matcher at = Pattern.compile("(?m)^" + name + " (-?\\d+)").matcher(m.metrics());
        assertTrue("no series " + name, at.find());
        return Long.parseLong(at.group(1));
    }

    private static boolean everyMemberHolds(final MeClusterHarness h, final int sessions) {
        for (final MeClusterHarness.Member m : h.members) {
            if (metric(m, "match_client_sessions") != sessions) {
                return false;
            }
        }
        return true;
    }

    @Test
    public void aClientThatNeverReadsIsClosedOnEveryMemberAndCanConnectAgain() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(28_300, "stalled")) {
            // the bound is a number of flush timer fires: 40 fires of 50 ms
            h.beforeLaunch = (m, s) -> s.marketDataFlushIntervalMs = 50;
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            // A member can be ahead of the client by half a term of the answers' stream. The answers are small, so the
            // term is too: with the default 16 MB they would take half a minute to fill it.
            try (AeronCluster reading = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster silent = h.connect(TestAuth.credentials(ClusterSessionClass.FORWARDER),
                         (session, time, buffer, offset, length, header) -> { }, 60_000,
                         "aeron:udp?endpoint=localhost:0|term-length=64k")) {
                assertTrue(MeClusterHarness.offer(reading, engineConfig(1, 2, G, 15, 1_000), 10_000) > 0);
                assertTrue(MeClusterHarness.await(reading,
                        () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
                assertTrue(MeClusterHarness.await(reading, () -> everyMemberHolds(h, 2), 20_000));

                // it asks and never reads: the answers fill its window; it sends keep-alives and never polls
                final UnsafeBuffer question = new UnsafeBuffer(JournalHeadRequestTest.headRequest(1, 2));
                final long[] next = {0};
                assertTrue("the silent session is still open", MeClusterHarness.await(reading, () -> {
                    final long now = System.currentTimeMillis();
                    if (now >= next[0]) {
                        next[0] = now + 20;
                        silent.sendKeepAlive();
                        for (int i = 0; i < 50; i++) {
                            silent.offer(question, 0, question.capacity());
                        }
                    }
                    return everyMemberHolds(h, 1);
                }, 30_000));
                assertEquals("closed by the leader", 1, metric(leader, "match_egress_stalled_session_closes_total"));
                assertSame("no leader change", leader, h.awaitLeaderQuietly());
                assertFalse("the reading client keeps its session", reading.isClosed());

                // the client connects again and its commands apply on every member
                try (AeronCluster again = h.connect(ClusterSessionClass.FORWARDER)) {
                    assertTrue(MeClusterHarness.await(reading, () -> everyMemberHolds(h, 2), 20_000));
                    assertTrue(MeClusterHarness.offer(again, create(971, 0, 100, 0, 59_000, 1), 10_000) > 0);
                    assertTrue(MeClusterHarness.await(again,
                            () -> h.outcomes.containsKey(MeClusterHarness.key(971, 0)), 20_000));
                    assertTrue(h.awaitQuiescence(again, 20_000));
                }
                assertEquals("equal journals on every member", 0, h.unionMismatches.get());
                for (final MeClusterHarness.Member m : h.members) {
                    assertArrayEquals("equal ledgers", leader.ledgerBlock(), m.ledgerBlock());
                    assertEquals(0, m.failFast.get());
                }
            }
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static com.match.infrastructure.persistence.JournalHeadRequestTest.headRequest;
import static org.junit.Assert.*;

/**
 * The journal head on three members: only a leader that still has a majority answers, and the head after a leader
 * change is never older than one reported before it.
 */
public class JournalHeadClusterTest {

    private static final int PORT_BASE = 24_000;

    /** Every JournalHead this client received: {checkTerm, checkTimeUs, journalHead}. */
    private final List<List<Long>> answers = new ArrayList<>();

    private boolean answered(final long checkTerm) {
        return answers.stream().anyMatch(a -> a.get(0) == checkTerm);
    }

    private long head(final long checkTerm) {
        final List<List<Long>> of = answers.stream().filter(a -> a.get(0) == checkTerm).toList();
        assertEquals("one answer to question " + checkTerm + " in " + answers, 1, of.size());
        assertEquals("its own time", 1_000L + checkTerm, (long) of.get(0).get(1));
        return of.get(0).get(2);
    }

    private static void send(final AeronCluster client, final byte[] frame) {
        assertTrue("the frame was offered", MeClusterHarness.offer(client, frame, 10_000) > 0);
    }

    @Test
    public void onlyALeaderWithAMajorityAnswersAndTheHeadNeverGoesBack() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "journal-head")) {
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
                send(admin, engineConfig(1, 2, G, 15, 1_000));
                assertTrue(MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
            }
            try (AeronCluster forwarder = h.connect(TestAuth.credentials(ClusterSessionClass.FORWARDER),
                    (session, ts, buffer, offset, length, header) -> {
                        final byte[] f = new byte[length];
                        buffer.getBytes(offset, f);
                        answers.addAll(JournalHeadRequestTest.heads(List.of(f)));
                    }, 60_000)) {
                for (int i = 0; i < 5; i++) {
                    send(forwarder, create(100 + i, 0, 100, 0, 59_000, 1));
                }
                send(forwarder, headRequest(1, 1_001));
                assertTrue("an answer", MeClusterHarness.await(forwarder, () -> answered(1), 20_000));
                assertTrue(h.awaitQuiescence(forwarder, 20_000));
                final long first = head(1);
                assertEquals("every record before the question", (long) h.union.lastKey(), first);

                // an ADMIN asks over the wire and gets the same head; its question writes no record
                try (AeronCluster admin = h.connect(TestAuth.credentials(ClusterSessionClass.ADMIN),
                        (session, ts, buffer, offset, length, header) -> {
                            final byte[] f = new byte[length];
                            buffer.getBytes(offset, f);
                            answers.addAll(JournalHeadRequestTest.heads(List.of(f)));
                        }, 60_000)) {
                    send(admin, headRequest(10, 1_010));
                    assertTrue("an ADMIN is answered", MeClusterHarness.await(admin, () -> answered(10), 20_000));
                    assertEquals(first, head(10));
                }

                // Cut the log to both followers: the leader keeps its role and appends, no majority holds the entries.
                for (final MeClusterHarness.Member m : h.members) {
                    m.logPartitioned = m != leader;
                }
                send(forwarder, create(200, 0, 100, 0, 59_000, 1));
                send(forwarder, headRequest(2, 1_002));
                MeClusterHarness.await(forwarder, () -> false, 3_000);
                assertEquals("still the leader", io.aeron.cluster.service.Cluster.Role.LEADER, leader.role());
                assertFalse("no answer without a majority: " + answers, answered(2));

                // It dies with them; the next leader answers what it is asked itself.
                leader.close();
                for (final MeClusterHarness.Member m : h.members) {
                    m.logPartitioned = false;
                }
                final MeClusterHarness.Member next = h.awaitLeader(leader, 30_000);
                assertNotEquals(leader.id, next.id);
                assertTrue("the client follows", MeClusterHarness.await(forwarder,
                        () -> forwarder.leaderMemberId() == next.id, 60_000));
                send(forwarder, headRequest(3, 1_003));
                assertTrue("the new leader answers", MeClusterHarness.await(forwarder, () -> answered(3), 30_000));
                assertTrue("head " + head(3) + " after " + first, head(3) >= first);

                send(forwarder, create(300, 0, 100, 0, 59_000, 1));
                send(forwarder, headRequest(4, 1_004));
                assertTrue(MeClusterHarness.await(forwarder, () -> answered(4), 30_000));
                assertTrue("the head moves on: " + answers, head(4) > head(3));
                assertFalse("the lost question stays unanswered", answered(2));
                assertEquals(0, h.unionMismatches.get());
            }
        }
    }
}

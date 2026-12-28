// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code match_client_sessions} counts the open sessions, those a member knows only from its snapshot included, and
 * drops them when they time out. The session limit judges a connect, not a restore: a member whose limit is below the
 * number of open sessions in the snapshot starts and keeps them.
 */
public class OpenSessionsClusterTest {

    private static long openSessions(final MeClusterHarness.Member m) {
        final Matcher at = Pattern.compile("(?m)^match_client_sessions (\\d+)$").matcher(m.metrics());
        assertTrue("no series match_client_sessions", at.find());
        return Long.parseLong(at.group(1));
    }

    private static boolean everyMemberHolds(final MeClusterHarness h, final int sessions) {
        for (final MeClusterHarness.Member m : h.members) {
            if (openSessions(m) != sessions) {
                return false;
            }
        }
        return true;
    }

    @Test
    public void sessionsFromASnapshotAreCountedUntilTheyTimeOut() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(28_700, "open-sessions")) {
            h.sessionTimeoutMs = 10_000;
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster first = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster second = h.connect(ClusterSessionClass.ADMIN)) {
                assertTrue(MeClusterHarness.await(first, () -> everyMemberHolds(h, 2), 20_000));
                h.snapshot(leader, first);
                second.sendKeepAlive();

                final MeClusterHarness.Member restarted = h.members[(leader.id + 1) % MeClusterHarness.MEMBERS];
                h.afterConfig = m -> m.cfg.consensusModuleContext().maxConcurrentSessions(1);
                restarted.close();
                second.sendKeepAlive();
                restarted.start();
                second.sendKeepAlive();
                assertTrue("joined", h.awaitJoined(restarted, leader, first, 8_000));
                assertEquals("both came from the snapshot", 2, restarted.service.restoredSessionCount());
                assertEquals("above its limit of one", 2, openSessions(restarted));

                // neither client sends a keep-alive any more, as after a death without a close
                final long deadline = System.currentTimeMillis() + 40_000;
                while (!everyMemberHolds(h, 0) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50);
                }
                for (final MeClusterHarness.Member m : h.members) {
                    assertEquals("member " + m.id, 0, openSessions(m));
                }
            }
        }
    }
}

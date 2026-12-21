// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.AuthKeyTable;
import com.openexchange.cluster.auth.ClusterAuthenticator;
import io.aeron.security.SessionProxy;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/** The session authority's /metrics series, rendered outside the clustered service from the live counters. */
public class AuthMetricsTest {

    @Test
    public void rendersTheThreeSeriesFromTheLiveCounters() {
        final ClusterAuthenticator authenticator = ClusterAuthenticator.forSessions(
                AuthKeyTable.empty(MatchAuth.POLICY), ClusterAuthenticator.DEFAULT_MAX_PENDING,
                () -> ClusterAuthenticator.DEFAULT_BACKUP_REQUEST_WINDOW_MS);
        final AuthMetrics metrics = new AuthMetrics(authenticator, MatchAuth.authorisationService());

        final String before = metrics.render();
        assertTrue(before, before.contains("# TYPE match_auth_sessions_accepted_total counter\n"
                + "match_auth_sessions_accepted_total 0\n"));
        assertTrue(before, before.contains("match_auth_sessions_rejected_total 0\n"));
        assertTrue(before, before.contains("# TYPE match_backup_queries_denied_total counter\n"
                + "match_backup_queries_denied_total 0\n"));

        // an empty table rejects every session: the rejection is counted and the next render shows it
        authenticator.onConnectRequest(7L, new byte[0], 1L);
        authenticator.onConnectedSession(new RejectOnly(7L), 2L);
        final String after = metrics.render();
        assertTrue(after, after.contains("match_auth_sessions_rejected_total 1\n"));
        assertTrue(after, after.contains("match_auth_sessions_accepted_total 0\n"));
    }

    private static final class RejectOnly implements SessionProxy {
        private final long sessionId;

        RejectOnly(final long sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public long sessionId() {
            return sessionId;
        }

        @Override
        public boolean challenge(final byte[] encodedChallenge) {
            return true;
        }

        @Override
        public boolean authenticate(final byte[] encodedPrincipal) {
            return true;
        }

        @Override
        public void reject() {
        }
    }
}

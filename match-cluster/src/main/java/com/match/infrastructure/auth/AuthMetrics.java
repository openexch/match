// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.ClassAuthorisationService;
import com.openexchange.cluster.auth.ClusterAuthenticator;

import java.util.Objects;

/**
 * The /metrics series of this node's session authority: the authenticator's accepted and rejected connects and the
 * class table's BackupQuery denials. Built by {@code ClusterConfig} next to the authenticator it reads; the clustered
 * service receives only {@link #render()} as text, so the state machine holds no authenticator. Read on the scrape
 * thread; both sources keep their own thread-safe counters.
 */
public final class AuthMetrics {

    private final ClusterAuthenticator authenticator;
    private final ClassAuthorisationService authorisation;

    public AuthMetrics(final ClusterAuthenticator authenticator, final ClassAuthorisationService authorisation) {
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        this.authorisation = Objects.requireNonNull(authorisation, "authorisation");
    }

    /** Prometheus text, one HELP, TYPE and value line per series. */
    public String render() {
        final StringBuilder sb = new StringBuilder(512);
        counter(sb, "match_auth_sessions_accepted_total",
                "Sessions the consensus module authenticated against ME_AUTH_KEYS on this node",
                authenticator.acceptedCount());
        counter(sb, "match_auth_sessions_rejected_total",
                "Sessions rejected at connect on this node: no, wrong or mismatched credentials, or an empty table",
                authenticator.rejectedCount());
        counter(sb, "match_backup_queries_denied_total",
                "BackupQuery requests denied by the class table on this node: only REPLICA may query",
                authorisation.deniedCount(ClassAuthorisationService.BACKUP_QUERY));
        return sb.toString();
    }

    private static void counter(final StringBuilder sb, final String name, final String help, final long value) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" counter\n");
        sb.append(name).append(' ').append(value).append('\n');
    }
}

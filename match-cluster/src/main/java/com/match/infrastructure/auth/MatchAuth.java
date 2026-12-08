// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.AuthKeyTable;
import com.openexchange.cluster.auth.AuthPolicy;
import com.openexchange.cluster.auth.ClassAuthorisationService;
import com.openexchange.cluster.auth.ClusterAuthenticator;
import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;

/**
 * The matching engine's use of the shared cluster-kit v1 authority. Every session authenticates
 * against the node-local key table ({@code ME_AUTH_KEYS} / {@code -Dmatch.auth.keys}); ME clients present
 * {@code ME_AUTH_CREDENTIAL} / {@code -Dmatch.auth.credential}. Classes: GATEWAY (market data, sends no order
 * ingress), FORWARDER (the durable lane), ADMIN (EngineConfig, operator reads) and REPLICA (the backup:
 * BackupQuery and nothing else). The ME has no user scope: every key is {@code users=*} and an id
 * list fails the load (ownership is derived from the book).
 *
 * <p>There is no anonymous mode: an empty table rejects every session, loudly.</p>
 */
public final class MatchAuth {

    public static final AuthPolicy POLICY = AuthPolicy.of("match",
            "match.auth.keys", "ME_AUTH_KEYS",
            "match.auth.credential", "ME_AUTH_CREDENTIAL",
            false,
            ClusterSessionClass.GATEWAY, ClusterSessionClass.FORWARDER, ClusterSessionClass.ADMIN,
            ClusterSessionClass.REPLICA);

    private MatchAuth() {
    }

    /**
     * The consensus-module authorisation table: REPLICA may send BackupQuery; every other (class, action),
     * HeartbeatRequest, StandbySnapshot and AdminRequest included, is denied. A later change extends this table and
     * must keep the REPLICA BackupQuery row.
     */
    public static ClassAuthorisationService authorisationService() {
        return ClassAuthorisationService.builder()
                .allow(ClusterSessionClass.REPLICA, ClassAuthorisationService.CLUSTER_PROTOCOL_ID,
                        ClassAuthorisationService.BACKUP_QUERY)
                .build();
    }

    /**
     * The authenticator over the table read from the environment; a malformed table fails here, at boot.
     * {@code sessionTimeoutNs} is read when a backup-style request arrives (after the consensus module context
     * is concluded): the fail-closed window for Aeron's shared backup session id must outlive Aeron's pending
     * session (kit docs/auth.md).
     */
    public static ClusterAuthenticator authenticatorFromEnvironment(final java.util.function.LongSupplier sessionTimeoutNs) {
        return authenticator(AuthKeyTable.fromEnvironment(POLICY), sessionTimeoutNs);
    }

    /** The consensus module's authenticator over {@code keys} (the table the member's archives also judge readers by). */
    public static ClusterAuthenticator authenticator(final AuthKeyTable keys,
                                                     final java.util.function.LongSupplier sessionTimeoutNs) {
        return new ClusterAuthenticator(keys, ClusterAuthenticator.DEFAULT_MAX_PENDING,
                () -> ClusterAuthenticator.backupWindowMsFor(sessionTimeoutNs.getAsLong()));
    }

    /**
     * The member's own reader credential: {@code ME_AUTH_CREDENTIAL} / {@code -Dmatch.auth.credential}, class REPLICA,
     * required (no default). A member presents it to its peers' archives when it replicates their log or snapshots
     * (Aeron's archive replication) and when it reads their log start at boot; a peer's archive admits a REPLICA reader
     * to replay and catalog reads only. It must authenticate against this member's own table ({@code keys}), the
     * table every member carries.
     *
     * @throws IllegalStateException unset, malformed, another class, or not a key of {@code keys}; the message names
     *                               the setting and the keyId, never the secret
     */
    public static ClusterCredentials requirePeerCredential(final AuthKeyTable keys) {
        final ClusterCredentials c =
                ClusterCredentials.requireFromEnvironment(POLICY, ArchiveAuthority.MEMBER_ARCHIVE_READER);
        if (keys.authenticate(c) == null) {
            throw new IllegalStateException(POLICY.credentialEnv() + " (-D" + POLICY.credentialProperty() + ", keyId "
                    + c.keyId() + ") does not authenticate against this member's " + POLICY.keysEnv()
                    + ": a member presents it to its peers' archives, which judge it by the same table");
        }
        return c;
    }
}

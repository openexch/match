// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.AuthKeyTable;
import com.openexchange.cluster.auth.ClassAuthorisationService;
import com.openexchange.cluster.auth.ClusterAuthenticator;
import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.archive.Archive;
import io.aeron.archive.codecs.ArchiveIdRequestDecoder;
import io.aeron.archive.codecs.BoundedReplayRequestDecoder;
import io.aeron.archive.codecs.FindLastMatchingRecordingRequestDecoder;
import io.aeron.archive.codecs.KeepAliveRequestDecoder;
import io.aeron.archive.codecs.ListRecordingRequestDecoder;
import io.aeron.archive.codecs.ListRecordingSubscriptionsRequestDecoder;
import io.aeron.archive.codecs.ListRecordingsForUriRequestDecoder;
import io.aeron.archive.codecs.ListRecordingsRequestDecoder;
import io.aeron.archive.codecs.MaxRecordedPositionRequestDecoder;
import io.aeron.archive.codecs.MessageHeaderDecoder;
import io.aeron.archive.codecs.RecordingPositionRequestDecoder;
import io.aeron.archive.codecs.ReplayRequestDecoder;
import io.aeron.archive.codecs.ReplayTokenRequestDecoder;
import io.aeron.archive.codecs.StartPositionRequestDecoder;
import io.aeron.archive.codecs.StopPositionRequestDecoder;
import io.aeron.archive.codecs.StopReplayRequestDecoder;
import io.aeron.security.AuthorisationService;
import io.aeron.security.Authenticator;
import io.aeron.security.CredentialsSupplier;
import io.aeron.security.SessionProxy;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Who may do what on one archive a member launches (the member's cluster archive or the settlement journal archive).
 * Aeron's archive default authenticates everyone and authorises every request, so any host that reaches the control
 * port could purge, truncate, detach, delete, migrate or stop recordings. Every archive a member launches installs
 * this authority instead:
 *
 * <ul>
 *   <li><b>Owner</b>: the engine's own clients (the consensus module, the service container, the snapshot and
 *       retention threads, the journal writer). They present the owner credential, 32 random bytes drawn when the
 *       authority is built; it never leaves the process and is not configured anywhere. Owner sessions may send any
 *       request.</li>
 *   <li><b>Readers</b>: a remote process presenting a {@code ME_AUTH_KEYS} credential ({@code keyId:CLASS:secretHex})
 *       of the archive's reader class (GATEWAY on the journal archive, REPLICA on the member archive), judged by
 *       the kit's {@link ClusterAuthenticator} over the member's key table. Another class is rejected at connect.
 *       Readers may only replay and read the catalog: {@link #READ_ACTIONS}. Every mutating request (start,
 *       stop or extend a recording, truncate, purge, detach, delete, attach, migrate, replicate, stop every replay)
 *       is refused with Aeron's {@code UNAUTHORISED_ACTION}.</li>
 *   <li><b>Catalog probe</b> (member archive only). SCAFFOLDING, deleted by the cluster-kit slice in which
 *       {@code LogExtent.remoteContext} takes a credential (and the catch-up watchdog and the log pruner pass the
 *       member's REPLICA credential to it); this repo then drops {@link #CATALOG_ACTIONS}, the catalog marker and the
 *       {@code catalogProbe} flag, and the member archive rejects uncredentialed sessions. Until then a session
 *       presenting no credential may read
 *       recording descriptors and positions, {@link #CATALOG_ACTIONS}, and nothing else (no replay). The kit's
 *       leader log-start probes (the catch-up watchdog and the follower retention floor, {@code LogExtent
 *       .remoteContext}) connect to a peer's archive with no credential; until the kit passes one, refusing them would
 *       stop follower log retention. Deleted with the kit release whose {@code LogExtent.remoteContext} takes a
 *       credential.</li>
 * </ul>
 *
 * Any other credential is rejected at connect. Allocation-light; the authenticator runs on the archive conductor
 * thread, the counters may be read from any thread.
 */
public final class ArchiveAuthority {

    /** The archive control protocol's schema id: what the archive passes as {@code protocolId}. */
    public static final int ARCHIVE_PROTOCOL_ID = MessageHeaderDecoder.SCHEMA_ID;

    /** Replay and catalog reads, plus the session's own housekeeping (the archive id on connect, keep-alive). */
    public static final int[] READ_ACTIONS = {
        ArchiveIdRequestDecoder.TEMPLATE_ID,
        KeepAliveRequestDecoder.TEMPLATE_ID,
        ReplayRequestDecoder.TEMPLATE_ID,
        BoundedReplayRequestDecoder.TEMPLATE_ID,
        ReplayTokenRequestDecoder.TEMPLATE_ID,
        StopReplayRequestDecoder.TEMPLATE_ID,
        ListRecordingsRequestDecoder.TEMPLATE_ID,
        ListRecordingsForUriRequestDecoder.TEMPLATE_ID,
        ListRecordingRequestDecoder.TEMPLATE_ID,
        ListRecordingSubscriptionsRequestDecoder.TEMPLATE_ID,
        FindLastMatchingRecordingRequestDecoder.TEMPLATE_ID,
        RecordingPositionRequestDecoder.TEMPLATE_ID,
        StartPositionRequestDecoder.TEMPLATE_ID,
        StopPositionRequestDecoder.TEMPLATE_ID,
        MaxRecordedPositionRequestDecoder.TEMPLATE_ID,
    };

    /**
     * SCAFFOLDING (deleted when the kit's {@code LogExtent.remoteContext} takes a credential): what the kit's
     * uncredentialed log-start probe sends ({@code LogExtent.byId / byStream}); no replay.
     */
    public static final int[] CATALOG_ACTIONS = {
        ArchiveIdRequestDecoder.TEMPLATE_ID,
        KeepAliveRequestDecoder.TEMPLATE_ID,
        ListRecordingRequestDecoder.TEMPLATE_ID,
        ListRecordingsForUriRequestDecoder.TEMPLATE_ID,
        RecordingPositionRequestDecoder.TEMPLATE_ID,
    };

    /** The class a remote reader of the settlement journal archive presents (ct-bridge, oe-marketdata). */
    public static final ClusterSessionClass JOURNAL_READER = ClusterSessionClass.GATEWAY;
    /** The class a remote reader of a member's cluster archive presents (a peer member, the backup agent). */
    public static final ClusterSessionClass MEMBER_ARCHIVE_READER = ClusterSessionClass.REPLICA;

    /** Pending owner or catalog sessions kept at most (oldest dropped: that session is rejected when it connects). */
    static final int MAX_PENDING = 1024;

    // Neither marker is a ClusterPrincipal frame (version byte 0, not 1): no key of the table can mint either.
    private static final byte[] OWNER_PRINCIPAL = {0, 'o', 'w', 'n', 'e', 'r'};
    private static final byte[] CATALOG_PRINCIPAL = {0, 'c', 'a', 't', 'a', 'l', 'o', 'g'};
    private static final byte[] OWNER_TAG = {'m', 'e', '-', 'a', 'r', 'c', 'h', 'i', 'v', 'e', '-', 'o', 'w', 'n', '1'};

    private final String name;
    private final byte[] ownerCredential;
    private final ClusterAuthenticator readers;
    private final ClassAuthorisationService readRows;
    private final ClusterSessionClass readerClass;
    /** SCAFFOLDING: see {@link #CATALOG_ACTIONS}. */
    private final boolean catalogProbe;
    private final Gate gate = new Gate();
    private final Rows rows = new Rows();

    private final AtomicLong ownerSessions = new AtomicLong();
    private final AtomicLong catalogSessions = new AtomicLong();
    private final AtomicLong granted = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();

    private ArchiveAuthority(final String name, final AuthKeyTable keys, final ClusterSessionClass readerClass,
                             final boolean catalogProbe) {
        if (keys == null) {
            throw new IllegalArgumentException("a key table is required (an empty one rejects every reader)");
        }
        this.name = name;
        final byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        this.ownerCredential = Arrays.copyOf(OWNER_TAG, OWNER_TAG.length + secret.length);
        System.arraycopy(secret, 0, ownerCredential, OWNER_TAG.length, secret.length);
        this.readers = new ClusterAuthenticator(keys);
        final ClassAuthorisationService.Builder b = ClassAuthorisationService.builder();
        for (final int action : READ_ACTIONS) {
            b.allow(readerClass, ARCHIVE_PROTOCOL_ID, action);
        }
        this.readRows = b.build();
        this.readerClass = readerClass;
        this.catalogProbe = catalogProbe;
    }

    /** The settlement journal archive: owner, and {@link #JOURNAL_READER} readers. No uncredentialed session. */
    public static ArchiveAuthority journal(final AuthKeyTable keys) {
        return new ArchiveAuthority("settlement journal archive", keys, JOURNAL_READER, false);
    }

    /** A member's cluster archive: owner, {@link #MEMBER_ARCHIVE_READER} readers and the catalog probe. */
    public static ArchiveAuthority member(final AuthKeyTable keys) {
        return new ArchiveAuthority("member archive", keys, MEMBER_ARCHIVE_READER, true);
    }

    /** Install the authenticator and the authorisation service on {@code ctx}; returns it. */
    public Archive.Context install(final Archive.Context ctx) {
        return ctx.authenticatorSupplier(() -> gate).authorisationServiceSupplier(() -> rows);
    }

    /** What the engine's own clients of this archive present. Never configured, never logged. */
    public CredentialsSupplier ownerCredentials() {
        final byte[] encoded = ownerCredential.clone();
        return new CredentialsSupplier() {
            public byte[] encodedCredentials() {
                return encoded.clone();
            }

            public byte[] onChallenge(final byte[] encodedChallenge) {
                return new byte[0];
            }
        };
    }

    public Authenticator authenticator() {
        return gate;
    }

    public AuthorisationService authorisationService() {
        return rows;
    }

    /** Sessions authenticated as the owner. */
    public long ownerSessionCount() {
        return ownerSessions.get();
    }

    /** Sessions authenticated with a reader credential. */
    public long readerSessionCount() {
        return readers.acceptedCount();
    }

    /** Uncredentialed catalog-probe sessions accepted (member archive only). */
    public long catalogSessionCount() {
        return catalogSessions.get();
    }

    /** Sessions rejected at connect (unknown, wrong-secret or uncredentialed where no probe is allowed). */
    public long rejectedSessionCount() {
        return readers.rejectedCount();
    }

    public long grantedCount() {
        return granted.get();
    }

    /** Requests refused with {@code UNAUTHORISED_ACTION}. */
    public long deniedCount() {
        return denied.get();
    }

    @Override
    public String toString() {
        return "ArchiveAuthority{" + name + " readers=" + readerClass + " catalogProbe=" + catalogProbe + "}";
    }

    private static void addCapped(final LinkedHashSet<Long> set, final long sessionId) {
        set.add(sessionId);
        if (set.size() > MAX_PENDING) {
            final Iterator<Long> oldest = set.iterator();
            oldest.next();
            oldest.remove();
        }
    }

    /** The archive's authenticator: owner by the in-process credential, readers by the key table. */
    private final class Gate implements Authenticator {
        private final LinkedHashSet<Long> pendingOwner = new LinkedHashSet<>();
        private final LinkedHashSet<Long> pendingCatalog = new LinkedHashSet<>();

        @Override
        public void onConnectRequest(final long sessionId, final byte[] encodedCredentials, final long nowMs) {
            pendingOwner.remove(sessionId); // a repeated request replaces the earlier decision
            pendingCatalog.remove(sessionId);
            if (encodedCredentials != null && MessageDigest.isEqual(encodedCredentials, ownerCredential)) {
                addCapped(pendingOwner, sessionId);
            } else if (catalogProbe && (encodedCredentials == null || encodedCredentials.length == 0)) {
                addCapped(pendingCatalog, sessionId);
            } else {
                // the key table, for the archive's reader class only: any other class (and an unknown or malformed
                // credential) is handed over as none, which clears an earlier entry and leaves no pending one, so the
                // session is rejected when it connects
                final ClusterCredentials presented = ClusterCredentials.decode(encodedCredentials);
                readers.onConnectRequest(sessionId,
                        presented != null && presented.sessionClass() == readerClass ? encodedCredentials : null, nowMs);
            }
        }

        @Override
        public void onChallengeResponse(final long sessionId, final byte[] encodedCredentials, final long nowMs) {
            pendingOwner.remove(sessionId); // never challenged: a response is foreign input
            pendingCatalog.remove(sessionId);
            readers.onChallengeResponse(sessionId, encodedCredentials, nowMs);
        }

        @Override
        public void onConnectedSession(final SessionProxy sessionProxy, final long nowMs) {
            final long id = sessionProxy.sessionId();
            if (pendingOwner.contains(id)) {
                if (sessionProxy.authenticate(OWNER_PRINCIPAL)) {
                    pendingOwner.remove(id);
                    ownerSessions.incrementAndGet();
                }
                return; // not yet: retried next cycle
            }
            if (pendingCatalog.contains(id)) {
                if (sessionProxy.authenticate(CATALOG_PRINCIPAL)) {
                    pendingCatalog.remove(id);
                    catalogSessions.incrementAndGet();
                }
                return;
            }
            readers.onConnectedSession(sessionProxy, nowMs);
        }

        @Override
        public void onChallengedSession(final SessionProxy sessionProxy, final long nowMs) {
            pendingOwner.remove(sessionProxy.sessionId());
            pendingCatalog.remove(sessionProxy.sessionId());
            readers.onChallengedSession(sessionProxy, nowMs);
        }
    }

    /** The archive's authorisation service: the owner may do anything, readers {@link #READ_ACTIONS} only. */
    private final class Rows implements AuthorisationService {
        @Override
        public boolean isAuthorised(final int protocolId, final int actionId, final Object type,
                                    final byte[] encodedPrincipal) {
            final boolean ok;
            if (protocolId != ARCHIVE_PROTOCOL_ID) {
                ok = false;
            } else if (Arrays.equals(encodedPrincipal, OWNER_PRINCIPAL)) {
                ok = true;
            } else if (Arrays.equals(encodedPrincipal, CATALOG_PRINCIPAL)) {
                ok = catalogProbe && contains(CATALOG_ACTIONS, actionId);
            } else {
                ok = readRows.isAuthorised(protocolId, actionId, type, encodedPrincipal);
            }
            (ok ? granted : denied).incrementAndGet();
            return ok;
        }
    }

    private static boolean contains(final int[] actions, final int actionId) {
        for (final int a : actions) {
            if (a == actionId) {
                return true;
            }
        }
        return false;
    }
}

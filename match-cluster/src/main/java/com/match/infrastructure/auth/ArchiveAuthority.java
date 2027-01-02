// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.AuthKeyTable;
import com.openexchange.cluster.auth.ClassAuthorisationService;
import com.openexchange.cluster.auth.ClusterAuthenticator;
import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.Counter;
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
import io.aeron.archive.codecs.StartPositionRequestDecoder;
import io.aeron.archive.codecs.StopPositionRequestDecoder;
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
 *       authority is built and configured nowhere. Owner sessions may send any request. The credential travels in
 *       each owner connect request on the media driver's control stream, so any client of the same media driver
 *       can read it there and connect as the owner: the driver directory is the boundary, and Aeron's
 *       {@code Authenticator} sees only the presented bytes, so no code here can close it. The deploy rule: the
 *       member's media driver directory is used by the member only (no other process, unit or tool attaches to it;
 *       {@code deploy/render-verify.sh} fails a render where another unit or env names it). The one exception is a
 *       settlement bridge set to read this host's journal over IPC: it holds what an owner holds, over this member's
 *       archives only.</li>
 *   <li><b>Readers</b>: a remote process proving possession of a {@code ME_AUTH_KEYS} key
 *       of the archive's reader class (GATEWAY on the journal archive, REPLICA on the member archive), judged by
 *       the kit's {@link ClusterAuthenticator} over the member's key table. Another class is rejected at connect.
 *       On the journal archive only the keys named in {@code SETTLEMENT_JOURNAL_READER_KEY_IDS} are admitted; any
 *       other GATEWAY key is rejected at connect. Readers may only replay and read the catalog:
 *       {@link #READ_ACTIONS}. Every mutating request (start, stop or extend a recording, truncate, purge, detach,
 *       delete, attach, migrate, replicate, stop a replay or every replay) is refused with Aeron's
 *       {@code UNAUTHORISED_ACTION}. The reader sends a public hello and answers a fresh Archive challenge.
 *       The key stays local. The kit's leader log-start reads
 *       (the catch-up watchdog and the follower retention floor, {@code LogExtent.remoteContext}) are REPLICA readers
 *       of a peer's member archive: they present the member's {@code ME_AUTH_CREDENTIAL}.</li>
 * </ul>
 *
 * On the journal archive the bridge's keys ({@code SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS}) have replay slots of their own:
 * a replay request of any other reader is refused with {@code UNAUTHORISED_ACTION}, and counted apart, once the other
 * readers' share is taken ({@link ReplaySlots}). The archive's answer leaves the reader's session open; the readers
 * back off and ask again.
 *
 * <p>Any other credential, and a session presenting none, is rejected at connect. Allocation-light; the authenticator
 * runs on the archive conductor thread, the counters may be read from any thread.
 */
public final class ArchiveAuthority {

    /** The archive control protocol's schema id: what the archive passes as {@code protocolId}. */
    public static final int ARCHIVE_PROTOCOL_ID = MessageHeaderDecoder.SCHEMA_ID;

    /**
     * Replay and catalog reads, plus the session's own housekeeping (the archive id on connect, keep-alive). No
     * {@code StopReplay}: it names any replay session id, so a reader could stop another reader's replay. A reader's
     * replay ends when its subscription closes (the replay's image goes away) or at the bounded replay's limit;
     * Aeron's replication and its ClusterBackup send {@code StopReplay} fire-and-forget on close, and its refusal
     * changes nothing for them.
     */
    public static final int[] READ_ACTIONS = {
        ArchiveIdRequestDecoder.TEMPLATE_ID,
        KeepAliveRequestDecoder.TEMPLATE_ID,
        ReplayRequestDecoder.TEMPLATE_ID,
        BoundedReplayRequestDecoder.TEMPLATE_ID,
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

    /** The class a remote reader of the settlement journal archive presents (ct-bridge, oe-marketdata). */
    public static final ClusterSessionClass JOURNAL_READER = ClusterSessionClass.GATEWAY;
    /** The class a remote reader of a member's cluster archive presents (a peer member, the bundle capture). */
    public static final ClusterSessionClass MEMBER_ARCHIVE_READER = ClusterSessionClass.REPLICA;

    /** Pending owner sessions kept at most (oldest dropped: that session is rejected when it connects). */
    static final int MAX_PENDING = 1024;

    // Not a ClusterPrincipal frame (version byte 0, not 1): no key of the table can mint it.
    private static final byte[] OWNER_PRINCIPAL = {0, 'o', 'w', 'n', 'e', 'r'};
    private static final byte[] OWNER_TAG = {'m', 'e', '-', 'a', 'r', 'c', 'h', 'i', 'v', 'e', '-', 'o', 'w', 'n', '1'};

    private final String name;
    private final byte[] ownerCredential;
    private final ClusterAuthenticator readers;
    private final ClassAuthorisationService readRows;
    private final ClusterSessionClass readerClass;
    /** The reader keys admitted, or null for every key of {@link #readerClass}. */
    private final int[] readerKeyIds;
    /** The principals those keys mint (the authorisation side of the same narrowing), or null. */
    private final byte[][] readerPrincipals;
    /** The principals of the settlement bridge's keys, or null on an archive without a replay reserve. */
    private final byte[][] bridgePrincipals;
    private final ReplaySlots replaySlots = new ReplaySlots();
    /** The context this authority is installed on: it holds the archive's count of running replays. */
    private volatile Archive.Context installedOn;
    private final Gate gate = new Gate();
    private final Rows rows = new Rows();

    private final AtomicLong ownerSessions = new AtomicLong();
    private final AtomicLong granted = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();
    private final AtomicLong replaysRefused = new AtomicLong();

    private ArchiveAuthority(final String name, final AuthKeyTable keys, final ClusterSessionClass readerClass,
                             final int[] readerKeyIds, final int[] bridgeKeyIds) {
        if (keys == null) {
            throw new IllegalArgumentException("a key table is required (an empty one rejects every reader)");
        }
        if (readerKeyIds != null) {
            this.readerKeyIds = readerKeyIds.clone();
            this.readerPrincipals = new byte[readerKeyIds.length][];
            for (int i = 0; i < readerKeyIds.length; i++) {
                final com.openexchange.cluster.auth.ClusterPrincipal p = keys.principalOf(readerKeyIds[i]);
                if (p == null || p.sessionClass() != readerClass) {
                    throw new IllegalArgumentException("reader key id " + readerKeyIds[i] + " is not a "
                            + readerClass + " key of ME_AUTH_KEYS");
                }
                readerPrincipals[i] = p.encode();
            }
        } else {
            this.readerKeyIds = null;
            this.readerPrincipals = null;
        }
        if (bridgeKeyIds != null) {
            this.bridgePrincipals = new byte[bridgeKeyIds.length][];
            for (int i = 0; i < bridgeKeyIds.length; i++) {
                if (!contains(readerKeyIds, bridgeKeyIds[i])) {
                    throw new IllegalArgumentException("bridge key id " + bridgeKeyIds[i] + " is not a reader key id");
                }
                bridgePrincipals[i] = keys.principalOf(bridgeKeyIds[i]).encode();
            }
        } else {
            this.bridgePrincipals = null;
        }
        this.name = name;
        final byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        this.ownerCredential = Arrays.copyOf(OWNER_TAG, OWNER_TAG.length + secret.length);
        System.arraycopy(secret, 0, ownerCredential, OWNER_TAG.length, secret.length);
        this.readers = ClusterAuthenticator.forArchive(keys);
        final ClassAuthorisationService.Builder b = ClassAuthorisationService.builder();
        for (final int action : READ_ACTIONS) {
            b.allow(readerClass, ARCHIVE_PROTOCOL_ID, action);
        }
        this.readRows = b.build();
        this.readerClass = readerClass;
    }

    /**
     * The settlement journal archive: owner, and the {@link #JOURNAL_READER} keys {@code readerKeyIds} (any other
     * key of that class is rejected at connect). No uncredentialed session. The {@code bridgeKeyIds} among them have
     * replay slots no other reader can take.
     *
     * @throws IllegalArgumentException when either list is empty, {@code readerKeyIds} names a key that is not a
     *                                  {@link #JOURNAL_READER} key of {@code keys}, or {@code bridgeKeyIds} one that
     *                                  is not in {@code readerKeyIds}
     */
    public static ArchiveAuthority journal(final AuthKeyTable keys, final int[] readerKeyIds,
                                           final int[] bridgeKeyIds) {
        if (readerKeyIds == null || readerKeyIds.length == 0) {
            throw new IllegalArgumentException("the journal archive needs at least one reader key id");
        }
        if (bridgeKeyIds == null || bridgeKeyIds.length == 0) {
            throw new IllegalArgumentException("the journal archive needs at least one bridge key id");
        }
        return new ArchiveAuthority("settlement journal archive", keys, JOURNAL_READER, readerKeyIds, bridgeKeyIds);
    }

    /** A member's cluster archive: owner and {@link #MEMBER_ARCHIVE_READER} readers. No uncredentialed session. */
    public static ArchiveAuthority member(final AuthKeyTable keys) {
        return new ArchiveAuthority("member archive", keys, MEMBER_ARCHIVE_READER, null, null);
    }

    /** The setting naming the key ids that may read the settlement journal archive. */
    public static final String JOURNAL_READER_KEY_IDS_ENV = "SETTLEMENT_JOURNAL_READER_KEY_IDS";

    /** The setting naming which of the journal readers' key ids are the settlement bridge's. */
    public static final String JOURNAL_BRIDGE_KEY_IDS_ENV = "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS";

    /**
     * Parse {@code SETTLEMENT_JOURNAL_READER_KEY_IDS}: a comma list of key ids, each a {@link #JOURNAL_READER} key
     * of {@code keys}. No default.
     *
     * @throws IllegalArgumentException naming the setting when it is unset, blank, malformed, or names a key that
     *                                  is not in the table or not of class {@link #JOURNAL_READER}
     */
    public static int[] journalReaderKeyIds(final String value, final AuthKeyTable keys) {
        final int[] ids = keyIds(JOURNAL_READER_KEY_IDS_ENV, value, "the comma list of the " + JOURNAL_READER
                + " key ids of ME_AUTH_KEYS that may read the journal archive");
        for (final int id : ids) {
            final com.openexchange.cluster.auth.ClusterPrincipal principal = keys.principalOf(id);
            if (principal == null) {
                throw new IllegalArgumentException(JOURNAL_READER_KEY_IDS_ENV + " names key id " + id
                        + ", which is not in ME_AUTH_KEYS");
            }
            if (principal.sessionClass() != JOURNAL_READER) {
                throw new IllegalArgumentException(JOURNAL_READER_KEY_IDS_ENV + " names key id " + id
                        + " of class " + principal.sessionClass() + "; a journal reader key is of class "
                        + JOURNAL_READER);
            }
        }
        return ids;
    }

    /**
     * Parse {@code SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS}: a comma list of the key ids of {@code readerKeyIds} that the
     * settlement bridges present. No default.
     *
     * @throws IllegalArgumentException naming the setting when it is unset, blank, malformed, names a key twice or
     *                                  one that is not in {@code readerKeyIds}
     */
    public static int[] journalBridgeKeyIds(final String value, final int[] readerKeyIds) {
        final int[] ids = keyIds(JOURNAL_BRIDGE_KEY_IDS_ENV, value, "the comma list of the key ids of "
                + JOURNAL_READER_KEY_IDS_ENV + " that the settlement bridges present");
        for (int i = 0; i < ids.length; i++) {
            if (!contains(readerKeyIds, ids[i])) {
                throw new IllegalArgumentException(JOURNAL_BRIDGE_KEY_IDS_ENV + " names key id " + ids[i]
                        + ", which is not in " + JOURNAL_READER_KEY_IDS_ENV);
            }
            for (int j = 0; j < i; j++) {
                if (ids[j] == ids[i]) {
                    throw new IllegalArgumentException(JOURNAL_BRIDGE_KEY_IDS_ENV + " names key id " + ids[i]
                            + " twice");
                }
            }
        }
        return ids;
    }

    private static int[] keyIds(final String setting, final String value, final String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(setting + " is required when the settlement journal is enabled"
                    + " (no default): " + what);
        }
        final String[] parts = value.split(",", -1);
        final int[] ids = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            final String p = parts[i].trim();
            try {
                ids[i] = Integer.parseInt(p);
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException(setting + " entry " + (i + 1) + " ('" + p
                        + "') is not a key id; expected a comma list of decimal key ids");
            }
        }
        return ids;
    }

    /**
     * Install the authenticator and the authorisation service on {@code ctx}, and the replay maximum the reserve is
     * counted from where this archive has one; returns it.
     */
    public Archive.Context install(final Archive.Context ctx) {
        if (bridgePrincipals != null) {
            ctx.maxConcurrentReplays(ReplaySlots.MAX_REPLAYS);
            installedOn = ctx;
        }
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

    /** Sessions rejected at connect (no, unknown, wrong-secret, other-class or unnamed-key credentials). */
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

    /** Replay requests refused because only the bridge's replay slots were left. */
    public long replaysRefusedCount() {
        return replaysRefused.get();
    }

    /** The archive label of the member's cluster archive on {@code /metrics}. */
    public static final String MEMBER_ARCHIVE_LABEL = "member";
    /** The archive label of the settlement journal archive on {@code /metrics}. */
    public static final String JOURNAL_ARCHIVE_LABEL = "journal";

    /**
     * The session and request counters of the member archive and the journal archive in the Prometheus text format,
     * one series per archive ({@code archive="member"|"journal"}); an absent archive (null) has no series.
     */
    public static String renderMetrics(final ArchiveAuthority member, final ArchiveAuthority journal) {
        if (member == null && journal == null) {
            return "";
        }
        final StringBuilder out = new StringBuilder(2048);
        series(out, "match_archive_auth_owner_sessions_total",
                "Archive sessions admitted with the engine's in-process owner credential",
                member, journal, ArchiveAuthority::ownerSessionCount);
        series(out, "match_archive_auth_reader_sessions_total",
                "Archive sessions admitted with a reader key (REPLICA on the member archive, the named GATEWAY keys on"
                        + " the journal archive)",
                member, journal, ArchiveAuthority::readerSessionCount);
        series(out, "match_archive_auth_rejected_sessions_total",
                "Archive sessions rejected at connect: no, unknown, wrong-secret, other-class or unnamed-key"
                        + " credentials",
                member, journal, ArchiveAuthority::rejectedSessionCount);
        series(out, "match_archive_auth_denied_requests_total",
                "Archive requests refused with UNAUTHORISED_ACTION (a mutation or a stop of a replay from a reader)",
                member, journal, ArchiveAuthority::deniedCount);
        series(out, "match_archive_replays_refused_total",
                "Replay requests of readers other than the settlement bridge, refused because only the bridge's replay"
                        + " slots were left (the reader asks again)",
                null, journal, ArchiveAuthority::replaysRefusedCount);
        return out.toString();
    }

    private static void series(final StringBuilder out, final String name, final String help,
                               final ArchiveAuthority member, final ArchiveAuthority journal,
                               final java.util.function.ToLongFunction<ArchiveAuthority> value) {
        if (member == null && journal == null) {
            return;
        }
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(" counter\n");
        if (member != null) {
            out.append(name).append("{archive=\"").append(MEMBER_ARCHIVE_LABEL).append("\"} ")
                    .append(value.applyAsLong(member)).append('\n');
        }
        if (journal != null) {
            out.append(name).append("{archive=\"").append(JOURNAL_ARCHIVE_LABEL).append("\"} ")
                    .append(value.applyAsLong(journal)).append('\n');
        }
    }

    @Override
    public String toString() {
        return "ArchiveAuthority{" + name + " readers=" + readerClass
                + (readerKeyIds == null ? "" : " keyIds=" + Arrays.toString(readerKeyIds)) + "}";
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

        @Override
        public void onConnectRequest(final long sessionId, final byte[] encodedCredentials, final long nowMs) {
            pendingOwner.remove(sessionId); // a repeated request replaces the earlier decision
            if (encodedCredentials != null && MessageDigest.isEqual(encodedCredentials, ownerCredential)) {
                addCapped(pendingOwner, sessionId);
            } else {
                // the key table, for the archive's reader class and admitted keys only: any other class or key (and
                // no, an unknown or a malformed credential) is handed over as none, which clears an earlier entry and
                // leaves no pending one, so the session is rejected when it connects
                final boolean admitted = encodedCredentials != null && encodedCredentials.length == 6
                        && encodedCredentials[0] == 2 && encodedCredentials[1] == readerClass.code()
                        && (readerKeyIds == null || contains(readerKeyIds, java.nio.ByteBuffer.wrap(encodedCredentials)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(2)));
                readers.onConnectRequest(sessionId, admitted ? encodedCredentials : null, nowMs);
            }
        }

        @Override
        public void onChallengeResponse(final long sessionId, final byte[] encodedCredentials, final long nowMs) {
            pendingOwner.remove(sessionId);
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
            readers.onConnectedSession(sessionProxy, nowMs);
        }

        @Override
        public void onChallengedSession(final SessionProxy sessionProxy, final long nowMs) {
            pendingOwner.remove(sessionProxy.sessionId());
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
            } else {
                ok = readRows.isAuthorised(protocolId, actionId, type, encodedPrincipal)
                        && (readerPrincipals == null || contains(readerPrincipals, encodedPrincipal));
            }
            if (ok && bridgePrincipals != null && isReplay(actionId) && !replaySlotFor(encodedPrincipal)) {
                replaysRefused.incrementAndGet();
                return false;
            }
            (ok ? granted : denied).incrementAndGet();
            return ok;
        }
    }

    private static boolean isReplay(final int actionId) {
        return actionId == ReplayRequestDecoder.TEMPLATE_ID || actionId == BoundedReplayRequestDecoder.TEMPLATE_ID;
    }

    /** Whether a replay request of {@code principal}, authorised otherwise, may take a slot now; counts it if so. */
    private boolean replaySlotFor(final byte[] principal) {
        final long nowNs = System.nanoTime();
        final Archive.Context ctx = installedOn;
        final Counter running = ctx == null ? null : ctx.replaySessionCounter();
        final long taken = running == null ? ReplaySlots.MAX_REPLAYS : replaySlots.taken(running.get(), nowNs);
        if (taken >= ReplaySlots.OTHER_READERS_LIMIT && !contains(bridgePrincipals, principal)
                && !Arrays.equals(principal, OWNER_PRINCIPAL)) {
            return false;
        }
        replaySlots.granted(nowNs);
        return true;
    }

    private static boolean contains(final byte[][] principals, final byte[] principal) {
        for (final byte[] p : principals) {
            if (Arrays.equals(p, principal)) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(final int[] values, final int value) {
        for (final int v : values) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }
}

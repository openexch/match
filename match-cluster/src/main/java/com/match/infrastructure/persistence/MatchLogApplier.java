// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine;
import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.auth.ClusterSessionClass;
import com.openexchange.cluster.auth.PrincipalGate;
import com.openexchange.cluster.log.ShadowEngine;
import com.openexchange.cluster.shadow.ShadowHeader;
import com.openexchange.cluster.shadow.ShadowIdentitySource;
import io.aeron.cluster.codecs.CloseReason;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.collections.Long2LongHashMap;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * The matching engine's replicated state, addressed by log entry: what one entry of the cluster log does to the engine,
 * without the transport around it. The service calls it for every live entry; a restore that replays a part of the log
 * calls the same methods with the positions the log reader gives it. Nothing here sends, schedules or reads a clock.
 *
 * <p><b>The image</b> a shadow carries is the member's snapshot image, byte for byte, followed by the session table: the
 * class of every client session open at that position. An order is judged by the class of the session it came from. A
 * member that starts from a full snapshot gets the sessions from Aeron, at the snapshot's position. A restore that
 * starts at an older image replays entries of sessions that Aeron no longer knows, so the image brings their classes.</p>
 *
 * <p>Service thread only.</p>
 */
final class MatchLogApplier implements ShadowEngine, ShadowIdentitySource {

    /** What the applier needs from the member around it. */
    interface Host {
        /** The cluster time unit bound from the log; null before the bind. */
        TimeUnit clusterTimeUnit();

        /** What bound it, for the refusal text. */
        String clusterTimeSource();
    }

    static final long SESSIONS_MAGIC = 0x4d45_5345_5353_494fL;
    static final int SESSIONS_VERSION = 1;
    private static final int SESSIONS_HEADER_LENGTH = Long.BYTES + Integer.BYTES + Integer.BYTES;
    private static final int SESSION_LENGTH = Long.BYTES + Integer.BYTES;
    private static final int NO_CLASS = 0;

    private final Engine engine;
    private final SbeDemuxer demuxer;
    private final EngineConfigStateMachine config;
    private final Host host;
    /** Class code by open client session: replicated, a function of the opens and closes in the log. */
    private final Long2LongHashMap sessions = new Long2LongHashMap(NO_CLASS);

    /** The image of this position is already at hand: {@link #serialize} copies it instead of encoding again. */
    private DirectBuffer imageAtHand;
    private int imageAtHandLength;
    private long lastImageHash = com.match.infrastructure.metrics.NodeMetrics.UNKNOWN_HASH;
    private boolean started;
    private boolean failed;

    MatchLogApplier(final Engine engine, final SbeDemuxer demuxer, final EngineConfigStateMachine config,
                    final Host host) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.demuxer = Objects.requireNonNull(demuxer, "demuxer");
        this.config = Objects.requireNonNull(config, "config");
        this.host = Objects.requireNonNull(host, "host");
    }

    // ------------------------------------------------------------------------------------------------ live entries

    /** One client frame at {@code logPosition}, judged as class {@code classCode}, at log time {@code logTime}. */
    void applyMessage(final int classCode, final long clusterSessionId, final long logPosition, final long logTime,
                      final DirectBuffer buffer, final int offset, final int length) {
        // the position first: it is the source of the records' egressSeq and of the book versions
        engine.setCurrentLogPosition(logPosition);
        demuxer.dispatch(classCode, clusterSessionId, buffer, offset, length, logTime);
    }

    void sessionOpened(final long clusterSessionId, final int classCode) {
        sessions.put(clusterSessionId, classCode);
    }

    void sessionClosed(final long clusterSessionId) {
        sessions.remove(clusterSessionId);
    }

    /** The class of an open session; 0 when it is not open. */
    int classOf(final long clusterSessionId) {
        return (int)sessions.get(clusterSessionId);
    }

    int sessionCount() {
        return sessions.size();
    }

    /** The open sessions, ascending. */
    long[] sessionIds() {
        final long[] ids = new long[sessions.size()];
        int i = 0;
        for (final Long2LongHashMap.KeyIterator it = sessions.keySet().iterator(); it.hasNext(); ) {
            ids[i++] = it.nextValue();
        }
        Arrays.sort(ids);
        return ids;
    }

    // ------------------------------------------------------------------------------------------------ the image

    /** The member's snapshot image at offset 0 of {@code dst}; returns its length. */
    int encodeImage(final MutableDirectBuffer dst) {
        final int length = SnapshotCodec.serialize(engine, boundUnit(), dst);
        lastImageHash = AppClusteredService.telemetryStateHash(dst, 0, length);
        return length;
    }

    /** The state hash of the last image encoded here; {@code UNKNOWN_HASH} before the first one. */
    long lastImageHash() {
        return lastImageHash;
    }

    /** Until {@link #clearImageAtHand}, the engine does not change and {@link #serialize} copies these bytes. */
    void imageAtHand(final DirectBuffer image, final int length) {
        imageAtHand = Objects.requireNonNull(image, "image");
        imageAtHandLength = length;
    }

    void clearImageAtHand() {
        imageAtHand = null;
        imageAtHandLength = 0;
    }

    /**
     * Restore a snapshot image. An image of another time unit, and one that lost an order, are refused by an exception.
     *
     * @return false when this build cannot run the recorded config; the state machine logged it and ran its fail-fast
     */
    boolean restoreImage(final DirectBuffer buf, final int offset, final int length) {
        // The image's cluster time unit against the unit this member bound from the log, before anything is
        // decoded: an image of another unit is refused by name (Aeron's marker check covers Aeron's own snapshots,
        // not this image's bytes). The restore step binds the unit first.
        if (host.clusterTimeUnit() == null) {
            throw new IllegalStateException("[SNAPSHOT] refused: no cluster time unit is bound before the restore");
        }
        final TimeUnit imageUnit = SnapshotCodec.clusterTimeUnit(buf, offset, length);
        if (imageUnit != host.clusterTimeUnit()) {
            throw new IllegalStateException("[SNAPSHOT] refused: the image's cluster time unit " + imageUnit
                    + " != bound " + host.clusterTimeUnit() + " (" + host.clusterTimeSource()
                    + "); nothing was installed");
        }
        // Decode via the shared codec (same class that wrote the bytes in onTakeSnapshot).
        // The codec restores the engine's order books + order-id generator in place.
        final SnapshotCodec.Decoded decoded = SnapshotCodec.deserialize(buf, offset, length, engine);

        // The trade-id generator was restored into the engine in place by the codec.
        System.out.println("[SNAPSHOT] Restored OrderIdGenerator=" + decoded.orderIdGenerator
                + " TradeIdGenerator=" + decoded.tradeIdGenerator);

        // A config-bearing snapshot restored the recorded EngineConfig and rebuilt the engines from it,
        // identically to the original creation. The node-local check runs after every restore that
        // brought a recorded config: (a) supported behaviour, (b) wire ceiling within this jar; a
        // failure stops this node with exit 78 (a restart cannot fix the jar).
        if (decoded.engineConfigPresent) {
            System.out.println("[SNAPSHOT] Restored engineConfig: " + engine.getEngineConfig().describe()
                    + (decoded.identityPresent ? " identity=" + engine.meIdentity() : ""));
            if (!config.checkAfterRestore()) {
                return false; // logged and failed fast by the state machine
            }
        }

        // A restore that dropped an order never serves. The codec already refuses such an image before it
        // installs anything, so this is a belt: a member that cannot hold the replicated books exits; it never
        // serves a different state. loadSnapshot turns the throw into the CRITICAL refusal, readiness 503 and
        // failFast. The one check that runs after the install is the node-local one above (checkAfterRestore): the
        // image is valid, this jar cannot run it.
        if (decoded.rejectedOrders > 0) {
            throw new IllegalStateException("[SNAPSHOT] " + decoded.rejectedOrders + " order(s) dropped during restore"
                    + " (geometry mismatch or no engineConfig block): state loss, refusing to serve");
        }

        System.out.println("[SNAPSHOT] Snapshot load complete. Consumed "
                + decoded.bytesConsumed + " bytes of " + length);
        return true;
    }

    // ------------------------------------------------------------------------------------------------ ShadowEngine

    @Override
    public int engineId() {
        return ShadowHeader.ENGINE_MATCH;
    }

    @Override
    public void genesis() {
        startOnce();
    }

    /** The image, then the session table behind it: {@link #serialize}'s bytes and nothing after them. */
    @Override
    public void restore(final DirectBuffer image, final int length) {
        startOnce();
        final int imageLength = imageLength(image, length);
        // the table is read before anything is installed: a bad one leaves the engine as it was
        final Long2LongHashMap table = readSessions(image, imageLength, length);
        if (!restoreImage(image, 0, imageLength)) {
            throw new IllegalStateException("this build cannot run the image's recorded config (see the CRITICAL lines"
                    + " above)");
        }
        sessions.clear();
        sessions.putAll(table);
    }

    @Override
    public int serialize(final MutableDirectBuffer dst) {
        final int imageLength;
        if (imageAtHand != null) {
            imageLength = imageAtHandLength;
            dst.putBytes(0, imageAtHand, 0, imageLength);
        } else {
            imageLength = encodeImage(dst);
        }
        int at = imageLength;
        dst.putLong(at, SESSIONS_MAGIC);
        dst.putInt(at + Long.BYTES, SESSIONS_VERSION);
        dst.putInt(at + Long.BYTES + Integer.BYTES, sessions.size());
        at += SESSIONS_HEADER_LENGTH;
        for (final long id : sessionIds()) {
            dst.putLong(at, id);
            dst.putInt(at + Long.BYTES, classOf(id));
            at += SESSION_LENGTH;
        }
        return at;
    }

    /** The length of the snapshot image at the start of a shadow's payload, from the image's own header. */
    static int imageLength(final DirectBuffer payload, final int length) {
        if (length < SnapshotCodec.ENVELOPE_HEADER_LENGTH) {
            throw new IllegalStateException("shadow payload of " + length + " byte(s) holds no snapshot image");
        }
        final long imageLength = (long)SnapshotCodec.ENVELOPE_HEADER_LENGTH
                + payload.getInt(SnapshotCodec.ENVELOPE_LENGTH_OFFSET);
        if (imageLength <= SnapshotCodec.ENVELOPE_HEADER_LENGTH || imageLength > length - SESSIONS_HEADER_LENGTH) {
            throw new IllegalStateException("shadow payload of " + length + " byte(s) names an image of " + imageLength
                    + " and has no session table behind it");
        }
        return (int)imageLength;
    }

    private static Long2LongHashMap readSessions(final DirectBuffer src, final int offset, final int length) {
        final long magic = src.getLong(offset);
        final int version = src.getInt(offset + Long.BYTES);
        final int count = src.getInt(offset + Long.BYTES + Integer.BYTES);
        if (magic != SESSIONS_MAGIC || version != SESSIONS_VERSION) {
            throw new IllegalStateException("shadow session table: magic " + Long.toHexString(magic) + " version "
                    + version + ", this build reads version " + SESSIONS_VERSION);
        }
        if (count < 0 || offset + (long)SESSIONS_HEADER_LENGTH + (long)count * SESSION_LENGTH != length) {
            throw new IllegalStateException("shadow session table: " + count + " session(s) do not end at the payload's"
                    + " end " + length);
        }
        final Long2LongHashMap table = new Long2LongHashMap(NO_CLASS);
        long previous = Long.MIN_VALUE;
        int at = offset + SESSIONS_HEADER_LENGTH;
        for (int i = 0; i < count; i++) {
            final long id = src.getLong(at);
            final int classCode = src.getInt(at + Long.BYTES);
            if (i > 0 && id <= previous
                    || ClusterSessionClass.of(classCode) == ClusterSessionClass.UNSET) {
                throw new IllegalStateException("shadow session table: session " + id + " of class " + classCode
                        + " after " + previous);
            }
            table.put(id, classCode);
            previous = id;
            at += SESSION_LENGTH;
        }
        return table;
    }

    @Override
    public void onSessionOpen(final long clusterSessionId, final long logPosition, final long timestamp,
                              final byte[] encodedPrincipal) {
        final int classCode = PrincipalGate.requireClass(encodedPrincipal, "replayed session open", clusterSessionId,
                logPosition);
        engine.advanceLogTime(timestamp);
        sessionOpened(clusterSessionId, classCode);
    }

    @Override
    public void onSessionClose(final long clusterSessionId, final long logPosition, final long timestamp,
                               final CloseReason closeReason) {
        engine.advanceLogTime(timestamp);
        sessionClosed(clusterSessionId);
    }

    @Override
    public boolean onSessionMessage(final long clusterSessionId, final long logPosition, final long timestamp,
                                    final DirectBuffer buffer, final int offset, final int length) {
        final int classCode = classOf(clusterSessionId);
        if (classCode == NO_CLASS) {
            failed = true;
            throw new IllegalStateException("replayed message at " + logPosition + " from session " + clusterSessionId
                    + ", which is not open");
        }
        final long logTime = engine.advanceLogTime(timestamp);
        try {
            applyMessage(classCode, clusterSessionId, logPosition, logTime, buffer, offset, length);
        } catch (final RuntimeException | Error failure) {
            failed = true;
            throw failure;
        }
        return true;
    }

    /** No timer changes the engine; its entry moves the log time like any other. */
    @Override
    public int onTimerEvent(final long correlationId, final long logPosition, final long timestamp) {
        engine.advanceLogTime(timestamp);
        return 0;
    }

    @Override
    public void onNewLeadershipTermEvent(final long leadershipTermId, final long logPosition, final long timestamp,
                                         final TimeUnit timeUnit, final int appVersion) {
        if (engine.onLeadershipTerm(logPosition, MemberCompat.fromAppVersion(appVersion))) {
            engine.advanceLogTime(timestamp);
        } // else: a repeat of an event the state already holds
    }

    boolean failed() {
        return failed;
    }

    private void startOnce() {
        if (started || !engine.isVirgin() || engine.logTime() != 0 || engine.termPosition() >= 0) {
            throw new IllegalStateException("the engine already has a state");
        }
        started = true;
    }

    private TimeUnit boundUnit() {
        return Objects.requireNonNull(host.clusterTimeUnit(), "no cluster time unit is bound");
    }

    // ------------------------------------------------------------------------------------------------ identity

    @Override
    public long genesisId() {
        final com.match.application.engine.EngineConfigState recorded = engine.getEngineConfig();
        return recorded == null ? 0L : recorded.genesisId;
    }

    /** The engine numbers its journal records from the genesis on, on every member, whether that member writes them. */
    @Override
    public boolean journalEnabled() {
        return engine.meIdentity().isBound();
    }

    @Override
    public long journalSeq() {
        return engine.meIdentity().journalHead();
    }

    /** The version of the layout the recorded behaviour writes its image in: diagnostic only. */
    @Override
    public int payloadLayoutHint() {
        return SnapshotCodec.layoutFor(SnapshotCodec.LAYOUTS, engine).version();
    }
}

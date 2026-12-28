// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine;
import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.auth.ClusterPrincipal;
import com.openexchange.cluster.log.ShadowEngine;
import io.aeron.cluster.codecs.CloseReason;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/** One-shot, offline Match restore. No cluster, journal writer or egress publisher. */
public final class MatchRestoreVerifier implements ShadowEngine {
    private final Engine engine = Engine.deferredUntilConfig();
    private final EngineConfigStateMachine config = new EngineConfigStateMachine(engine,
            () -> { throw new IllegalStateException("incompatible Match configuration"); }, ignored -> {});
    private final SbeDemuxer ingress = new SbeDemuxer(engine);
    private final HashMap<Long, Integer> sessions = new HashMap<>();
    TimeUnit clock; // set before the restore, from the export

    MatchRestoreVerifier() {
        ingress.setEngineConfigHandler(config::onEngineConfig);
        ingress.setAddMarketHandler(config::onAddMarket);
        ingress.setPrepareMarketHandler(config::onPrepareMarket);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected export directory");
        // Engine diagnostics may go to stdout. Reserve the original stream for a single successful result.
        PrintStream output = System.out;
        System.setOut(System.err);
        output.println(verify(Path.of(args[0])));
    }

    static String verify(Path directory) throws Exception {
        var reader = new MatchRestoreVerifier();
        try {
            var replay = OfflineReplay.verify(directory, reader, unit -> reader.clock = unit,
                    reader.engine::setCurrentLogPosition);
            var live = reader.engine.getOrderIdToOmsOrderId();
            var orders = new TreeSet<Long>();
            for (long orderId : live.sortedKeys()) orders.add(live.get(orderId));
            var digest = MessageDigest.getInstance("SHA-256");
            var bytes = ByteBuffer.allocate(Long.BYTES);
            for (long id : orders) {
                if (id <= 0) throw new IllegalStateException("invalid live OMS order");
                digest.update(bytes.putLong(0, id).array());
            }
            var identity = reader.engine.meIdentity();
            return String.format(java.util.Locale.ROOT, """
                    {"engine":"match","snapshotPosition":%d,"targetPosition":%d,"events":%d,"stateSha256":"%s","meEpoch":%d,"journalSeq":%d,"tradeId":%d,"liveOrders":%d,"liveOrdersSha256":"%s"}""",
                    replay.snapshotPosition(), replay.targetPosition(), replay.events(), replay.stateSha256(),
                            identity.meEpoch(), identity.nextJournalSeq() - 1, reader.engine.getTradeIdGenerator() - 1,
                            orders.size(), HexFormat.of().formatHex(digest.digest()));
        } finally {
            reader.engine.close();
        }
    }

    @Override public int engineId() { return 2; }
    @Override public void genesis() { throw new UnsupportedOperationException("snapshot required"); }

    @Override public void restore(DirectBuffer image, int length) {
        var decoded = SnapshotCodec.deserialize(image, 0, length, engine);
        if (decoded.clusterTimeUnit != clock || decoded.bytesConsumed != length || decoded.rejectedOrders != 0
                || !decoded.engineConfigPresent || !decoded.identityPresent || !config.checkAfterRestore()) {
            throw new IllegalStateException("unusable Match snapshot");
        }
    }

    @Override public int serialize(MutableDirectBuffer dst) {
        return SnapshotCodec.serialize(engine, clock, dst);
    }

    @Override public void onSessionOpen(long id, long position, long timestamp, byte[] principal) {
        int code = ClusterPrincipal.classCodeOf(principal);
        if (code == 0 || sessions.putIfAbsent(id, code) != null) {
            throw new IllegalArgumentException("invalid Match session open");
        }
        engine.advanceLogTime(timestamp);
    }

    @Override public void onSessionClose(long id, long position, long timestamp, CloseReason reason) {
        if (sessions.remove(id) == null) throw new IllegalArgumentException("missing Match session");
        engine.advanceLogTime(timestamp);
    }

    @Override public boolean onSessionMessage(long id, long position, long timestamp,
                                               DirectBuffer buffer, int offset, int length) {
        Integer code = sessions.get(id);
        if (code == null) throw new IllegalArgumentException("missing Match session");
        engine.setCurrentLogPosition(position);
        ingress.dispatch(code, id, buffer, offset, length, engine.advanceLogTime(timestamp));
        return true;
    }

    @Override public int onTimerEvent(long id, long position, long timestamp) {
        engine.advanceLogTime(timestamp);
        return 0;
    }

    /** A repeat (an event at or below the last applied one, which the image may already hold) changes nothing. */
    @Override public void onNewLeadershipTermEvent(long id, long position, long timestamp, TimeUnit unit,
                                                   int appVersion) {
        if (clock != unit) throw new IllegalArgumentException("clock mismatch");
        if (engine.onLeadershipTerm(position, MemberCompat.fromAppVersion(appVersion))) {
            engine.advanceLogTime(timestamp);
        }
    }
}

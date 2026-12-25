// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.match.infrastructure.mejournal.generated.MessageHeaderDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import com.match.infrastructure.mejournal.generated.TradeDecoder;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.match.infrastructure.persistence.DurableLedgerV2Test.cancel;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.order;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.releaseFrame;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.upTo;
import static com.match.infrastructure.persistence.TifFrames.ASK;
import static com.match.infrastructure.persistence.TifFrames.BID;
import static com.match.infrastructure.persistence.TifFrames.FOK;
import static com.match.infrastructure.persistence.TifFrames.GTC;
import static com.match.infrastructure.persistence.TifFrames.IOC;
import static com.match.infrastructure.persistence.TifFrames.amendRaw;
import static com.match.infrastructure.persistence.TifFrames.limit;
import static com.match.infrastructure.persistence.TifFrames.marketAt;

/**
 * The E1 scenario corpus, captured once from the in-JVM cluster harness ({@link MeClusterHarness}:
 * three ME members in one JVM, each member's settlement-journal ring drained into its own frame list). Every scenario
 * boots a fresh three-member cluster, binds it with a behaviour-2 FRESH EngineConfig and drives the E1 commands
 * through a FORWARDER session; the output per scenario is {@code member<k>.fjc} (k = 0..2) and a
 * {@code MANIFEST}, all under one {@code SHA256SUMS}.
 *
 * <p>Recording boundaries: the harness drains rings, not Archive recordings, so this tool synthesises them:
 * an FJC {@code RECORDING <ordinal>} marker at every start of a member (ordinal = the member's start count) and a
 * {@code STOP} at every close (the ring is drained at close, so the STOP follows the member's last frame). A member
 * restart therefore maps to STOP, RECORDING. The one non-ME frame (a schema 3 v1 JournalTrade, scenario
 * {@code schema3_record}) is appended to member 0's last recording before its STOP and named in the MANIFEST.</p>
 *
 * <p>The capture is byte-reproducible. A harness run varies in three things only, and the tool pins each: which member
 * the election makes leader (so which member a scenario darkens or restarts), pinned by appointing member 0 leader;
 * the market data flush timer, whose fires are log entries at wall-clock moments that shift every later log position,
 * kept out of the capture by a flush period ({@link #FLUSH_INTERVAL_MS}) longer than any capture;
 * and the cluster time of each log entry (wall clock), which the tool replaces in every Trade, Terminal and
 * CommandOutcome with its canonical value: the k-th distinct cluster time of the scenario (ascending, over every
 * member and epoch) becomes {@link #CANONICAL_TIME_BASE_US} + k * {@link #CANONICAL_TIME_STEP_US}. The map keeps
 * order and equality, so the copies of one record stay byte-equal across members and the time never goes back on a
 * stream; the MANIFEST states the rule. Log positions (egressSeq, appliedPosition) are a function of the scenario's
 * command sequence and are kept as the ME wrote them.</p>
 *
 * <p>Usage: {@code MeJournalCorpusCaptureTest#capture} with {@code -Dme.e1.capture.dir=<dir>}, optionally
 * {@code -Dme.e1.capture.scenarios=a,b} (a subset per JVM) and {@code -Dme.e1.capture.portBase=<port>} (default
 * 27000; scenario i uses portBase + 300 (i + 1)). Two captures of the same commit are byte-identical.</p>
 */
final class MeJournalCorpusCapture {

    static final long G = BehaviourTwoHarness.G;
    static final long G2 = 0x2234_5678_9ABC_DEF2L;
    /** 2026-01-01T00:00:00.000123Z in epoch microseconds: not a whole millisecond, so a millisecond reader shows. */
    static final long CANONICAL_TIME_BASE_US = 1_767_225_600_000_123L;
    static final long CANONICAL_TIME_STEP_US = 1_000L;
    static final int ME_JOURNAL_SCHEMA_VERSION = 2;
    /** The market data flush period of a capture: one hour, longer than any capture runs. */
    static final long FLUSH_INTERVAL_MS = 3_600_000L;
    static final List<String> SCENARIOS = List.of("plain_fill", "partial_cancel", "iceberg_slices", "replace", "ioc", "fok",
            "stop_child", "market_budget", "release", "fresh_config", "dark_node_hole", "regenesis", "schema3_record",
            "maker_sweep", "restart_rejournal");

    /** One member's capture: its frames and the [from, to) frame index of each recording. */
    static final class MemberLog {
        final List<int[]> recordings = new ArrayList<>();
        int open = -1;
        final List<byte[]> appended = new ArrayList<>();
    }

    /** A running scenario: the harness, the clients, the per-member recording boundaries. */
    static final class Run implements AutoCloseable {
        final MeClusterHarness h;
        final MemberLog[] logs = new MemberLog[MeClusterHarness.MEMBERS];
        AeronCluster admin;
        AeronCluster fwd;
        int freshRecords;
        final List<String> notes = new ArrayList<>();
        private boolean closed;

        Run(final int portBase, final String name) throws InterruptedException {
            h = new MeClusterHarness(portBase, "e1-" + name);
            // a fixed leader: the member a scenario darkens or restarts (the first live follower) is then always member 1
            h.afterConfig = m -> m.cfg.consensusModuleContext().appointedLeaderId(0);
            // no flush timer fires within a capture: a TimerEvent lands in the log at a wall-clock moment and would
            // move every later log position (egressSeq, appliedPosition) by its 64 bytes
            h.beforeLaunch = (m, s) -> s.marketDataFlushIntervalMs = FLUSH_INTERVAL_MS;
            for (int i = 0; i < logs.length; i++) {
                logs[i] = new MemberLog();
            }
            h.startAll();
            for (int i = 0; i < logs.length; i++) {
                started(i);
            }
            h.awaitLeader(null, 30_000);
            connect();
        }

        void started(final int m) {
            logs[m].open = h.members[m].frames.size();
        }

        void stopped(final int m) {
            logs[m].recordings.add(new int[] {logs[m].open, h.members[m].frames.size()});
            logs[m].open = -1;
        }

        void connect() throws InterruptedException {
            CloseHelper.quietClose(admin);
            CloseHelper.quietClose(fwd);
            admin = h.connect(ClusterSessionClass.ADMIN);
            fwd = h.connect(ClusterSessionClass.FORWARDER);
        }

        void fresh(final long genesis) {
            send(admin, BehaviourTwoLog.engineConfigWith(1, 2, genesis, 14, 1_000_000, false, 4_096, 100, 0, 1));
            freshRecords += MeClusterHarness.MEMBERS;
            final int expect = freshRecords;
            if (!MeClusterHarness.await(admin, () -> h.engineConfigRecords.get() >= expect, 30_000)) {
                throw new IllegalStateException("FRESH not journaled on every member");
            }
        }

        static void send(final AeronCluster c, final byte[] frame) {
            if (MeClusterHarness.offer(c, frame, 10_000) <= 0) {
                throw new IllegalStateException("offer refused");
            }
        }

        /** Sends a durable command and waits for its record 3; returns {result, orderId, journalSeq}. */
        long[] command(final byte[] frame) {
            final long hi = new UnsafeBuffer(frame).getLong(8, ByteOrder.LITTLE_ENDIAN);
            final long lo = new UnsafeBuffer(frame).getLong(16, ByteOrder.LITTLE_ENDIAN);
            send(fwd, frame);
            final String key = MeClusterHarness.key(hi, lo);
            if (!MeClusterHarness.await(fwd, () -> h.outcomes.containsKey(key), 20_000)) {
                throw new IllegalStateException("no record 3 for " + key);
            }
            return h.outcomes.get(key);
        }

        void release(final long releaseSeq, final long[]... entries) {
            send(fwd, releaseFrame(releaseSeq, entries));
            if (!MeClusterHarness.await(fwd, () -> h.releases.containsKey(releaseSeq), 20_000)) {
                throw new IllegalStateException("no record 4 for release " + releaseSeq);
            }
        }

        void quiesce() {
            if (!h.awaitQuiescence(fwd, 30_000)) {
                throw new IllegalStateException("the live members did not quiesce");
            }
        }

        MeClusterHarness.Member follower() throws InterruptedException {
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            for (final MeClusterHarness.Member m : h.members) {
                if (m != leader && m.live) {
                    return m;
                }
            }
            throw new IllegalStateException("no live follower");
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            CloseHelper.quietClose(admin);
            CloseHelper.quietClose(fwd);
            for (final MeClusterHarness.Member m : h.members) {
                if (m.live) {
                    m.close();
                    stopped(m.id);
                }
            }
            h.close();
        }
    }

    /** The scenarios, by name. */
    static void drive(final String name, final Run r) throws Exception {
        r.fresh(G);
        switch (name) {
            case "plain_fill" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
            }
            case "partial_cancel" -> {
                final long leg = r.command(limit(1, 0, 100, ASK, 60_000, 3, GTC))[1];
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.command(cancel(1, 1, 100, leg));
            }
            case "iceberg_slices" -> {
                // the core works an iceberg as successive CREATE slices of one order (attempts 0, 1, 2)
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.command(limit(1, 1, 100, ASK, 60_000, 1, GTC));
                r.command(limit(3, 0, 200, BID, 60_000, 1, GTC));
                r.command(limit(1, 2, 100, ASK, 60_000, 1, GTC));
            }
            case "replace" -> {
                final long leg = r.command(limit(1, 0, 100, ASK, 60_000, 10, GTC))[1];
                r.command(limit(2, 0, 200, BID, 60_000, 3, GTC));
                final long[] applied = r.command(amendRaw(1, 1, 100, leg, ASK, 60_000, 8, 0, GTC, DurableLedgerV2Test.fp(10)));
                r.notes.add("replace APPLIED (oldCancelled 1) attempt 1 -> leg " + applied[1]);
                r.command(limit(3, 0, 200, BID, 60_000, 4, GTC));
                r.command(amendRaw(1, 2, 100, applied[1], ASK, 60_000, 2, 0, GTC, DurableLedgerV2Test.fp(5)));
                r.notes.add("replace REJECTED (oldCancelled 1, AMEND_NO_REMAINDER) attempt 2");
            }
            case "ioc" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 3, IOC));
            }
            case "fok" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 2, FOK)); // unfillable
                r.command(limit(3, 0, 200, BID, 60_000, 1, FOK)); // fills
            }
            case "stop_child" -> {
                // a triggered stop reaches the ME as its MARKET child CREATE
                r.command(limit(1, 0, 100, BID, 60_000, 2, GTC));
                r.command(marketAt(2, 0, 200, ASK, DurableLedgerV2Test.fp(54_000), 1, 0, GTC));
            }
            case "market_budget" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(marketAt(2, 0, 200, BID, DurableLedgerV2Test.fp(66_000), 1, 30_000, GTC)); // the budget pays half
            }
            case "release" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.release(1, upTo(1, 0), order(2));
            }
            case "fresh_config" -> r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
            case "dark_node_hole" -> {
                // the drill A shape of MeJournalHoleAfterSnapshotDrillTest: a follower's journal is
                // held (its ring no longer drained) while load flows, the cluster snapshots at P, the follower is closed
                // with its undrained ring discarded, then restarted: it restores at P and journals only above P
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.quiesce();
                final MeClusterHarness.Member dark = r.follower();
                dark.journal = null; // hold: nothing more of this member's ring reaches its stream
                r.notes.add("member " + dark.id + ": journal held after h1 (ring undrained)");
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.command(limit(3, 0, 100, ASK, 61_000, 1, GTC));
                final MeClusterHarness.Member leader = r.h.awaitLeader(null, 30_000);
                r.h.snapshot(leader, r.fwd);
                r.notes.add("cluster snapshot after h3; member " + dark.id + " closed with its held ring discarded, restarted");
                dark.close();
                r.stopped(dark.id);
                dark.start();
                r.started(dark.id);
                final MeClusterHarness.Member leader2 = r.h.awaitLeader(null, 30_000);
                if (!r.h.awaitJoined(dark, leader2, r.fwd, 60_000)) {
                    throw new IllegalStateException("member " + dark.id + " did not rejoin");
                }
                r.command(limit(4, 0, 200, BID, 61_000, 1, GTC));
                r.command(limit(5, 0, 100, ASK, 62_000, 1, GTC));
            }
            case "maker_sweep" -> {
                // (a 62 in E1): one taker against three resting makers and one taker partially filling a
                // larger maker; records as the ME journals them (whether two trades are ever adjacent is the question)
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 101, ASK, 60_000, 1, GTC));
                r.command(limit(3, 0, 102, ASK, 60_000, 1, GTC));
                r.command(limit(4, 0, 200, BID, 60_000, 3, GTC));
                r.command(limit(5, 0, 103, ASK, 61_000, 5, GTC));
                r.command(limit(6, 0, 201, BID, 61_000, 2, IOC));
                r.command(marketAt(7, 0, 202, BID, DurableLedgerV2Test.fp(67_100), 2, 1_000_000, GTC));
            }
            case "restart_rejournal" -> {
                // The realistic restart shape: a follower closed and restarted with no snapshot
                // re-journals from seq 1 in a new recording, overlapping what it had already delivered
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.quiesce();
                final MeClusterHarness.Member m = r.follower();
                m.close();
                r.stopped(m.id);
                r.notes.add("member " + m.id + " closed after h2 (no snapshot), restarted after h4: its new recording "
                        + "re-journals from seq 1");
                r.command(limit(3, 0, 100, ASK, 61_000, 1, GTC));
                r.command(limit(4, 0, 200, BID, 61_000, 1, GTC));
                m.start();
                r.started(m.id);
                final MeClusterHarness.Member leader = r.h.awaitLeader(null, 30_000);
                if (!r.h.awaitJoined(m, leader, r.fwd, 60_000)) {
                    throw new IllegalStateException("member " + m.id + " did not rejoin");
                }
                r.command(limit(5, 0, 100, ASK, 62_000, 1, GTC));
            }
            case "regenesis" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.quiesce();
                CloseHelper.quietClose(r.admin);
                CloseHelper.quietClose(r.fwd);
                for (final MeClusterHarness.Member m : r.h.members) {
                    m.close();
                    r.stopped(m.id);
                    IoUtil.delete(m.baseDir(), false); // a clean genesis: the ME state is gone, the stream is not
                }
                r.notes.add("every member closed and wiped, restarted, FRESH under the second epoch");
                for (final MeClusterHarness.Member m : r.h.members) {
                    m.start();
                    r.started(m.id);
                }
                r.h.awaitLeader(null, 30_000);
                r.connect();
                r.fresh(G2);
                r.command(limit(11, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(12, 0, 200, BID, 60_000, 1, GTC));
            }
            case "schema3_record" -> {
                r.command(limit(1, 0, 100, ASK, 60_000, 1, GTC));
                r.command(limit(2, 0, 200, BID, 60_000, 1, GTC));
                r.quiesce();
                r.logs[0].appended.add(schema3Trade());
                r.notes.add("member 0: one schema 3 v1 JournalTrade appended after the ME's frames (synthetic, not ME-produced)");
            }
            default -> throw new IllegalArgumentException(name);
        }
        r.quiesce();
    }

    /**
     * A schema 3 v1 JournalTrade, the only non-ME frame of the corpus: a frame of a foreign schema that every journal
     * reader must refuse. Written by hand at its fixed layout (8-byte header, 93-byte root block, little-endian), so
     * the corpus keeps its bytes without the retired settlement journal codecs.
     */
    static byte[] schema3Trade() {
        final ByteBuffer b = ByteBuffer.allocate(8 + 93).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(0, (short) 93).putShort(2, (short) 1).putShort(4, (short) 3).putShort(6, (short) 1);
        final int r = 8;
        b.putLong(r, 1000L)                     // egressSeq
                .putLong(r + 8, 42L)            // tradeId
                .putInt(r + 16, 1)              // marketId
                .putLong(r + 20, 11L)           // takerOrderId
                .putLong(r + 28, 200L)          // takerUserId
                .putLong(r + 36, 22L)           // makerOrderId
                .putLong(r + 44, 100L)          // makerUserId
                .putLong(r + 52, 6_000_000_000_000L) // price
                .putLong(r + 60, 100_000_000L)  // quantity
                .put(r + 68, (byte) 1)          // takerIsBuy TRUE
                .putLong(r + 69, 1_752_100_000_123L) // timestamp
                .putLong(r + 77, 2L)            // takerOmsOrderId
                .putLong(r + 85, 1L);           // makerOmsOrderId
        return b.array();
    }

    // ------------------------------------------------------------------ output

    static byte[] fjc(final MeClusterHarness.Member m, final MemberLog log, final Map<Long, Long> canonicalTime) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {0x46, 0x4A, 0x43, 0x31});
        long ordinal = 0;
        for (int i = 0; i < log.recordings.size(); i++) {
            final int[] rec = log.recordings.get(i);
            out.write(1);
            i64(out, ordinal++);
            for (int f = rec[0]; f < rec[1]; f++) {
                frame(out, canonicalTime(m.frames.get(f), canonicalTime));
            }
            if (i == log.recordings.size() - 1) {
                for (final byte[] extra : log.appended) {
                    frame(out, extra);
                }
            }
            out.write(3);
        }
        return out.toByteArray();
    }

    /** The absolute offset of a record's cluster time, or -1 when the record carries none (or is not schema 4). */
    static int clusterTimeOffset(final byte[] f) {
        if (schema(f) != 4) {
            return -1;
        }
        return switch (template(f)) {
            case TradeDecoder.TEMPLATE_ID -> MessageHeaderDecoder.ENCODED_LENGTH + TradeDecoder.clusterTimeUsEncodingOffset();
            case TerminalDecoder.TEMPLATE_ID -> MessageHeaderDecoder.ENCODED_LENGTH + TerminalDecoder.clusterTimeUsEncodingOffset();
            case CommandOutcomeDecoder.TEMPLATE_ID ->
                    MessageHeaderDecoder.ENCODED_LENGTH + CommandOutcomeDecoder.clusterTimeUsEncodingOffset();
            default -> -1;
        };
    }

    static long clusterTimeUs(final byte[] f) {
        return new UnsafeBuffer(f).getLong(clusterTimeOffset(f), ByteOrder.LITTLE_ENDIAN);
    }

    /** Cluster time -> canonical time over every record of a scenario's members (see the class comment). */
    static Map<Long, Long> canonicalTimes(final MeClusterHarness h) {
        final TreeSet<Long> times = new TreeSet<>();
        for (final MeClusterHarness.Member m : h.members) {
            synchronized (m.frames) {
                for (final byte[] f : m.frames) {
                    if (clusterTimeOffset(f) >= 0) {
                        times.add(clusterTimeUs(f));
                    }
                }
            }
        }
        final Map<Long, Long> out = new TreeMap<>();
        long k = 0;
        for (final long t : times) {
            out.put(t, CANONICAL_TIME_BASE_US + k++ * CANONICAL_TIME_STEP_US);
        }
        return out;
    }

    static byte[] canonicalTime(final byte[] f, final Map<Long, Long> canonicalTime) {
        final int at = clusterTimeOffset(f);
        if (at < 0) {
            return f;
        }
        final byte[] copy = f.clone();
        new UnsafeBuffer(copy).putLong(at, canonicalTime.get(clusterTimeUs(f)), ByteOrder.LITTLE_ENDIAN);
        return copy;
    }

    private static void frame(final ByteArrayOutputStream out, final byte[] f) {
        out.write(2);
        out.write(f.length & 0xFF);
        out.write((f.length >>> 8) & 0xFF);
        out.writeBytes(f);
    }

    private static void i64(final ByteArrayOutputStream out, final long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) (v >>> (8 * i)) & 0xFF);
        }
    }

    /** The structural MANIFEST of one scenario, computed from the captured streams (the test recomputes it). */
    static String manifest(final String name, final List<List<List<byte[]>>> members, final List<String> notes) {
        final StringBuilder sb = new StringBuilder();
        sb.append("scenario=").append(name).append('\n');
        sb.append("me_journal_schema=4 version=").append(ME_JOURNAL_SCHEMA_VERSION).append('\n');
        sb.append("cluster_time_rule=the k-th distinct cluster time of the scenario (ascending, all members and epochs) is ")
                .append(CANONICAL_TIME_BASE_US).append(" + k * ").append(CANONICAL_TIME_STEP_US)
                .append(" epoch microseconds; log positions as the ME wrote them\n");
        sb.append("leader_rule=member 0 appointed leader; the darkened or restarted follower is member 1\n");
        sb.append("timer_rule=market data flush period ").append(FLUSH_INTERVAL_MS)
                .append(" ms: no TimerEvent in the captured log\n");
        sb.append("boundary_rule=RECORDING at every member start, STOP at every member close (MeClusterHarness drains rings,"
                + " not archives)\n");
        sb.append(structure(members));
        for (final String n : notes) {
            sb.append("note=").append(n).append('\n');
        }
        return sb.toString();
    }

    /**
     * The claims a reader can check: per member the recordings with their seq ranges and epochs, the template counts, the
     * seqs of the scenario's journal (per epoch) the member lacks, the non-schema-4 frames (expected refusals).
     */
    static String structure(final List<List<List<byte[]>>> members) {
        final StringBuilder sb = new StringBuilder();
        final TreeMap<Long, TreeSet<Long>> union = new TreeMap<>();
        final TreeSet<Long> epochs = new TreeSet<>();
        for (final List<List<byte[]>> m : members) {
            for (final List<byte[]> rec : m) {
                for (final byte[] f : rec) {
                    if (schema(f) == 4) {
                        union.computeIfAbsent(epoch(f), k -> new TreeSet<>()).add(seq(f));
                        epochs.add(epoch(f));
                    }
                }
            }
        }
        sb.append("epochs=");
        boolean first = true;
        for (final long e : epochs) {
            sb.append(first ? "" : ",").append(String.format("0x%016x", e));
            first = false;
        }
        sb.append('\n');
        for (final Map.Entry<Long, TreeSet<Long>> e : union.entrySet()) {
            sb.append(String.format("epoch_0x%016x_seqs=%d-%d", e.getKey(), e.getValue().first(), e.getValue().last()))
                    .append('\n');
        }
        for (int k = 0; k < members.size(); k++) {
            final List<List<byte[]>> m = members.get(k);
            sb.append("member").append(k).append(".recordings=").append(m.size()).append('\n');
            final int[] templates = new int[6];
            final TreeMap<Long, TreeSet<Long>> have = new TreeMap<>();
            int index = 0;
            for (int r = 0; r < m.size(); r++) {
                final List<byte[]> rec = m.get(r);
                long lo = Long.MAX_VALUE;
                long hi = Long.MIN_VALUE;
                final TreeSet<Long> recEpochs = new TreeSet<>();
                for (final byte[] f : rec) {
                    if (schema(f) != 4) {
                        sb.append("member").append(k).append(".refused=").append(index).append(" SCHEMA schemaId ")
                                .append(schema(f)).append('\n');
                    } else {
                        final int t = template(f);
                        if (t >= 1 && t <= 5) {
                            templates[t]++;
                        }
                        lo = Math.min(lo, seq(f));
                        hi = Math.max(hi, seq(f));
                        recEpochs.add(epoch(f));
                        have.computeIfAbsent(epoch(f), x -> new TreeSet<>()).add(seq(f));
                    }
                    index++;
                }
                sb.append("member").append(k).append(".recording").append(r).append('=').append(rec.size()).append(" frames");
                if (lo <= hi) {
                    sb.append(" seqs ").append(lo).append('-').append(hi);
                }
                for (final long e : recEpochs) {
                    sb.append(String.format(" epoch 0x%016x", e));
                }
                sb.append('\n');
            }
            sb.append("member").append(k).append(".templates=");
            for (int t = 1; t <= 5; t++) {
                sb.append(t).append(':').append(templates[t]).append(t < 5 ? "," : "\n");
            }
            for (final Map.Entry<Long, TreeSet<Long>> e : union.entrySet()) {
                final TreeSet<Long> missing = new TreeSet<>(e.getValue());
                missing.removeAll(have.getOrDefault(e.getKey(), new TreeSet<>()));
                if (!missing.isEmpty()) {
                    sb.append("member").append(k).append(String.format(".missing_0x%016x=", e.getKey()))
                            .append(ranges(missing)).append('\n');
                }
            }
        }
        return sb.toString();
    }

    static String ranges(final TreeSet<Long> s) {
        final StringBuilder sb = new StringBuilder();
        Long start = null;
        Long prev = null;
        for (final long v : s) {
            if (start == null) {
                start = v;
            } else if (v != prev + 1) {
                sb.append(sb.length() > 0 ? "," : "").append(start).append('-').append(prev);
                start = v;
            }
            prev = v;
        }
        if (start != null) {
            sb.append(sb.length() > 0 ? "," : "").append(start).append('-').append(prev);
        }
        return sb.toString();
    }

    static int schema(final byte[] f) {
        return f.length >= 8 ? (f[4] & 0xFF) | (f[5] & 0xFF) << 8 : -1;
    }

    static int template(final byte[] f) {
        return (f[2] & 0xFF) | (f[3] & 0xFF) << 8;
    }

    static long seq(final byte[] f) {
        return new UnsafeBuffer(f).getLong(8, ByteOrder.LITTLE_ENDIAN);
    }

    static long epoch(final byte[] f) {
        return new UnsafeBuffer(f).getLong(16, ByteOrder.LITTLE_ENDIAN);
    }

    /** Parses an FJC file into recordings of frames (RECORDING .. STOP). */
    static List<List<byte[]>> parseFjc(final byte[] file) {
        if (file.length < 4 || file[0] != 0x46 || file[1] != 0x4A || file[2] != 0x43 || file[3] != 0x31) {
            throw new IllegalArgumentException("FJC1: bad magic");
        }
        final List<List<byte[]>> out = new ArrayList<>();
        List<byte[]> cur = null;
        int p = 4;
        while (p < file.length) {
            final int type = file[p++] & 0xFF;
            switch (type) {
                case 1 -> {
                    if (cur != null) {
                        throw new IllegalArgumentException("FJC1: RECORDING inside an open recording");
                    }
                    p += 8;
                    cur = new ArrayList<>();
                }
                case 2 -> {
                    final int len = (file[p] & 0xFF) | (file[p + 1] & 0xFF) << 8;
                    p += 2;
                    cur.add(java.util.Arrays.copyOfRange(file, p, p + len));
                    p += len;
                }
                case 3 -> {
                    out.add(cur);
                    cur = null;
                }
                default -> throw new IllegalArgumentException("FJC1: type " + type);
            }
        }
        if (cur != null) {
            throw new IllegalArgumentException("FJC1: unterminated recording");
        }
        return out;
    }

    static String sha256(final byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /**
     * Captures {@code scenarios} into {@code out} (one directory per scenario), then rewrites the root SHA256SUMS over
     * every scenario file present. Several JVMs may each capture a subset (the dev box's 2 GB test heap holds about ten
     * three-member clusters); the SUMS is complete once every scenario is there.
     */
    static void capture(final Path out, final List<String> scenarios) throws Exception {
        int port = Integer.getInteger("me.e1.capture.portBase", 27_000);
        for (final String name : SCENARIOS) {
            port += 300;
            if (!scenarios.contains(name)) {
                continue;
            }
            final List<String> notes;
            final List<byte[]> fjcs = new ArrayList<>();
            System.out.println("[E1] capturing " + name);
            try (Run r = new Run(port, name)) {
                try {
                    drive(name, r);
                } finally {
                    notes = r.notes;
                }
                r.close(); // stops every member (the STOP markers); idempotent with try-with-resources
                final Map<Long, Long> canonicalTime = canonicalTimes(r.h);
                for (int k = 0; k < MeClusterHarness.MEMBERS; k++) {
                    fjcs.add(fjc(r.h.members[k], r.logs[k], canonicalTime));
                }
            }
            final List<List<List<byte[]>>> members = new ArrayList<>();
            for (int k = 0; k < fjcs.size(); k++) {
                final Path p = out.resolve(name + "/member" + k + ".fjc");
                Files.createDirectories(p.getParent());
                Files.write(p, fjcs.get(k));
                members.add(parseFjc(fjcs.get(k)));
            }
            Files.write(out.resolve(name + "/MANIFEST"), manifest(name, members, notes).getBytes(StandardCharsets.US_ASCII));
        }
        final StringBuilder sums = new StringBuilder();
        final TreeMap<String, byte[]> files = new TreeMap<>();
        for (final String name : SCENARIOS) {
            for (final String f : List.of("MANIFEST", "member0.fjc", "member1.fjc", "member2.fjc")) {
                final Path p = out.resolve(name + "/" + f);
                if (Files.isRegularFile(p)) {
                    files.put(name + "/" + f, Files.readAllBytes(p));
                }
            }
        }
        for (final Map.Entry<String, byte[]> e : files.entrySet()) {
            sums.append(sha256(e.getValue())).append("  ").append(e.getKey()).append('\n');
        }
        Files.writeString(out.resolve("SHA256SUMS"), sums.toString(), StandardCharsets.US_ASCII);
        System.out.println("[E1] SHA256SUMS " + sha256(sums.toString().getBytes(StandardCharsets.US_ASCII)) + " over "
                + files.size() + " files");
    }

    private MeJournalCorpusCapture() {
    }
}

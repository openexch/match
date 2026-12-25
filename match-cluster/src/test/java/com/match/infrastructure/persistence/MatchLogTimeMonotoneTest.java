// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.journal.SettlementJournal;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.match.infrastructure.mejournal.generated.MessageHeaderDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import com.match.infrastructure.mejournal.generated.TradeDecoder;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.Header;
import io.aeron.protocol.DataHeaderFlyweight;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.durableCreate;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The matching engine's log time never goes backwards. After a failover the new leader's wall clock may be behind
 * the last time the old leader stamped, and an NTP step can move a leader backwards; the engine applies
 * {@code logTime = max(logTime, timestamp)} to every entry and hands only that value on (engine calls, the ME
 * journal, the egress entries). The value rides the snapshot, so a member restored from an image clamps exactly as
 * a member that replayed the whole log; this test restores twice in one run.
 *
 * <p>"Clamped" means the published value equals {@code max(previous, raw)}, asserted on the ME journal bytes: the
 * restored members' records are compared byte for byte with the replayed member's.</p>
 */
public class MatchLogTimeMonotoneTest {

    /** 2023-11-14T22:13:20Z in epoch microseconds, the configured cluster time unit. */
    private static final long T0 = 1_700_000_000_000_000L;
    private static final int BID = 0, ASK = 1;
    private static final int POSITION_BITS_TO_SHIFT = 16;
    /** The genesis wire ceiling: this build's order-schema version, the version its frames carry. */
    private static final int CEILING = com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION;

    /** One member: the production service on a stub cluster, a journal, entries applied through onSessionMessage. */
    static final class Member implements AutoCloseable {
        final MeStubCluster cluster = new MeStubCluster();
        final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
        final SettlementJournal journal = new SettlementJournal(1 << 20);
        final List<byte[]> frames = new ArrayList<>();
        int termOffset; // the log position of the next entry, as Aeron's header carries it

        Member(final boolean clamp) {
            svc.service.logTimeClamp = clamp;
            svc.service.setSettlementJournal(journal);
            cluster.role = Cluster.Role.FOLLOWER;
        }

        /** The onStart a member runs (after the container restored its image, when it has one). */
        Member start() {
            svc.service.onStart(cluster, null);
            svc.service.onRoleChange(cluster.role);
            return this;
        }

        Member restoredFrom(final byte[] image) {
            svc.restore(image);
            assertEquals("restore refused", 0, svc.failFast.get());
            return start();
        }

        void term(final long term, final long timestamp) {
            svc.service.onNewLeadershipTermEvent(term, cluster.nextPosition(), timestamp, 0, 0, 7,
                    TimeUnit.MICROSECONDS, 0);
        }

        void apply(final ClusterSessionClass c, final long timestamp, final byte[] frame) {
            svc.service.onSessionMessage(TestAuth.session(1, c), timestamp, new UnsafeBuffer(frame), 0, frame.length,
                    header(termOffset, 128));
            termOffset += 128;
            assertEquals("the entry was applied without a fault", 0, svc.failFast.get());
            journal.ringBuffer().read((t, b, i, n) -> {
                final byte[] v = new byte[n];
                b.getBytes(i, v);
                frames.add(v);
            }, Integer.MAX_VALUE);
        }

        byte[] snapshot() {
            final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
            final int len = SnapshotCodec.serialize(svc.engine(), java.util.concurrent.TimeUnit.MICROSECONDS, buf);
            return Arrays.copyOf(buf.byteArray(), len);
        }

        @Override
        public void close() {
            svc.service.onTerminate(cluster);
        }
    }

    /** The genesis config, a resting ask and a crossing bid at T0 + 500 (trade 1). */
    private static Member beforeTheFailover(final boolean clamp) {
        final Member m = new Member(clamp).start();
        m.term(1, T0);
        m.apply(ClusterSessionClass.ADMIN, T0 + 100, engineConfig(1, 2, G, CEILING, 64));
        m.apply(ClusterSessionClass.FORWARDER, T0 + 200, durableCreate(1, 100, 1, ASK, 60_000, 3));
        m.apply(ClusterSessionClass.FORWARDER, T0 + 500, durableCreate(2, 101, 2, BID, 60_000, 1));
        return m;
    }

    /** A new leader whose clock is behind the last stamp (T0 + 500) stamps the next crossing bid at {@code raw}. */
    private static void afterTheFailover(final Member m, final long attempt, final long raw) {
        m.term(2 + attempt, T0 + 300);
        m.apply(ClusterSessionClass.FORWARDER, raw, durableCreate(attempt, 100 + attempt, attempt, BID, 60_000, 1));
    }

    @Test
    public void journalTimesNeverDecreaseAcrossAFailoverBehind() {
        try (Member m = beforeTheFailover(true)) {
            afterTheFailover(m, 3, T0 + 400);
            final List<Long> trades = times(m.frames, TradeDecoder.TEMPLATE_ID);
            assertEquals("two trades journaled", 2, trades.size());
            assertNonDecreasing(m.frames);
            assertEquals("the second trade carries max(previous, raw)", T0 + 500, (long) trades.get(1));
        }
    }

    @Test
    public void aRestoredMemberClampsLikeAReplayedOneTwice() {
        final List<byte[]> replayed;
        try (Member m = beforeTheFailover(true)) {
            final byte[] image = m.snapshot();
            final int atSnapshot = m.frames.size();
            final int positionAtSnapshot = m.termOffset;
            afterTheFailover(m, 3, T0 + 400);
            afterTheFailover(m, 4, T0 + 450);
            replayed = new ArrayList<>(m.frames.subList(atSnapshot, m.frames.size()));

            try (Member once = new Member(true).restoredFrom(image)) {
                once.termOffset = positionAtSnapshot; // the log goes on from the image's position
                afterTheFailover(once, 3, T0 + 400);
                final byte[] second = once.snapshot();
                try (Member twice = new Member(true).restoredFrom(second)) {
                    twice.termOffset = once.termOffset;
                    afterTheFailover(twice, 4, T0 + 450);
                    final List<byte[]> restored = new ArrayList<>(once.frames);
                    restored.addAll(twice.frames);
                    assertEquals("the restored members journal the replayed member's records (" + render(replayed)
                            + ")", render(replayed), render(restored));
                    BehaviourTwoLog.assertFramesEqual("the restored members journal the replayed member's bytes",
                            replayed, restored);
                    final List<Long> trades = times(restored, TradeDecoder.TEMPLATE_ID);
                    assertEquals(List.of(T0 + 500, T0 + 500), trades);
                }
            }
        }
    }

    /**
     * The four entries that carry no command advance the log time too: a term event, a timer, a session open and a
     * session close, each stamped above the current maximum, raise it to their own time, and a command stamped
     * behind the last of them journals that time. Each step is asserted on its own, so a path that hands the raw
     * timestamp on, or skips the clamp, fails by name.
     */
    @Test
    public void termTimerSessionOpenAndCloseEachAdvanceTheLogTime() {
        try (Member m = beforeTheFailover(true)) {
            assertAdvances(m, "term event", T0 + 1_000, () -> m.term(5, T0 + 1_000));
            assertAdvances(m, "timer", T0 + 1_100, () -> m.svc.service.onTimerEvent(1L, T0 + 1_100));
            final io.aeron.cluster.service.ClientSession session = TestAuth.session(9, ClusterSessionClass.FORWARDER);
            assertAdvances(m, "session open", T0 + 1_200, () -> m.svc.service.onSessionOpen(session, T0 + 1_200));
            assertAdvances(m, "session close", T0 + 1_300, () -> m.svc.service.onSessionClose(session, T0 + 1_300,
                    io.aeron.cluster.codecs.CloseReason.CLIENT_ACTION));
            // a command stamped behind the session close journals the session close's time
            m.apply(ClusterSessionClass.FORWARDER, T0 + 1_250, durableCreate(3, 103, 3, BID, 60_000, 1));
            assertEquals(List.of(T0 + 500, T0 + 1_300), times(m.frames, TradeDecoder.TEMPLATE_ID));
            assertNonDecreasing(m.frames);
        }
    }

    private static void assertAdvances(final Member m, final String entry, final long timestamp, final Runnable apply) {
        final long before = m.svc.engine().logTime();
        assertTrue(entry + " is stamped above the current log time " + before, timestamp > before);
        apply.run();
        assertEquals("the " + entry + " did not fault", 0, m.svc.failFast.get());
        assertEquals("the " + entry + " advanced the log time to its own timestamp", timestamp,
                m.svc.engine().logTime());
    }

    /**
     * {@code match_log_time_clamped_total} counts the clamped entries and {@code match_log_time_clamp_lag} shows how far
     * behind the last entry's raw time was, on /metrics: a new leader whose clock is behind the old one is visible
     * to an alert, and the gauge returns to 0 once its stamps pass the log time.
     */
    @Test
    public void theClampIsExportedOnMetrics() throws Exception {
        try (Member m = beforeTheFailover(true)) {
            final com.match.infrastructure.metrics.NodeMetricsServer server =
                    new com.match.infrastructure.metrics.NodeMetricsServer(nodeMetrics(m));
            final String before = server.render();
            assertTrue(before, before.contains("# TYPE match_log_time_clamped_total counter\n"));
            assertTrue(before, before.contains("# TYPE match_log_time_clamp_lag gauge\n"));
            assertEquals("no entry was clamped before the failover", "0", series(before, "match_log_time_clamped_total"));
            assertEquals("0", series(before, "match_log_time_clamp_lag"));

            afterTheFailover(m, 3, T0 + 400); // the term event at T0 + 300 and the bid at T0 + 400, log time T0 + 500
            final String behind = server.render();
            assertEquals("the term event and the bid were clamped", "2", series(behind, "match_log_time_clamped_total"));
            assertEquals("the last entry was 100 us behind the log time", "100", series(behind, "match_log_time_clamp_lag"));

            m.apply(ClusterSessionClass.FORWARDER, T0 + 900, durableCreate(4, 104, 4, BID, 60_000, 1));
            final String caughtUp = server.render();
            assertEquals("2", series(caughtUp, "match_log_time_clamped_total"));
            assertEquals("the lag returns to 0 once the stamps pass the log time", "0",
                    series(caughtUp, "match_log_time_clamp_lag"));
        }
    }

    private static com.match.infrastructure.metrics.NodeMetrics nodeMetrics(final Member m) throws Exception {
        final java.lang.reflect.Field f = AppClusteredService.class.getDeclaredField("nodeMetrics");
        f.setAccessible(true);
        return (com.match.infrastructure.metrics.NodeMetrics) f.get(m.svc.service);
    }

    private static String series(final String body, final String name) {
        for (final String line : body.split("\n")) {
            if (line.startsWith(name + " ")) {
                return line.substring(name.length() + 1);
            }
        }
        throw new AssertionError("no " + name + " series in:\n" + body);
    }

    @Test
    public void forwardTimeIsPassedThrough() {
        try (Member m = beforeTheFailover(true)) {
            afterTheFailover(m, 3, T0 + 900);
            assertEquals(List.of(T0 + 500, T0 + 900), times(m.frames, TradeDecoder.TEMPLATE_ID));
        }
    }

    /** Control: with the clamp switched off the same log journals a decreasing trade time, and the check names it. */
    @Test
    public void controlWithoutTheClampTheTradeTimeDecreases() {
        try (Member m = beforeTheFailover(false)) {
            afterTheFailover(m, 3, T0 + 400);
            final AssertionError e = assertThrows(AssertionError.class, () -> assertNonDecreasing(m.frames));
            assertTrue(e.getMessage(), e.getMessage().contains("trade time decreased 1700000000000500 → 1700000000000400"));
        }
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private static void assertNonDecreasing(final List<byte[]> frames) {
        long previous = Long.MIN_VALUE;
        String previousKind = "";
        for (final byte[] f : frames) {
            final long t = time(f);
            if (t == Long.MIN_VALUE) {
                continue;
            }
            final String kind = kind(f);
            if (t < previous) {
                throw new AssertionError(kind + " time decreased " + previous + " → " + t + " (previous record: "
                        + previousKind + ")");
            }
            previous = t;
            previousKind = kind;
        }
    }

    private static List<String> render(final List<byte[]> frames) {
        final List<String> out = new ArrayList<>();
        for (final byte[] f : frames) {
            out.add(kind(f) + "@" + time(f));
        }
        return out;
    }

    private static List<Long> times(final List<byte[]> frames, final int template) {
        final List<Long> out = new ArrayList<>();
        for (final byte[] f : frames) {
            if (template(f) == template) {
                out.add(time(f));
            }
        }
        return out;
    }

    private static int template(final byte[] f) {
        return new MessageHeaderDecoder().wrap(new UnsafeBuffer(f), 0).templateId();
    }

    private static String kind(final byte[] f) {
        return switch (template(f)) {
            case TradeDecoder.TEMPLATE_ID -> "trade";
            case TerminalDecoder.TEMPLATE_ID -> "terminal";
            case CommandOutcomeDecoder.TEMPLATE_ID -> "outcome";
            default -> "template " + template(f);
        };
    }

    /** The cluster time a journal record carries; Long.MIN_VALUE for a record without one. */
    private static long time(final byte[] f) {
        final UnsafeBuffer b = new UnsafeBuffer(f);
        final MessageHeaderDecoder h = new MessageHeaderDecoder();
        return switch (template(f)) {
            case TradeDecoder.TEMPLATE_ID -> new TradeDecoder().wrapAndApplyHeader(b, 0, h).clusterTimeUs();
            case TerminalDecoder.TEMPLATE_ID -> new TerminalDecoder().wrapAndApplyHeader(b, 0, h).clusterTimeUs();
            case CommandOutcomeDecoder.TEMPLATE_ID -> new CommandOutcomeDecoder().wrapAndApplyHeader(b, 0, h).clusterTimeUs();
            default -> Long.MIN_VALUE;
        };
    }

    /** A data frame header whose {@link Header#position()} is the end of a frame of that length. */
    private static Header header(final int termOffset, final int frameLength) {
        final Header header = new Header(0, POSITION_BITS_TO_SHIFT);
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[DataHeaderFlyweight.HEADER_LENGTH]);
        buffer.putInt(DataHeaderFlyweight.FRAME_LENGTH_FIELD_OFFSET, frameLength);
        buffer.putInt(DataHeaderFlyweight.TERM_OFFSET_FIELD_OFFSET, termOffset);
        buffer.putInt(DataHeaderFlyweight.TERM_ID_FIELD_OFFSET, 0);
        header.buffer(buffer);
        header.offset(0);
        return header;
    }
}

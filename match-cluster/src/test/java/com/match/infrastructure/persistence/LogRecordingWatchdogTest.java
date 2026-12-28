// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.AeronCounters;
import io.aeron.archive.status.RecordingPos;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The rule on a member whose archive records nothing, and everything that must not end a member. */
public class LogRecordingWatchdogTest {

    private static final int LOG_STREAM = 100;
    private static final long ARCHIVE = 77;

    private final CountersManager counters = new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(256 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)));
    private final List<String> exits = new ArrayList<>();
    private final LogRecordingWatchdog watchdog = new LogRecordingWatchdog(
            new LogRecordingWatchdog.DriverCounters(counters, LOG_STREAM, ARCHIVE), () -> this.commit, 0, exits::add, () -> { });
    private long nowMs;
    private long commit = -1;

    private int position(final int type, final int sessionId, final int streamId) {
        final UnsafeBuffer key = new UnsafeBuffer(new byte[32]);
        key.putInt(8, sessionId);
        key.putInt(12, streamId);
        return counters.allocate(type, key, 0, 32, key, 0, 0);
    }

    private int recording(final int sessionId, final long archiveId) {
        final UnsafeBuffer key = new UnsafeBuffer(new byte[64]);
        key.putLong(0, 5); // recording id, session id, source identity, archive id
        key.putInt(8, sessionId);
        final int identity = key.putStringAscii(12, "aeron:ipc");
        key.putLong(12 + identity, archiveId);
        return counters.allocate(RecordingPos.RECORDING_POSITION_TYPE_ID, key, 0, 12 + identity + 8, key, 0, 0);
    }

    /** One look a second, as the thread does; false when the watchdog tripped. */
    private boolean seconds(final int n, final Runnable each) {
        for (int i = 0; i < n; i++) {
            each.run();
            nowMs += 1_000;
            if (watchdog.poll(TimeUnit.MILLISECONDS.toNanos(nowMs))) {
                return false;
            }
        }
        return true;
    }

    private void tripsAfterTheLimit() {
        assertTrue("not before the limit", seconds(29, () -> { }));
        assertFalse("at the limit", seconds(3, () -> { }));
        assertEquals("one exit: " + exits, 1, exits.size());
        assertTrue(exits.get(0), exits.get(0).startsWith("CLUSTER LOG RECORDING STUCK"));
    }

    @Test
    public void aLeaderWithUnrecordedLogAndNoProgressEnds() {
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        final int rec = recording(9, ARCHIVE);
        counters.setCounterValue(rec, 640);
        counters.setCounterValue(pub, 1_280);
        tripsAfterTheLimit();
    }

    @Test
    public void aFollowerWithUnrecordedLogAndNoProgressEnds() {
        final int received = position(AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 9, LOG_STREAM);
        recording(9, ARCHIVE);
        counters.setCounterValue(received, 64);
        tripsAfterTheLimit();
    }

    private void stalledFor(final int seconds) {
        final String text = watchdog.metrics();
        assertTrue(text, text.endsWith("\n" + LogRecordingWatchdog.STALLED_SERIES + " " + seconds + ".000\n"));
    }

    /** The present waiting time from the first second on, and 0 again as soon as the archive records. */
    @Test
    public void theMetricNamesThePresentTimeWithoutRecording() {
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        stalledFor(0);
        final int rec = recording(9, ARCHIVE);
        assertTrue("nothing waits", seconds(10, () -> { }));
        stalledFor(0);
        counters.setCounterValue(pub, 1_280);
        assertTrue(seconds(5, () -> { }));
        stalledFor(5);
        assertTrue(seconds(1, () -> counters.setCounterValue(rec, 64)));
        stalledFor(0);
        assertTrue(seconds(7, () -> { }));
        stalledFor(7);
        assertTrue(seconds(1, () -> counters.setCounterValue(rec, 1_280)));
        stalledFor(0);
        assertEquals(List.of(), exits);
    }

    @Test
    public void anIdleClusterNeverEndsAMember() {
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        final int rec = recording(9, ARCHIVE);
        counters.setCounterValue(pub, 4_096);
        counters.setCounterValue(rec, 4_096);
        assertTrue("equal positions, a day long", seconds(86_400, () -> { }));
        counters.setCounterValue(pub, 4_160); // the first record after the idle day has the whole limit
        assertTrue(seconds(29, () -> { }));
        counters.setCounterValue(rec, 4_160);
        assertTrue(seconds(100, () -> { }));
        assertEquals(List.of(), exits);
    }

    /** Far behind for an hour, one frame every 20 s: a slow disk, or a member that catches up. */
    @Test
    public void aMemberThatIsBehindAndStillRecordsNeverEnds() {
        final int received = position(AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 9, LOG_STREAM);
        final int rec = recording(9, ARCHIVE);
        counters.setCounterValue(received, 1L << 30);
        for (int i = 1; i <= 180; i++) {
            counters.setCounterValue(rec, 64L * i);
            assertTrue("still recording", seconds(20, () -> { }));
        }
        assertEquals(List.of(), exits);
    }

    @Test
    public void aMemberWithoutARecordingOfTheLogIsNotJudged() {
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        counters.setCounterValue(pub, 1_280);
        assertTrue("no recording", seconds(100, () -> { }));
        recording(9, ARCHIVE + 1);
        assertTrue("another archive's recording", seconds(100, () -> { }));
        final int journal = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 10, LOG_STREAM + 1);
        counters.setCounterValue(journal, 1_280);
        recording(10, ARCHIVE);
        assertTrue("another stream", seconds(100, () -> { }));
        assertEquals(List.of(), exits);
    }

    /** A follower's log and its recording, level with the leader; returns both counters. */
    private int[] levelFollower(final int sessionId) {
        final int[] ids = {position(AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, sessionId, LOG_STREAM),
            recording(sessionId, ARCHIVE)};
        counters.setCounterValue(ids[0], 640);
        counters.setCounterValue(ids[1], 640);
        commit = 640;
        assertTrue(seconds(2, () -> { }));
        return ids;
    }

    private void tripsAfter(final int limit) {
        assertTrue("not before " + limit, seconds(limit - 1, () -> { }));
        assertFalse("at " + limit, seconds(3, () -> { }));
        assertEquals("one exit: " + exits, 1, exits.size());
    }

    @Test
    public void aFollowerTheOthersCommitWithoutHasTheShortLimit() {
        final int[] ids = levelFollower(9);
        counters.setCounterValue(ids[0], 1_280);
        commit = 1_280;
        tripsAfter(10);
        assertTrue(exits.get(0), exits.get(0).contains("committed 1280 without this follower"));
    }

    /** Nothing beyond its own record is committed: the others stand still with or without it. */
    @Test
    public void aFollowerTheQuorumNeedsHasTheLongLimit() {
        final int[] ids = levelFollower(9);
        counters.setCounterValue(ids[0], 1_280);
        tripsAfter(30);
    }

    /** 17 s was measured once for an honest pause: no leader ends for it, nor a follower the quorum needs. */
    @Test
    public void aPauseThatEndsBeforeTheLimitEndsNobody() {
        final int[] ids = levelFollower(9);
        counters.setCounterValue(ids[0], 1_280);
        assertTrue(seconds(17, () -> { }));
        assertTrue(seconds(1, () -> counters.setCounterValue(ids[1], 1_280)));
        counters.setCounterValue(ids[0], 1_920);
        commit = 1_920;
        assertTrue(seconds(9, () -> { }));
        assertTrue(seconds(1, () -> counters.setCounterValue(ids[1], 1_920)));
        assertTrue(seconds(60, () -> { }));
        assertEquals(List.of(), exits);
    }

    /** A restarted member far behind: one write of up to 29 s after the other, always behind the commit. */
    @Test
    public void aSlowCatchUpIsNotStartedOver() {
        final int received = position(AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 9, LOG_STREAM);
        final int rec = recording(9, ARCHIVE);
        counters.setCounterValue(received, 1L << 30);
        commit = 1L << 30;
        for (int i = 1; i <= 100; i++) {
            counters.setCounterValue(rec, 64L * i);
            assertTrue("write " + i, seconds(29, () -> { }));
        }
        counters.setCounterValue(rec, 1L << 30); // level now: from here on it has the short limit
        assertTrue(seconds(2, () -> { }));
        counters.setCounterValue(received, 2L << 30);
        commit = 2L << 30;
        tripsAfter(10);
    }

    /** A moving recorder is never stuck, on a level follower under load either. */
    @Test
    public void aFollowerWhoseRecorderMovesNeverEnds() {
        final int[] ids = levelFollower(9);
        counters.setCounterValue(ids[0], 1L << 30);
        commit = 1L << 30;
        for (int i = 1; i <= 100; i++) {
            counters.setCounterValue(ids[1], 640 + 64L * i);
            assertTrue("write " + i, seconds(9, () -> { }));
        }
        assertEquals(List.of(), exits);
    }

    @Test
    public void aStuckFollowerThatIsElectedHasTheLeadersLimitFromThenOn() {
        final int[] ids = levelFollower(9);
        counters.setCounterValue(ids[0], 1_280);
        commit = 1_280;
        assertTrue(seconds(9, () -> { }));
        commit = -1; // an election: no leader is known, and that alone ends nobody
        assertTrue(seconds(5, () -> { }));
        counters.free(ids[0]);
        counters.free(ids[1]);
        assertTrue("no log is recorded", seconds(60, () -> { }));
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 11, LOG_STREAM);
        recording(11, ARCHIVE);
        counters.setCounterValue(pub, 64);
        commit = 1_280; // what it knew as a follower does not count for a leader
        tripsAfterTheLimit();
    }

    @Test
    public void aStuckLeaderThatLosesTheLeadHasTheFollowersLimitFromThenOn() {
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        final int rec = recording(9, ARCHIVE);
        assertTrue(seconds(2, () -> { }));
        counters.setCounterValue(pub, 64);
        assertTrue(seconds(25, () -> { }));
        counters.free(pub);
        counters.free(rec);
        final int received = position(AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 11, LOG_STREAM);
        recording(11, ARCHIVE);
        counters.setCounterValue(received, 64);
        commit = 64;
        tripsAfter(10);
    }

    /** A new term's publication starts its own clock. */
    @Test
    public void anotherLogSessionStartsTheLimitAgain() {
        final int[] ids = {position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM), recording(9, ARCHIVE)};
        counters.setCounterValue(ids[0], 64);
        assertTrue(seconds(20, () -> { }));
        counters.free(ids[0]);
        counters.free(ids[1]);
        final int next = position(AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, 11, LOG_STREAM);
        recording(11, ARCHIVE);
        counters.setCounterValue(next, 64);
        assertTrue(seconds(20, () -> { }));
        assertEquals(List.of(), exits);
    }

    @Test
    public void aSuspendedProcessIsNotAStuckArchive() {
        final int pub = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        recording(9, ARCHIVE);
        counters.setCounterValue(pub, 64);
        assertTrue(seconds(2, () -> { }));
        nowMs += TimeUnit.HOURS.toMillis(1);
        assertTrue("an hour nobody saw", seconds(10, () -> { }));
        assertEquals(List.of(), exits);
    }

    /** A leader that replays its log to a member that catches up: a second publication, same session and stream. */
    private void aStuckLeaderThatServesAReplay(final boolean replayFirst) {
        final int first = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        final int second = position(AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, 9, LOG_STREAM);
        final int rec = recording(9, ARCHIVE);
        counters.setCounterValue(rec, 640);
        counters.setCounterValue(replayFirst ? first : second, 320);
        counters.setCounterValue(replayFirst ? second : first, 1_280);
        tripsAfterTheLimit();
    }

    @Test
    public void aStuckLeaderThatServesAReplayEndsWhenTheReplaysCounterComesFirst() {
        aStuckLeaderThatServesAReplay(true);
    }

    @Test
    public void aStuckLeaderThatServesAReplayEndsWhenTheReplaysCounterComesLast() {
        aStuckLeaderThatServesAReplay(false);
    }

    /** A replay stands at most where the recording does; a follower that serves one at that position still follows. */
    @Test
    public void aFollowerThatServesAReplayIsStillAFollower() {
        for (final boolean replayFirst : new boolean[] {true, false}) {
            final LogRecordingWatchdog.DriverCounters log =
                    new LogRecordingWatchdog.DriverCounters(counters, LOG_STREAM, ARCHIVE);
            final int session = replayFirst ? 9 : 10;
            final int[] types = replayFirst
                    ? new int[] {AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID}
                    : new int[] {AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID, AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID};
            final int[] ids = {position(types[0], session, LOG_STREAM), position(types[1], session, LOG_STREAM),
                    recording(session, ARCHIVE)};
            for (final int id : ids) {
                counters.setCounterValue(id, 640);
            }
            assertTrue(log.look());
            assertFalse("replay first: " + replayFirst, log.leads());
            for (final int id : ids) {
                counters.free(id);
            }
        }
    }

    /** A log whose positions the test sets, and whose look throws while {@code broken}. */
    private static final class ScriptedLog implements LogRecordingWatchdog.Log {
        boolean broken;
        long local = 1_280;
        long recorded = 640;

        @Override
        public boolean look() {
            if (broken) {
                throw new IllegalStateException("test: the counters cannot be read");
            }
            return true;
        }

        @Override
        public long identity() {
            return 1;
        }

        @Override
        public boolean leads() {
            return true;
        }

        @Override
        public long localPosition() {
            return local;
        }

        @Override
        public long recordedPosition() {
            return recorded;
        }
    }

    /** Looks that fail end no member, however long, but the metric rises; the first that works goes on as before. */
    @Test
    public void looksThatFailRaiseTheMetricAndNeverEndTheThread() {
        final ScriptedLog log = new ScriptedLog();
        final LogRecordingWatchdog dog = new LogRecordingWatchdog(log, () -> -1, 0, exits::add, () -> { });
        long ms = 0;
        log.recorded = log.local;
        assertFalse(dog.pollOrSayWhyNot(TimeUnit.MILLISECONDS.toNanos(ms += 1_000)));
        log.broken = true;
        for (int i = 1; i <= 60; i++) {
            assertFalse(dog.pollOrSayWhyNot(TimeUnit.MILLISECONDS.toNanos(ms += 1_000)));
            assertTrue(dog.metrics(), dog.metrics().endsWith(" " + i + ".000\n"));
        }
        assertEquals("no look proved a stuck archive", List.of(), exits);
        log.broken = false;
        assertFalse(dog.pollOrSayWhyNot(TimeUnit.MILLISECONDS.toNanos(ms += 1_000)));
        assertTrue(dog.metrics(), dog.metrics().endsWith(" 0.000\n"));
        log.recorded = 640;
        int seconds = 0;
        while (!dog.pollOrSayWhyNot(TimeUnit.MILLISECONDS.toNanos(ms += 1_000))) {
            assertTrue("a stuck archive is still seen", ++seconds < 40);
        }
        assertEquals(1, exits.size());
    }

    @Test
    public void anExitThatFailedIsTriedAgain() {
        final int[] calls = {0};
        final LogRecordingWatchdog dog = new LogRecordingWatchdog(new ScriptedLog(), () -> -1, 0, reason -> {
            if (++calls[0] == 1) {
                throw new IllegalStateException("test: the exit failed");
            }
            exits.add(reason);
        }, () -> { });
        long ms = 0;
        while (!dog.pollOrSayWhyNot(TimeUnit.MILLISECONDS.toNanos(ms += 1_000))) {
            assertTrue("no exit after " + ms + " ms", ms < 60_000);
        }
        assertEquals("one that failed, one that worked", 2, calls[0]);
        assertEquals(1, exits.size());
    }

    @Test
    public void aClosedWatchdogReadsNothing() {
        final int[] released = {0};
        final LogRecordingWatchdog closed = new LogRecordingWatchdog(new LogRecordingWatchdog.Log() {
            @Override
            public boolean look() {
                throw new AssertionError("read after close");
            }

            @Override
            public boolean leads() {
                return false;
            }

            @Override
            public long identity() {
                return 0;
            }

            @Override
            public long localPosition() {
                return 0;
            }

            @Override
            public long recordedPosition() {
                return 0;
            }
        }, () -> -1, 0, exits::add, () -> released[0]++);
        closed.close();
        closed.close();
        assertTrue(closed.poll(1));
        assertEquals("the mapping is released once", 1, released[0]);
    }
}

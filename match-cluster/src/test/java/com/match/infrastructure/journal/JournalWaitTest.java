// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import org.agrona.concurrent.AgentTerminationException;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The service thread's waits for a journal's writer, on a full ring and at a snapshot: what ends them, and what must not. */
public class JournalWaitTest {

    private static final int RING = 4096;
    private static final UnsafeBuffer RECORD = new UnsafeBuffer(ByteBuffer.allocateDirect(512));

    private final OneToOneRingBuffer ring = new OneToOneRingBuffer(new UnsafeBuffer(
            ByteBuffer.allocateDirect(RING + RingBufferDescriptor.TRAILER_LENGTH)));
    private final List<String> exits = new CopyOnWriteArrayList<>();

    /** Runs {@code work} as the service thread; what it threw, or null. The test fails when it does not end. */
    private static Throwable onServiceThread(final Runnable work, final Runnable meanwhile, final long timeoutMs)
            throws InterruptedException {
        final AtomicReference<Throwable> left = new AtomicReference<>();
        final Thread service = new Thread(() -> {
            try {
                work.run();
            } catch (final Throwable t) {
                left.set(t);
            }
        }, "service");
        service.setDaemon(true); // a wait without a limit must not hold the JVM
        service.start();
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (service.isAlive() && System.nanoTime() < deadline) {
            meanwhile.run();
            service.join(1);
        }
        assertFalse("the service thread still waits after " + timeoutMs + " ms", service.isAlive());
        return left.get();
    }

    @Test
    public void aStuckWriterEndsTheMember() throws Exception {
        final SettlementJournal journal = new SettlementJournal(RING, 300);
        journal.onStuck(exits::add);
        assertStuck(onServiceThread(() -> {
            for (long seq = 1; seq <= 1_000; seq++) {
                journal.appendTerminal(seq, seq, seq, 1, 1, 2, seq, seq, 0);
            }
        }, () -> { }, 5_000), "SETTLEMENT JOURNAL STUCK");
        assertEquals("one wait", 1, journal.backpressureEvents());
    }

    private void assertStuck(final Throwable left, final String text) {
        assertTrue("the service thread leaves: " + left, left instanceof AgentTerminationException);
        assertEquals("one exit: " + exits, 1, exits.size());
        assertTrue(exits.get(0), exits.get(0).startsWith(text));
    }

    /**
     * One record that needs the room of many: the writer takes one of them at a time, each well inside the limit, the
     * whole wait many times the limit.
     */
    @Test
    public void aSlowWriterThatStillDrainsNeverEndsTheMember() throws Exception {
        final long limitMs = 400;
        final JournalWait wait = new JournalWait("TEST JOURNAL", ring, limitMs, 1_000);
        wait.onStuck(exits::add);
        while (ring.write(1, RECORD, 0, 8)) {
            // full of 16-byte records
        }
        final long[] next = {System.nanoTime()};
        final long t0 = System.nanoTime();
        final Throwable left = onServiceThread(() -> wait.write(1, RECORD, 312, 7), () -> {
            if (System.nanoTime() - next[0] >= 0) {
                ring.read((type, buffer, index, length) -> { }, 1);
                next[0] = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
            }
        }, 20_000);
        final long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertNull("the ring took the record: " + left, left);
        assertEquals("no exit", List.of(), exits);
        assertTrue("one wait far past the limit: " + waitedMs + " ms", waitedMs > 3 * limitMs);
    }

    /** The clock jumps an hour inside a wait (a suspended process or machine): nobody saw a stuck writer. */
    @Test
    public void aSuspendedProcessIsNotAStuckWriter() throws Exception {
        final AtomicLong jump = new AtomicLong();
        final JournalWait wait = new JournalWait("TEST JOURNAL", ring, 2_000, 1_000,
                () -> System.nanoTime() + jump.get());
        wait.onStuck(exits::add);
        while (ring.write(1, RECORD, 0, 8)) {
            // full
        }
        final long t0 = System.nanoTime();
        final Throwable left = onServiceThread(() -> wait.write(1, RECORD, 8, 7), () -> {
            final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            if (ms > 100) {
                jump.set(TimeUnit.HOURS.toNanos(1));
            }
            if (ms > 500) {
                ring.read((type, buffer, index, length) -> { }, 1);
            }
        }, 10_000);
        assertNull("the ring took the record: " + left, left);
        assertEquals("no exit", List.of(), exits);
    }

    @Test
    public void aCloseEndsTheWaitWithoutAnExit() throws Exception {
        final SettlementJournal journal = new SettlementJournal(RING);
        journal.onStuck(exits::add);
        final Throwable left = onServiceThread(() -> {
            for (long seq = 1; seq <= 1_000; seq++) {
                journal.appendTerminal(seq, seq, seq, 1, 1, 2, seq, seq, 0);
            }
        }, () -> {
            if (journal.backpressureEvents() > 0) {
                journal.close();
            }
        }, 5_000);
        assertTrue("the service thread leaves: " + left, left instanceof AgentTerminationException);
        assertEquals("a stop is not a stuck writer", List.of(), exits);
    }

    // ------------------------------------------------------------------ the metric

    /** Rises from the first record that waits, whoever holds it, and falls as soon as the archive records. */
    @Test
    public void theMetricNamesHowLongRecordsWaitForTheArchive() {
        final AtomicLong nowNs = new AtomicLong();
        final JournalWait wait = new JournalWait("TEST JOURNAL", ring, 30_000, 1_000, nowNs::get);
        nowNs.addAndGet(TimeUnit.HOURS.toNanos(1)); // an idle hour
        wait.writerRuns();
        stalledFor(wait, 0);
        nowNs.addAndGet(TimeUnit.SECONDS.toNanos(2));
        ring.write(1, RECORD, 0, 8); // and the writer does not come: a hung connect
        nowNs.addAndGet(TimeUnit.SECONDS.toNanos(3));
        stalledFor(wait, 5); // since it was last seen idle
        ring.read((type, buffer, index, length) -> wait.offered());
        wait.writerRuns();
        stalledFor(wait, 5); // the publication has it, the archive not
        wait.recorded(false);
        stalledFor(wait, 0); // a part of it: it records
        nowNs.addAndGet(TimeUnit.SECONDS.toNanos(4));
        wait.writerRuns();
        stalledFor(wait, 4);
        wait.recorded(true);
        nowNs.addAndGet(TimeUnit.SECONDS.toNanos(60));
        stalledFor(wait, 0); // nothing waits
    }

    /** What is missing for good waits until the restart, whatever is recorded after it. */
    @Test
    public void aRecordMissingForGoodKeepsTheMetricRising() {
        final AtomicLong nowNs = new AtomicLong();
        final JournalWait wait = new JournalWait("TEST JOURNAL", ring, 30_000, 1_000, nowNs::get);
        wait.offered();
        wait.missing("test");
        for (int i = 1; i <= 20; i++) {
            nowNs.addAndGet(TimeUnit.SECONDS.toNanos(1));
            wait.writerRuns();
            wait.recorded(true);
            stalledFor(wait, i);
        }
    }

    private static void stalledFor(final JournalWait wait, final int seconds) {
        final String text = wait.metrics("test_stalled_seconds");
        assertTrue(text, text.endsWith("\ntest_stalled_seconds " + seconds + ".000\n"));
    }

    // ------------------------------------------------------------------ a snapshot

    private JournalWait snapshotWait(final long limitMs) {
        final JournalWait wait = new JournalWait("TEST JOURNAL", ring, limitMs, 1_000);
        wait.onStuck(exits::add);
        return wait;
    }

    @Test
    public void aSnapshotDoesNotWaitForAnIdleJournal() {
        final JournalWait wait = snapshotWait(300);
        wait.awaitRecorded(0);
        wait.offered();
        wait.recorded(true);
        wait.awaitRecorded(1);
        assertEquals("no exit", List.of(), exits);
    }

    /** Taken by the publication is not enough: the snapshot goes on only when the archive has recorded all of it. */
    @Test
    public void aSnapshotWaitsForRecordedNotForAccepted() throws Exception {
        final JournalWait wait = snapshotWait(5_000);
        wait.offered(); // the ring is empty, the publication holds the record
        final long t0 = System.nanoTime();
        final long[] step = {0};
        final Throwable left = onServiceThread(() -> wait.awaitRecorded(1), () -> {
            final long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            if (step[0] == 0 && ms > 200) {
                step[0] = 1;
                wait.recorded(false); // a part of it
            } else if (step[0] == 1 && ms > 400) {
                step[0] = 2;
                wait.recorded(true);
            }
        }, 10_000);
        assertNull("the snapshot goes on: " + left, left);
        assertEquals("only once all of it was recorded", 2, step[0]);
        assertEquals("no exit", List.of(), exits);
    }

    @Test
    public void aSnapshotWithARecordLeftInTheRingOrUnrecordedEndsTheMember() throws Exception {
        final JournalWait ringHeld = snapshotWait(300);
        ring.write(1, RECORD, 0, 8);
        assertStuck(onServiceThread(() -> ringHeld.awaitRecorded(1), () -> { }, 5_000), "TEST JOURNAL STUCK AT A SNAPSHOT");
        exits.clear();
        ring.read((type, buffer, index, length) -> { });
        final JournalWait archiveHeld = snapshotWait(300);
        archiveHeld.offered();
        assertStuck(onServiceThread(() -> archiveHeld.awaitRecorded(1), () -> { }, 5_000),
                "TEST JOURNAL STUCK AT A SNAPSHOT");
    }

    /** The archive records a little at a time, each step well inside the limit, the whole wait many times the limit. */
    @Test
    public void aSlowArchiveThatStillRecordsNeverEndsTheMemberAtASnapshot() throws Exception {
        final JournalWait wait = snapshotWait(400);
        wait.offered();
        final long t0 = System.nanoTime();
        final long[] next = {t0 + TimeUnit.MILLISECONDS.toNanos(100)};
        final int[] steps = {0};
        final Throwable left = onServiceThread(() -> wait.awaitRecorded(1), () -> {
            if (System.nanoTime() - next[0] >= 0) {
                next[0] = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                wait.recorded(++steps[0] >= 15);
            }
        }, 20_000);
        assertNull("the snapshot goes on: " + left, left);
        assertEquals("no exit", List.of(), exits);
        assertTrue("one wait far past the limit", System.nanoTime() - t0 > TimeUnit.MILLISECONDS.toNanos(1_200));
    }

    /** Nothing can heal it in this process, so the member does not wait for the limit; later records do not hide it. */
    @Test
    public void aRecordThatNeverReachedTheArchiveEndsTheMemberAtTheNextSnapshot() throws Exception {
        final JournalWait wait = snapshotWait(60_000);
        wait.offered();
        wait.missing("test");
        wait.recorded(true);
        wait.offered();
        wait.recorded(true);
        assertStuck(onServiceThread(() -> wait.awaitRecorded(1), () -> { }, 5_000), "TEST JOURNAL INCOMPLETE");
    }

    @Test
    public void aCloseEndsASnapshotsWaitWithoutAnExit() throws Exception {
        final JournalWait wait = snapshotWait(60_000);
        wait.offered();
        final Throwable left = onServiceThread(() -> wait.awaitRecorded(1), wait::close, 5_000);
        assertTrue("the service thread leaves: " + left, left instanceof AgentTerminationException);
        assertEquals("a stop is not a stuck writer", List.of(), exits);
    }
}

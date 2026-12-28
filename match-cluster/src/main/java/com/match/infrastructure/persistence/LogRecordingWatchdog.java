// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.Logger;
import io.aeron.AeronCounters;
import io.aeron.CncFileDescriptor;
import io.aeron.archive.status.RecordingPos;
import org.agrona.DirectBuffer;
import org.agrona.IoUtil;
import org.agrona.concurrent.status.CountersReader;

import java.io.File;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Ends a member whose archive no longer records the cluster log.
 *
 * <p>A leader commits nothing its own archive has not recorded, and its heartbeats do not depend on the archive: with
 * a recorder that is stuck in a write, the leader stays leader and the exchange stands still. A follower in that state
 * acknowledges nothing. The leader does not wait for it: the follower takes the log until its receiver window is full,
 * then it drops what comes and loses the log, and it cannot join again while its recording does not end. So: while log
 * data is on this member (published by it, or received from the leader) that its archive has not recorded, and the
 * recorded position does not move for the limit of its present role, the member exits 1, and the restart catches up. A
 * log image that ended is still seen here: the media driver keeps it, and its position, until the archive has read all of
 * it.</p>
 *
 * <p>The limit is {@link #FOLLOWER_LIMIT_MS} for a follower the others can do without, else {@link #STUCK_LIMIT_MS}.
 * They can do without it when the leader has committed more than this member has recorded: a quorum exists that this
 * member is not part of, and it only falls further behind. A leader, the only member of a cluster and a follower
 * whose record the quorum needs have the long limit: their exit ends or keeps out the quorum, so a disk that comes back
 * by itself is the better hope. So has a member in an election, where no leader is known, and one that has not been
 * level with the leader since its start: a slow catch-up is not started over for one long write.</p>
 *
 * <p>What never ends a member: an idle cluster (nothing waits to be recorded), a slow disk or a member that catches up
 * (the recorded position moves, one frame is enough), and a member without a log recording (an election, a replay).
 * Only time this thread saw pass counts, at most {@link #MAX_STEP_NS} between two looks: a process or a machine that
 * was suspended did not have a stuck archive.</p>
 *
 * <p>The present time without progress is on {@code /metrics} from the first second on ({@link #metrics}), so an alarm
 * can come before the exit.</p>
 *
 * <p>It reads the media driver's counters four times a second over a mapping of its own, so no client that closes can take
 * them away while it reads.</p>
 */
final class LogRecordingWatchdog implements AutoCloseable {

    /** As the settlement journal's limit: the kernel gives one disk request 30 s before it resets the device. */
    static final long STUCK_LIMIT_MS = 30_000;
    /** For a follower the others commit without; its exit costs one catch-up and no election. */
    static final long FOLLOWER_LIMIT_MS = 10_000;
    static final long POLL_INTERVAL_MS = 250;
    /** The most one look may add to the time without progress. */
    static final long MAX_STEP_NS = TimeUnit.SECONDS.toNanos(2);

    static final String STALLED_SERIES = "match_cluster_log_recording_stalled_seconds";

    private static final long LOG_EVERY_NS = TimeUnit.SECONDS.toNanos(10);

    private static final Logger log = Logger.getLogger(LogRecordingWatchdog.class);

    /** The cluster log on this member, read at one look. */
    interface Log {
        /** Reads the positions; false when this member records no cluster log now. */
        boolean look();

        /** Another value: another log publication or image, or another recording of it. */
        long identity();

        /** True when this member publishes the log: it leads. */
        boolean leads();

        /** How far the log is on this member. */
        long localPosition();

        /** How far this member's archive has recorded it. */
        long recordedPosition();
    }

    private final Log clusterLog;
    private final LongSupplier leaderCommit;
    private final Consumer<String> exit;
    private final Runnable release;
    private Thread poller;
    private boolean done;
    private boolean closed;
    private long lastNs;
    /** The present time without progress; written by {@link #poll} alone, read by the metrics. */
    private volatile long stuckNs;
    /** How long no look has worked; written by the polling thread alone, read by the metrics. */
    private volatile long blindNs;
    private long identity;
    private long recorded = -1;
    /** The leader's commit position at the look before, or -1. */
    private long commitBefore = -1;
    /** Since this process started, its archive has once had all that was committed. */
    private boolean wasLevel;

    /** @param leaderCommit the position the leader last said is committed; -1 while this member follows no leader. */
    LogRecordingWatchdog(final Log clusterLog, final LongSupplier leaderCommit, final long nowNs,
                         final Consumer<String> exit, final Runnable release) {
        this.clusterLog = clusterLog;
        this.leaderCommit = leaderCommit;
        this.lastNs = nowNs;
        this.exit = exit;
        this.release = release;
    }

    /** The member's watchdog, polling on a daemon thread until {@link #close}; the driver and the archive run. */
    static LogRecordingWatchdog start(final String aeronDirectoryName, final int logStreamId, final long archiveId,
                                      final LongSupplier leaderCommit, final Consumer<String> exit) {
        final MappedByteBuffer cnc = IoUtil.mapExistingFile(
                new File(aeronDirectoryName, CncFileDescriptor.CNC_FILE), FileChannel.MapMode.READ_ONLY, "cnc");
        final DirectBuffer meta = CncFileDescriptor.createMetaDataBuffer(cnc);
        final CountersReader counters = new CountersReader(
                CncFileDescriptor.createCountersMetaDataBuffer(cnc, meta),
                CncFileDescriptor.createCountersValuesBuffer(cnc, meta));
        final LogRecordingWatchdog watchdog = new LogRecordingWatchdog(
                new DriverCounters(counters, logStreamId, archiveId), leaderCommit, System.nanoTime(), exit,
                () -> IoUtil.unmap(cnc));
        watchdog.poller = new Thread(watchdog::run, "log-recording-watchdog");
        watchdog.poller.setDaemon(true);
        watchdog.poller.start();
        return watchdog;
    }

    private void run() {
        try {
            while (!pollOrSayWhyNot(System.nanoTime())) {
                Thread.sleep(POLL_INTERVAL_MS);
            }
        } catch (final InterruptedException closing) {
            // close() is waiting for this thread
        }
    }

    /**
     * {@link #poll}, whatever it throws: this thread never ends while the member runs. A look that failed proves nothing
     * about the archive and ends no member, but its time goes into the metric until a look works again.
     */
    synchronized boolean pollOrSayWhyNot(final long nowNs) {
        final long stepNs = Math.min(nowNs - lastNs, MAX_STEP_NS);
        try {
            final boolean over = poll(nowNs);
            blindNs = 0;
            return over;
        } catch (final Throwable failed) {
            final long before = blindNs;
            final long blind = before + stepNs;
            blindNs = blind;
            if (before == 0 || before / LOG_EVERY_NS != blind / LOG_EVERY_NS) {
                log.error("CLUSTER LOG RECORDING NOT WATCHED for %d ms: the look at it failed: %s",
                        TimeUnit.NANOSECONDS.toMillis(blind), failed);
            }
            return false;
        }
    }

    /** One look; true when there is nothing more to look for: the member was told to exit, or this is closed. */
    synchronized boolean poll(final long nowNs) {
        if (done) {
            return true;
        }
        final long stepNs = Math.min(nowNs - lastNs, MAX_STEP_NS);
        lastNs = nowNs;
        final long commit = leaderCommit.getAsLong(); // before the recorded position, which only grows
        final long commitAtLastLook = commitBefore;
        commitBefore = commit;
        if (!clusterLog.look()) {
            recorded = -1;
            stuckNs = 0;
            return false;
        }
        final long recordedNow = clusterLog.recordedPosition();
        final long local = clusterLog.localPosition();
        final boolean leads = clusterLog.leads();
        if (leads ? local <= recordedNow : commit >= 0 && commitAtLastLook >= 0 && commitAtLastLook <= recordedNow) {
            wasLevel = true;
        }
        if (recordedNow != recorded || clusterLog.identity() != identity || local <= recordedNow) {
            recorded = recordedNow;
            identity = clusterLog.identity();
            stuckNs = 0;
            return false;
        }
        final long before = stuckNs;
        final long stuck = before + stepNs;
        stuckNs = stuck;
        final boolean dispensable = !leads && wasLevel && commit > recordedNow;
        if (stuck < TimeUnit.MILLISECONDS.toNanos(dispensable ? FOLLOWER_LIMIT_MS : STUCK_LIMIT_MS)) {
            if (before / LOG_EVERY_NS != stuck / LOG_EVERY_NS) {
                log.error("CLUSTER LOG RECORDING STALLED: this member's archive has recorded nothing for %d ms, it stands"
                        + " at %d and the log here at %d", TimeUnit.NANOSECONDS.toMillis(stuck), recordedNow, local);
            }
            return false;
        }
        exit.accept("CLUSTER LOG RECORDING STUCK: this member's archive has recorded nothing for "
                + TimeUnit.NANOSECONDS.toMillis(stuck) + " ms, it stands at " + recordedNow + " and the log here at "
                + local + (dispensable ? "; the leader has committed " + commit + " without this follower"
                : "") + "; this member stops, its restart catches up from the log");
        done = true; // only now: an exit that failed is tried again
        return true;
    }

    /** The series of {@code /metrics}: how long log data has now waited here without the archive recording any. */
    String metrics() {
        return "# HELP " + STALLED_SERIES + " How long this member's archive has recorded nothing while cluster log data"
                + " waits for it; 0 while it records and while nothing waits. The member exits 1 at "
                + STUCK_LIMIT_MS / 1_000 + ", a follower the quorum does not need at " + FOLLOWER_LIMIT_MS / 1_000
                + ". Time in which the recording could not be looked at counts here, not to the exit"
                + "\n# TYPE " + STALLED_SERIES + " gauge\n"
                + STALLED_SERIES + ' ' + String.format(Locale.ROOT, "%.3f", (stuckNs + blindNs) / 1e9) + '\n';
    }

    /** No counter is read once this returns. Before the consensus module, the archive and the driver close. */
    @Override
    public void close() {
        synchronized (this) {
            done = true;
            if (!closed) {
                closed = true;
                release.run();
            }
        }
        if (poller != null) {
            poller.interrupt();
        }
    }

    /**
     * The cluster log in the driver's counters: the publisher position of the log publication on a leader, the
     * receiver position of the log image on a follower, each with the archive's recording of the same session. A member
     * that replays its log to another one has a second publisher position with the same session and stream, at or below
     * what is recorded: the furthest position is the log.
     */
    static final class DriverCounters implements Log {
        /** Where a stream position counter's key holds the session and the stream ({@code StreamCounter}). */
        private static final int SESSION_ID_OFFSET = 8;
        private static final int STREAM_ID_OFFSET = 12;

        private final CountersReader counters;
        private final int logStreamId;
        private final long archiveId;
        private long identity;
        private boolean leads;
        private long local;
        private long recorded;

        DriverCounters(final CountersReader counters, final int logStreamId, final long archiveId) {
            this.counters = counters;
            this.logStreamId = logStreamId;
            this.archiveId = archiveId;
        }

        @Override
        public boolean look() {
            boolean found = false;
            for (int id = 0, max = counters.maxCounterId(); id <= max; id++) {
                final int state = counters.getCounterState(id);
                if (state == CountersReader.RECORD_UNUSED) {
                    break;
                }
                final int type = counters.getCounterTypeId(id);
                if (state != CountersReader.RECORD_ALLOCATED || type != AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID
                        && type != AeronCounters.DRIVER_RECEIVER_POS_TYPE_ID) {
                    continue;
                }
                final int key = CountersReader.metaDataOffset(id) + CountersReader.KEY_OFFSET;
                if (counters.metaDataBuffer().getInt(key + STREAM_ID_OFFSET) != logStreamId) {
                    continue;
                }
                final int sessionId = counters.metaDataBuffer().getInt(key + SESSION_ID_OFFSET);
                final int recording = RecordingPos.findCounterIdBySession(counters, sessionId, archiveId);
                if (recording != CountersReader.NULL_COUNTER_ID) {
                    // the recorded position first: what is recorded meanwhile makes the difference larger, never less
                    final long recordedHere = counters.getCounterValue(recording);
                    final long position = counters.getCounterValue(id);
                    final boolean publishes = type == AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID;
                    // at the same position a received log is the log and a publication its replay
                    if (!found || position > local || position == local && !publishes) {
                        found = true;
                        recorded = recordedHere;
                        local = position;
                        identity = (long) sessionId << 32 | recording;
                        leads = publishes;
                    }
                }
            }
            return found;
        }

        @Override
        public long identity() {
            return identity;
        }

        @Override
        public boolean leads() {
            return leads;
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
}

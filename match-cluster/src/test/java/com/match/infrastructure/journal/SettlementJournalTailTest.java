// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.InfrastructureConstants;
import com.openexchange.cluster.journal.JournalTail;
import com.openexchange.cluster.journal.TailReadBudget;
import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.status.RecordingPos;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * How far a member may take an image that is newer than its snapshot: up to the last record before the first gap of its
 * settlement journal, a real archive with recordings named as the writer names them. Record n is made by the command
 * at log position 1000 n.
 */
public class SettlementJournalTailTest {

    private static final String CONTROL_CHANNEL = "aeron:ipc?term-length=64k";
    private static final int CONTROL_STREAM_ID = 4022;
    private static final String CHANNEL = "aeron:ipc?term-length=64k";

    private File dir;
    private MediaDriver driver;
    private Archive archive;
    private AeronArchive client;
    private long snapshot;
    private JournalTail.Memory memory;

    @Before
    public void open() throws Exception {
        dir = Files.createTempDirectory("journal-tail-test").toFile();
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        archive = Archive.launch(new Archive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .archiveDir(new File(dir, "archive"))
                .controlChannelEnabled(false)
                .archiveClientContext(new AeronArchive.Context().controlResponseChannel("aeron:ipc"))
                .localControlChannel(CONTROL_CHANNEL)
                .localControlStreamId(CONTROL_STREAM_ID)
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .segmentFileLength(64 * 1024));
        client = AeronArchive.connect(context());
        memory = SettlementJournalTail.memory(() -> this::context, () -> snapshot);
    }

    @After
    public void close() {
        CloseHelper.quietCloseAll(client, archive, driver);
        IoUtil.delete(dir, true);
    }

    /** Snapshot after record 100; the publication loses 101, the next one starts at 102. */
    @Test
    public void aRecordLostBehindTheSnapshotEndsWhatCounts() throws Exception {
        record(1, 1, 100);
        record(102, 102, 102);
        snapshot = 100_000;
        assertEquals("an image that covers 102 is no base: 101 would stay missing", 100, known());
        // the replay from the snapshot writes 101 again
        record(101, 101, 104);
        assertEquals(104, known());
    }

    @Test
    public void aGapAtOrBelowTheSnapshotDoesNotCount() throws Exception {
        record(1, 1, 49);
        record(51, 51, 100);
        record(101, 101, 120);
        snapshot = 100_000;
        assertEquals("nothing writes 50 again", 120, known());
        snapshot = 51_000;
        assertEquals("the record after the gap is the snapshot's last", 120, known());
        snapshot = 40_000;
        assertEquals("the log after this snapshot still has 50", 49, known());
    }

    /** A reader takes nothing from a recording above the start of a later one, so what stands there does not count. */
    @Test
    public void aRecordingAnswersOnlyBelowTheStartOfTheNext() throws Exception {
        record(1, 1, 150);
        snapshot = 100_000;
        assertEquals(150, known());
        record(101, 1, 0);
        assertEquals("the next one is still empty", 100, known());
        record(101, 101, 120);
        assertEquals(120, known());
    }

    /** Retention took the front: the name still says what the recording had. */
    @Test
    public void aJournalWithoutItsPurgedPartHasNoGap() throws Exception {
        final long first = record(1, 1, 2_000);
        client.purgeSegments(first, AeronArchive.segmentFileBasePosition(0, 100_000, 64 * 1024, 64 * 1024));
        assertTrue("the front is gone", client.getStartPosition(first) > 0);
        snapshot = 1_000_000;
        record(2_001, 2_001, 2_010);
        assertEquals(2_010, known());
    }

    @Test
    public void aRecordingWithoutTheNameAllowsNoSkip() throws Exception {
        record(1, 1, 100);
        write(CHANNEL, 101, 110);
        snapshot = 100_000;
        assertTrue(String.valueOf(read()), read() instanceof JournalTail.Unknown u && u.reason().contains("where it starts"));
    }

    /**
     * The older recording holds 1 to 50 and the member goes on at 20: 50 is the archive's answer until the new recording
     * is there. The writer says so only once it is, each time it opens one.
     */
    @Test
    public void theWriterCallsItsRecordingListedOnlyOnceTheTailGoesByIt() throws Exception {
        for (int round = 0; round < 5; round++) { // the archive takes 20 recordings at a time
            final long from = round * 50L;
            record(from + 1, from + 1, from + 50);
            snapshot = (from + 50) * 1_000;
            final SettlementJournal journal = new SettlementJournal(1 << 16);
            journal.bindIdentity(new com.match.application.engine.RecordedVersions(
                    com.match.application.engine.MeIdentityTestAccess.restored(77L, from + 20, 2L)));
            final JournalWriterAgent writer = new JournalWriterAgent(journal, this::context, CHANNEL,
                    InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID);
            try {
                writer.doWork();
                assertEquals("the state is not loaded", from + 50, known());
                assertTrue("not listed before the state is loaded", journal.writerRecording().generation() <= 0);
                journal.startsAt(from + 20, 77L);
                listed(writer, journal);
                assertEquals("listed: the older one counts below", from + 19, known());

                final long first = journal.writerRecording().generation();
                for (long n = from + 20; n <= from + 50; n++) {
                    journal.appendTerminal(n, n * 1_000, 11L, 900_001L, 1, 2, 42L, 7_011L, 0);
                }
                final long all = from + 50;
                await(() -> {
                    writer.doWork();
                    return known() == all;
                });
                final java.lang.reflect.Field publication = JournalWriterAgent.class.getDeclaredField("publication");
                publication.setAccessible(true);
                ((ExclusivePublication)publication.get(writer)).close();
                journal.appendTerminal(all + 1, (all + 1) * 1_000, 11L, 900_001L, 1, 2, 42L, 7_011L, 0);
                writer.doWork();
                assertTrue("lost while running", journal.writerRecording().generation() <= 0);
                listed(writer, journal);
                assertTrue("another recording, another number", journal.writerRecording().generation() != first);
            } finally {
                writer.onClose();
            }
            assertTrue("closed", journal.writerRecording().generation() <= 0);
        }
    }

    private static void listed(final JournalWriterAgent writer, final SettlementJournal journal) throws InterruptedException {
        await(() -> {
            writer.doWork();
            return journal.writerRecording().generation() > 0;
        });
    }

    private long known() {
        final JournalTail.Result r = read();
        assertTrue(String.valueOf(r), r instanceof JournalTail.Known);
        return ((JournalTail.Known) r).seq();
    }

    private JournalTail.Result read() {
        return memory.reader(client.context().aeron(), client, SystemNanoClock.INSTANCE, TailReadBudget.unbounded())
                .read(TimeUnit.SECONDS.toNanos(20));
    }

    /** One recording named from {@code named} with the records {@code from} to {@code to}; none when {@code to < from}. */
    private long record(final long named, final long from, final long to) throws InterruptedException {
        return write(JournalWriterAgent.named(CHANNEL, named, 77L), from, to);
    }

    private long write(final String channel, final long from, final long to) throws InterruptedException {
        final UnsafeBuffer frame = new UnsafeBuffer(new byte[70]);
        final ExclusivePublication p = client.addRecordedExclusivePublication(channel,
                InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID);
        final var counters = client.context().aeron().countersReader();
        await(() -> p.isConnected()
                && RecordingPos.findCounterIdBySession(counters, p.sessionId(), client.archiveId()) != Aeron.NULL_VALUE);
        final int counter = RecordingPos.findCounterIdBySession(counters, p.sessionId(), client.archiveId());
        final long recordingId = RecordingPos.getRecordingId(counters, counter);
        for (long n = from; n <= to; n++) {
            frame.putLong(8, n, ByteOrder.LITTLE_ENDIAN);
            frame.putLong(16, 77L, ByteOrder.LITTLE_ENDIAN);
            frame.putLong(24, n * 1_000, ByteOrder.LITTLE_ENDIAN);
            await(() -> p.offer(frame) > 0);
        }
        final long end = p.position();
        await(() -> counters.getCounterValue(counter) >= end);
        p.close();
        await(() -> client.getStopPosition(recordingId) != AeronArchive.NULL_POSITION);
        return recordingId;
    }

    private static void await(final java.util.function.BooleanSupplier done) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!done.getAsBoolean()) {
            assertTrue("in time", System.nanoTime() - deadline < 0);
            Thread.sleep(0, 100_000);
        }
    }

    private AeronArchive.Context context() {
        return new AeronArchive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .controlRequestChannel(CONTROL_CHANNEL)
                .controlRequestStreamId(CONTROL_STREAM_ID)
                .controlResponseChannel(CONTROL_CHANNEL);
    }
}

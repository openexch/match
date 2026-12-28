// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.IoUtil;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The archive ends a session whose client has half a term of the control channel unread. The writer asks its client
 * nothing while its publication lives, so it has to read it all the same. A client beside it that reads nothing shows
 * that the time was long enough.
 */
public class JournalWriterSessionTest {

    private static final String CONTROL_CHANNEL = "aeron:ipc?term-length=64k";
    private static final int CONTROL_STREAM_ID = 4021;
    private static final long GENESIS = 77L;

    @Test(timeout = 120_000)
    public void theWritersSessionOutlivesOneThatNobodyReads() throws Exception {
        final File dir = Files.createTempDirectory("journal-writer-session-test").toFile();
        try (MediaDriver driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
             Archive archive = Archive.launch(new Archive.Context()
                     .aeronDirectoryName(driver.aeronDirectoryName())
                     .archiveDir(new File(dir, "archive"))
                     .controlChannelEnabled(false)
                     .archiveClientContext(new AeronArchive.Context().controlResponseChannel("aeron:ipc"))
                     .localControlChannel(CONTROL_CHANNEL)
                     .localControlStreamId(CONTROL_STREAM_ID)
                     .replicationChannel("aeron:udp?endpoint=localhost:0")
                     .recordingEventsEnabled(false)
                     .sessionLivenessCheckIntervalNs(TimeUnit.MILLISECONDS.toNanos(5))
                     .connectTimeoutNs(TimeUnit.SECONDS.toNanos(1))
                     .threadingMode(ArchiveThreadingMode.SHARED)
                     .segmentFileLength(1024 * 1024));
             AeronArchive unread = AeronArchive.connect(context(driver))) {
            final SettlementJournal journal = new SettlementJournal(1 << 16);
            journal.bindIdentity(new com.match.application.engine.RecordedVersions(
                    com.match.application.engine.MeIdentityTestAccess.restored(GENESIS, 5_833L, 2L)));
            final JournalWriterAgent agent = new JournalWriterAgent(journal, () -> context(driver),
                    "aeron:ipc?term-length=64k", 4002);
            try {
                journal.startsAt(5_833, GENESIS);
                journal.appendTerminal(5_833L, 500L, 11L, 900_001L, 1, 2, 42L, 7_011L, 0);
                drive(agent, () -> agent.writtenEntries() == 1);
                assertEquals("both sessions", 2, archive.context().controlSessionsCounter().get());

                drive(agent, () -> !unread.controlResponsePoller().subscription().isConnected());
                final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                drive(agent, () -> System.nanoTime() - until >= 0);

                assertEquals("the writer's session", 1, archive.context().controlSessionsCounter().get());
                journal.appendTerminal(5_834L, 500L, 11L, 900_002L, 1, 2, 42L, 7_012L, 0);
                drive(agent, () -> agent.writtenEntries() == 2);
                assertEquals("on the first publication", 0, agent.reconnects());
            } finally {
                agent.onClose();
            }
        } finally {
            IoUtil.delete(dir, true);
        }
    }

    private static AeronArchive.Context context(final MediaDriver driver) {
        return new AeronArchive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .controlRequestChannel(CONTROL_CHANNEL)
                .controlRequestStreamId(CONTROL_STREAM_ID)
                .controlResponseChannel(CONTROL_CHANNEL);
    }

    private static void drive(final JournalWriterAgent agent, final BooleanSupplier done) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!done.getAsBoolean()) {
            assertTrue("in time", System.nanoTime() - deadline < 0);
            agent.doWork();
            Thread.sleep(1);
        }
    }
}

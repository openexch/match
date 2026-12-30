// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.ChannelUri;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.status.RecordingPos;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.LogBufferDescriptor;
import org.agrona.IoUtil;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.MappedByteBuffer;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The replay a returning follower asks the leader's archive for has a second to send its first byte, and its buffer has
 * the log's term length: the driver must not write that buffer in full first. Runs a driver and an archive from the
 * member's own contexts and looks at the buffer the replay got.
 */
public class ReplicationChannelBufferTest {

    private static final int STREAM = 7_002;
    private static final int TERM = 8 * 1024 * 1024; // a length no other publication here has

    @Rule
    public final TemporaryFolder dir = new TemporaryFolder();

    @Test(timeout = 60_000)
    public void aReplayForAFollowerGetsASparseBufferAndTheLiveLogDoesNot() {
        final ClusterConfig cfg = ClusterConfig.create(TestAuth.memberEnv(), 0, 0, List.of("localhost"),
                List.of("localhost"), 29_340, new File(dir.getRoot(), "state"), new AppClusteredService());
        cfg.aeronDirectoryName(new File(dir.getRoot(), "driver").getAbsolutePath());
        cfg.idleStrategySupplier(BackoffIdleStrategy::new);
        cfg.mediaDriverContext().threadingMode(ThreadingMode.SHARED).dirDeleteOnShutdown(true);
        cfg.archiveContext().threadingMode(ArchiveThreadingMode.SHARED);
        final String replication = cfg.consensusModuleContext().replicationChannel();
        assertFalse("the live log is written in full before it is used", cfg.mediaDriverContext().termBufferSparseFile());

        try (MediaDriver driver = MediaDriver.launch(cfg.mediaDriverContext());
                Archive archive = Archive.launch(cfg.archiveContext());
                AeronArchive client = AeronArchive.connect(cfg.aeronArchiveContext().clone())) {
            final UnsafeBuffer message = new UnsafeBuffer(new byte[256]);
            final var counters = client.context().aeron().countersReader();
            final long recording;
            final String recorded;
            try (ExclusivePublication log = client.addRecordedExclusivePublication("aeron:ipc?term-length=" + TERM, STREAM)) {
                int counter;
                while ((counter = RecordingPos.findCounterIdBySession(counters, log.sessionId(), client.archiveId())) < 0) {
                    Thread.onSpinWait();
                }
                recording = RecordingPos.getRecordingId(counters, counter);
                assertTrue(log.offer(message) > 0);
                while (counters.getCounterValue(counter) < log.position()) {
                    Thread.onSpinWait();
                }
                recorded = log.registrationId() + ".logbuffer";
                assertFalse("a publication that does not say sparse",
                        sparse(new File(driver.aeronDirectoryName(), "publications/" + recorded)));
                client.stopRecording(log);
            }

            try (Subscription follower = client.context().aeron().addSubscription(replication, STREAM)) {
                String endpoint;
                while ((endpoint = follower.resolvedEndpoint()) == null) {
                    Thread.onSpinWait();
                }
                final ChannelUri channel = ChannelUri.parse(replication);
                channel.replaceEndpointWildcardPort(endpoint);
                client.startReplay(recording, 0, AeronArchive.NULL_LENGTH, channel.toString(), STREAM);
                final int[] received = {0};
                while (received[0] == 0) {
                    follower.poll((buffer, offset, length, header) -> received[0] = length, 1);
                }
                assertEquals(message.capacity(), received[0]);
                int replays = 0;
                for (final File f : publications(driver)) {
                    if (!f.getName().equals(recorded) && termLength(f) == TERM) {
                        replays++;
                        assertTrue("the replay's buffer is sparse", sparse(f));
                    }
                }
                assertEquals("the replay's publication", 1, replays);
            }
        }
    }

    private static File[] publications(final MediaDriver driver) {
        return new File(driver.aeronDirectoryName(), "publications").listFiles((d, name) -> name.endsWith(".logbuffer"));
    }

    private static boolean sparse(final File log) {
        final MappedByteBuffer file = IoUtil.mapExistingFile(log, "log");
        try {
            return LogBufferDescriptor.sparse(metadata(file));
        } finally {
            IoUtil.unmap(file);
        }
    }

    private static int termLength(final File log) {
        final MappedByteBuffer file = IoUtil.mapExistingFile(log, "log");
        try {
            return LogBufferDescriptor.termLength(metadata(file));
        } finally {
            IoUtil.unmap(file);
        }
    }

    private static UnsafeBuffer metadata(final MappedByteBuffer log) {
        final int length = LogBufferDescriptor.LOG_META_DATA_LENGTH;
        return new UnsafeBuffer(log, log.capacity() - length, length);
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.match.TestPorts;
import com.match.infrastructure.persistence.TestAuth;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.ChannelUri;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.client.ArchiveException;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.security.CredentialsSupplier;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * On a real settlement journal archive: another reader cannot take the settlement bridge's replay slots, neither with
 * replays it leaves open nor with a burst of requests the archive has not turned into replays yet. The refused reader
 * keeps its session and gets a replay again once one of its own has ended.
 */
public class JournalReplayReserveTest {

    private static final int STREAM_ID = 4001;
    private static final String RECORDED_CHANNEL = "aeron:ipc?term-length=64k";
    private static final String REPLAY_CHANNEL = "aeron:ipc?term-length=64k";
    private static final int REPLAY_STREAM_ID = 5_000;
    private static final int CONTROL_STREAM = 4010;
    /** Aeron's connect timeout (5 s) and its publication connection timeout (5 s), with room for a slow machine. */
    private static final long ENDED_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(30);

    private Path tmp;
    private MediaDriver driver;
    private Archive archive;
    private Archive.Context context;
    private ArchiveAuthority authority;
    private int port;
    private AeronArchive owner;
    private AeronArchive bridge;
    private AeronArchive reader;
    private ExclusivePublication recorded;
    private long recordingId;
    private final List<Subscription> replays = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        tmp = Files.createTempDirectory("journal-replay-reserve");
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        // key 1 is the bridge's, key 3 another reader's
        authority = ArchiveAuthority.journal(TestAuth.keyTable(), new int[] {1, 3}, new int[] {1});
        port = TestPorts.port();
        context = authority.install(new Archive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .archiveDir(new File(tmp.toFile(), "journal"))
                .controlChannel("aeron:udp?endpoint=localhost:" + port)
                .controlStreamId(CONTROL_STREAM)
                .localControlChannel("aeron:ipc?term-length=64k")
                .localControlStreamId(4011)
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .fileSyncLevel(0)
                .segmentFileLength(1 << 20)
                .deleteArchiveOnStart(true));
        archive = Archive.launch(context);
        owner = connect(authority.ownerCredentials());
        bridge = connect(TestAuth.credentialsOf(ClusterSessionClass.GATEWAY).archiveSupplier());
        reader = connect(TestAuth.otherGateway().archiveSupplier());

        // a live recording, so a replay of it follows and stays open
        owner.startRecording(RECORDED_CHANNEL, STREAM_ID, SourceLocation.LOCAL);
        recorded = owner.context().aeron().addExclusivePublication(RECORDED_CHANNEL, STREAM_ID);
        final UnsafeBuffer message = new UnsafeBuffer(new byte[64]);
        await("an accepted offer", () -> recorded.offer(message, 0, 64) > 0);
        await("the recording", () -> owner.listRecordings(0, 1, (controlSessionId, correlationId, id, startTimestamp,
                stopTimestamp, startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength,
                mtuLength, sessionId, streamId, strippedChannel, originalChannel, sourceIdentity) ->
                recordingId = id) == 1);
    }

    @After
    public void tearDown() {
        CloseHelper.quietCloseAll(replays);
        CloseHelper.quietCloseAll(reader, bridge, recorded, owner, archive, driver);
        IoUtil.delete(tmp.toFile(), true);
    }

    private AeronArchive connect(final CredentialsSupplier credentials) {
        return AeronArchive.connect(new AeronArchive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + port)
                .controlRequestStreamId(CONTROL_STREAM)
                .controlResponseChannel("aeron:udp?endpoint=localhost:0")
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(5))
                .credentialsSupplier(credentials));
    }

    private static void await(final String what, final BooleanSupplier done) {
        final long deadline = System.nanoTime() + ENDED_TIMEOUT_NS;
        while (!done.getAsBoolean()) {
            assertTrue("no " + what + " within 30 s", System.nanoTime() < deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    /** Starts a replay with a subscriber that never polls it; the answer of the archive when it refuses. */
    private ArchiveException openIdleReplay(final AeronArchive client) {
        final int stream = REPLAY_STREAM_ID + replays.size();
        try {
            final long id = client.startReplay(recordingId, 0, Long.MAX_VALUE, REPLAY_CHANNEL, stream);
            final Subscription s = client.context().aeron().addSubscription(
                    ChannelUri.addSessionId(REPLAY_CHANNEL, (int) id), stream);
            replays.add(s);
            await("replay image", () -> s.imageCount() == 1);
            return null;
        } catch (final ArchiveException refused) {
            return refused;
        }
    }

    @Test
    public void idleReplaysOfAnotherReaderLeaveTheBridgeItsSlots() {
        ArchiveException refused = null;
        while (refused == null && replays.size() < 40) {
            refused = openIdleReplay(reader);
        }
        final int others = replays.size();
        assertTrue("the other reader has at least 10 idle replays: " + others, others >= 10);
        for (int i = 0; i < ReplaySlots.BRIDGE_RESERVE; i++) {
            final ArchiveException answer = openIdleReplay(bridge);
            assertEquals("bridge replay " + (i + 1) + " beside " + others + " idle ones", null, answer);
        }
        assertEquals(ReplaySlots.OTHER_READERS_LIMIT, others);
        assertEquals(ArchiveException.UNAUTHORISED_ACTION, refused.errorCode());
        assertEquals("counted, and apart from the refused mutations", 1, authority.replaysRefusedCount());
        assertEquals(0, authority.deniedCount());
    }

    @Test
    public void aBurstOfRequestsLeavesTheBridgeItsSlots() {
        // 60 requests without waiting for an answer: most are judged before the archive has counted the first replay
        for (int i = 0; i < 60; i++) {
            final int stream = REPLAY_STREAM_ID + 1_000 + i;
            replays.add(reader.context().aeron().addSubscription(REPLAY_CHANNEL, stream));
            assertTrue(reader.archiveProxy().replay(recordingId, 0, Long.MAX_VALUE, REPLAY_CHANNEL, stream,
                    reader.context().aeron().nextCorrelationId(), reader.controlSessionId()));
        }
        assertEquals("the bridge's replay behind the burst", null, openIdleReplay(bridge));
        await("answer to every request", () -> authority.replaysRefusedCount() >= 60 - ReplaySlots.OTHER_READERS_LIMIT);
        await("count of the replays", () -> context.replaySessionCounter().get() > ReplaySlots.OTHER_READERS_LIMIT - 1);
        assertTrue("replays running: " + context.replaySessionCounter().get(),
                context.replaySessionCounter().get() <= ReplaySlots.OTHER_READERS_LIMIT + 1);
    }

    @Test
    public void aRefusedReaderGetsAReplayOnceOneOfItsOwnEnded() {
        for (int i = 0; i < ReplaySlots.OTHER_READERS_LIMIT; i++) {
            assertEquals("replay " + (i + 1), null, openIdleReplay(reader));
        }
        assertEquals(ArchiveException.UNAUTHORISED_ACTION, openIdleReplay(reader).errorCode());
        replays.remove(0).close(); // the reader sends no stop: the archive sees its subscriber gone
        await("replay on the same session after one ended", () -> openIdleReplay(reader) == null);
    }
}

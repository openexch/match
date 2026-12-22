// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.match.TestPorts;
import com.match.infrastructure.persistence.TestAuth;
import com.openexchange.cluster.auth.AuthKeyTable;
import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.client.ArchiveException;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.security.CredentialsSupplier;
import io.aeron.security.NullCredentialsSupplier;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The archives a member launches judge every control session ({@link ArchiveAuthority}), on a real archive and a real
 * client over UDP:
 * <ul>
 *   <li>the settlement journal archive: the engine's owner credential records and purges; an admitted GATEWAY
 *       reader lists and replays, and every mutating request it sends (a stop of a replay included) is refused with
 *       {@code UNAUTHORISED_ACTION}; a session with no credential, a wrong secret, another class or a GATEWAY key
 *       not named as a journal reader is rejected at connect;</li>
 *   <li>the member archive: a REPLICA reader replays and may not purge or stop a replay; a session with no
 *       credential and a GATEWAY key are rejected at connect; a peer's replication still works when the source
 *       refuses the stop of its replay.</li>
 * </ul>
 */
public class ArchiveAuthorityTest {

    private static final int STREAM_ID = 4001;
    private static final String RECORDED_CHANNEL = "aeron:ipc?term-length=64k";
    private static final int REPLAY_STREAM_ID = 4_099;
    private static final int MESSAGES = 50;
    private static final long TIMEOUT_NS = TimeUnit.SECONDS.toNanos(3);

    private static final AuthKeyTable KEYS = TestAuth.keyTable();

    private Path tmp;
    private MediaDriver driver;
    private Archive journalArchive;
    private Archive memberArchive;
    private ArchiveAuthority journal;
    private ArchiveAuthority member;
    private int journalPort;
    private int memberPort;

    @Before
    public void setUp() throws Exception {
        tmp = Files.createTempDirectory("archive-authority");
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        journal = ArchiveAuthority.journal(KEYS, TestAuth.JOURNAL_READERS, TestAuth.JOURNAL_BRIDGES);
        member = ArchiveAuthority.member(KEYS);
        journalPort = TestPorts.port();
        memberPort = TestPorts.port();
        journalArchive = Archive.launch(journal.install(archiveContext("journal", journalPort, 4010, 4011)));
        memberArchive = Archive.launch(member.install(archiveContext("member", memberPort, 4020, 4021)));
    }

    @After
    public void tearDown() {
        CloseHelper.quietCloseAll(journalArchive, memberArchive, driver);
        if (tmp != null) {
            IoUtil.delete(tmp.toFile(), true);
        }
    }

    private Archive.Context archiveContext(final String name, final int port, final int controlStream,
                                           final int localControlStream) {
        return new Archive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .archiveDir(new File(tmp.toFile(), name))
                .controlChannel("aeron:udp?endpoint=localhost:" + port)
                .controlStreamId(controlStream)
                .localControlChannel("aeron:ipc?term-length=64k")
                .localControlStreamId(localControlStream)
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .fileSyncLevel(0)
                .segmentFileLength(1 << 20)
                .deleteArchiveOnStart(true);
    }

    private AeronArchive connect(final int port, final int controlStream, final CredentialsSupplier credentials) {
        return AeronArchive.connect(new AeronArchive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + port)
                .controlRequestStreamId(controlStream)
                .controlResponseChannel("aeron:udp?endpoint=localhost:0")
                .messageTimeoutNs(TIMEOUT_NS)
                .credentialsSupplier(credentials));
    }

    private AeronArchive journalClient(final CredentialsSupplier credentials) {
        return connect(journalPort, 4010, credentials);
    }

    private AeronArchive memberClient(final CredentialsSupplier credentials) {
        return connect(memberPort, 4020, credentials);
    }

    /** Records {@value #MESSAGES} messages through {@code owner}; returns the stopped recording's id. */
    private static long record(final AeronArchive owner) {
        final Aeron aeron = owner.context().aeron();
        final long subscriptionId = owner.startRecording(RECORDED_CHANNEL, STREAM_ID, SourceLocation.LOCAL);
        try (Publication pub = aeron.addExclusivePublication(RECORDED_CHANNEL, STREAM_ID)) {
            final UnsafeBuffer buffer = new UnsafeBuffer(new byte[64]);
            long position = 0;
            for (int i = 0; i < MESSAGES; i++) {
                buffer.putInt(0, i);
                final long deadline = System.nanoTime() + TIMEOUT_NS;
                while ((position = pub.offer(buffer, 0, 64)) < 0) {
                    assertTrue("offer did not succeed: " + position, System.nanoTime() < deadline);
                    Thread.onSpinWait();
                }
            }
            final long recordingId = recordingOf(owner);
            final long deadline = System.nanoTime() + TIMEOUT_NS;
            while (owner.getRecordingPosition(recordingId) < position) {
                assertTrue("the recording did not reach " + position, System.nanoTime() < deadline);
                Thread.yield();
            }
        } finally {
            owner.stopRecording(subscriptionId);
        }
        return recordingOf(owner);
    }

    private static long recordingOf(final AeronArchive archive) {
        final long[] id = {-1};
        final long deadline = System.nanoTime() + TIMEOUT_NS;
        while (id[0] < 0) {
            archive.listRecordingsForUri(0, 10, "aeron:ipc", STREAM_ID,
                    (cs, corr, recordingId, startTs, stopTs, start, stop, initialTermId, segLen, termLen, mtu,
                     sessionId, streamId, stripped, original, source) -> id[0] = recordingId);
            assertTrue("no recording listed", id[0] >= 0 || System.nanoTime() < deadline);
        }
        return id[0];
    }

    private static int countRecordings(final AeronArchive archive) {
        return archive.listRecordingsForUri(0, 10, "aeron:ipc", STREAM_ID,
                (cs, corr, recordingId, startTs, stopTs, start, stop, initialTermId, segLen, termLen, mtu,
                 sessionId, streamId, stripped, original, source) -> { });
    }

    /** Replays the whole recording to {@code reader} over IPC; returns the messages read. */
    private static int replay(final AeronArchive reader, final long recordingId) {
        final long stop = reader.getStopPosition(recordingId);
        final long sessionId = reader.startReplay(recordingId, 0, stop, "aeron:ipc", REPLAY_STREAM_ID);
        final int[] read = {0};
        try (Subscription sub = reader.context().aeron().addSubscription(
                io.aeron.ChannelUri.addSessionId("aeron:ipc", (int) sessionId), REPLAY_STREAM_ID)) {
            final long deadline = System.nanoTime() + TIMEOUT_NS;
            while (read[0] < MESSAGES && System.nanoTime() < deadline) {
                if (sub.poll((buffer, offset, length, header) -> read[0]++, 10) == 0) {
                    Thread.yield();
                }
            }
        }
        return read[0];
    }

    private static void assertUnauthorised(final String what, final Consumer<AeronArchive> request,
                                           final AeronArchive client) {
        try {
            request.accept(client);
            fail(what + " was accepted");
        } catch (final ArchiveException e) {
            assertEquals(what + ": " + e.getMessage(), ArchiveException.UNAUTHORISED_ACTION, e.errorCode());
        }
    }

    private void assertRejectedAtConnect(final String what, final int port, final int stream,
                                         final CredentialsSupplier credentials) {
        try (AeronArchive ignored = connect(port, stream, credentials)) {
            fail(what + " was admitted");
        } catch (final RuntimeException expected) {
            // the archive rejects the session before any request: Aeron surfaces it as an authentication failure
        }
    }

    private static CredentialsSupplier creds(final ClusterSessionClass c) {
        return TestAuth.credentialsOf(c).archiveSupplier();
    }

    @Test
    public void journalArchive_ownerRecordsAndPurges_readerReplaysButCannotMutate() {
        try (AeronArchive owner = journalClient(journal.ownerCredentials());
             AeronArchive reader = journalClient(creds(ArchiveAuthority.JOURNAL_READER))) {
            final long recordingId = record(owner);

            // the reader lists and replays every message
            assertEquals(1, countRecordings(reader));
            assertEquals(MESSAGES, replay(reader, recordingId));

            // every mutating request of the reader is refused, the recording untouched
            final long denied = journal.deniedCount();
            assertUnauthorised("purgeRecording", a -> a.purgeRecording(recordingId), reader);
            assertUnauthorised("truncateRecording", a -> a.truncateRecording(recordingId, 0), reader);
            assertUnauthorised("detachSegments", a -> a.detachSegments(recordingId, 0), reader);
            assertUnauthorised("deleteDetachedSegments", a -> a.deleteDetachedSegments(recordingId), reader);
            assertUnauthorised("purgeSegments", a -> a.purgeSegments(recordingId, 0), reader);
            assertUnauthorised("startRecording",
                    a -> a.startRecording(RECORDED_CHANNEL, STREAM_ID + 1, SourceLocation.LOCAL), reader);
            assertUnauthorised("extendRecording",
                    a -> a.extendRecording(recordingId, RECORDED_CHANNEL, STREAM_ID, SourceLocation.LOCAL), reader);
            assertUnauthorised("stopRecording", a -> a.stopRecording(RECORDED_CHANNEL, STREAM_ID), reader);
            assertUnauthorised("stopAllReplays", a -> a.stopAllReplays(recordingId), reader);
            // a reader may not stop a replay: the id may be another reader's (here the owner's live replay)
            final long ownersReplay = owner.startReplay(recordingId, 0, AeronArchive.NULL_LENGTH, "aeron:ipc",
                    REPLAY_STREAM_ID + 1);
            assertUnauthorised("stopReplay", a -> a.stopReplay(ownersReplay), reader);
            assertEquals("each refusal counted", denied + 10, journal.deniedCount());
            owner.stopReplay(ownersReplay);
            assertEquals(1, countRecordings(owner));
            assertEquals(MESSAGES, replay(reader, recordingId));

            // the engine's own client (the journal retention's session) purges
            owner.purgeRecording(recordingId);
            assertEquals(0, countRecordings(owner));
            assertTrue(journal.ownerSessionCount() >= 1);
            assertTrue(journal.readerSessionCount() >= 1);
        }
    }

    /**
     * A journal reader may not stop its replay, so a reader that goes away mid-replay leaves an orphan replay until
     * the archive sees its subscriber gone. While it reads a segment, the owner's segment purge (the journal
     * retention's purge) is refused with "replay in progress", which the kit's journal retention counts and tries
     * again on its next pass. Once the subscription is closed the replay ends and the same purge succeeds.
     */
    @Test
    public void journalArchive_aReadersOrphanReplayHoldsThePurgeOnlyUntilItsSubscriptionGoes() {
        final int segment = 64 * 1024;
        final int port = TestPorts.port();
        try (Archive small = Archive.launch(journal.install(archiveContext("journal-segments", port, 4040, 4041)
                     .segmentFileLength(segment)));
             AeronArchive owner = connect(port, 4040, journal.ownerCredentials());
             AeronArchive reader = connect(port, 4040, creds(ArchiveAuthority.JOURNAL_READER))) {
            final Aeron aeron = owner.context().aeron();
            final long subscriptionId = owner.startRecording(RECORDED_CHANNEL, STREAM_ID, SourceLocation.LOCAL);
            try (Publication pub = aeron.addExclusivePublication(RECORDED_CHANNEL, STREAM_ID)) {
                // four segments of a live recording
                final UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
                long position = 0;
                while (position < 4L * segment) {
                    final long deadline = System.nanoTime() + TIMEOUT_NS;
                    while ((position = pub.offer(buffer, 0, 1024)) < 0) {
                        assertTrue("offer did not succeed: " + position, System.nanoTime() < deadline);
                        Thread.onSpinWait();
                    }
                }
                final long recordingId = recordingOf(owner);
                final long recorded = position;
                final long until = System.nanoTime() + TIMEOUT_NS;
                while (owner.getRecordingPosition(recordingId) < recorded) {
                    assertTrue("the recording did not reach " + recorded, System.nanoTime() < until);
                    Thread.yield();
                }

                // a reader replays from the start and never polls: its replay rests in the first segment
                final long replay = reader.startReplay(recordingId, 0, AeronArchive.NULL_LENGTH,
                        "aeron:ipc?term-length=64k", REPLAY_STREAM_ID + 2);
                final Subscription orphan = reader.context().aeron().addSubscription(
                        io.aeron.ChannelUri.addSessionId("aeron:ipc?term-length=64k", (int) replay),
                        REPLAY_STREAM_ID + 2);
                final long connected = System.nanoTime() + TIMEOUT_NS;
                while (orphan.imageCount() == 0) {
                    assertTrue("the reader's replay did not connect", System.nanoTime() < connected);
                    Thread.yield();
                }
                assertUnauthorised("the reader's stop of its own replay", a -> a.stopReplay(replay), reader);

                // the owner's purge below the replay's segment is refused while the replay is there
                final long newStart = 2L * segment;
                try {
                    owner.purgeSegments(recordingId, newStart);
                    fail("the purge under a live replay was accepted");
                } catch (final ArchiveException refused) {
                    assertTrue(refused.getMessage(), refused.getMessage().contains("replay in progress"));
                }
                assertEquals(0, owner.getStartPosition(recordingId));

                // the reader goes away without a StopReplay: the archive ends the replay, the purge goes through
                orphan.close();
                final long t0 = System.nanoTime();
                final long deadline = t0 + TimeUnit.SECONDS.toNanos(30);
                while (true) {
                    try {
                        owner.purgeSegments(recordingId, newStart);
                        break;
                    } catch (final ArchiveException stillRefused) {
                        assertTrue(stillRefused.getMessage(), stillRefused.getMessage().contains("replay in progress"));
                        assertTrue("the orphan replay still holds the purge after 30 s", System.nanoTime() < deadline);
                        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
                    }
                }
                assertEquals(newStart, owner.getStartPosition(recordingId));
                System.out.println("orphan replay held the purge for "
                        + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) + " ms after its subscription closed");
            } finally {
                owner.stopRecording(subscriptionId);
            }
        }
    }

    @Test
    public void journalArchive_rejectsNoCredentialWrongSecretAndAnotherClass() {
        final long rejected = journal.rejectedSessionCount();
        assertRejectedAtConnect("no credential", journalPort, 4010, new NullCredentialsSupplier());
        assertRejectedAtConnect("a wrong secret", journalPort, 4010, new ClusterCredentials(
                ClusterSessionClass.GATEWAY, 1, HexFormat.of().parseHex("ee".repeat(32))).archiveSupplier());
        assertRejectedAtConnect("a REPLICA key", journalPort, 4010, creds(ClusterSessionClass.REPLICA));
        assertRejectedAtConnect("a FORWARDER key", journalPort, 4010, creds(ClusterSessionClass.FORWARDER));
        assertRejectedAtConnect("another archive's owner credential", journalPort, 4010, member.ownerCredentials());
        assertRejectedAtConnect("a GATEWAY key not named in SETTLEMENT_JOURNAL_READER_KEY_IDS", journalPort, 4010,
                TestAuth.otherGateway().archiveSupplier());
        assertTrue("the rejections are counted", journal.rejectedSessionCount() >= rejected + 4);
        assertEquals(0, journal.readerSessionCount());
    }

    @Test
    public void memberArchive_replicaReplaysButCannotPurge_uncredentialedIsRejected() {
        try (AeronArchive owner = memberClient(member.ownerCredentials());
             AeronArchive replica = memberClient(creds(ArchiveAuthority.MEMBER_ARCHIVE_READER))) {
            final long recordingId = record(owner);

            // a peer member or the backup (REPLICA) replays, and may not purge
            assertEquals(MESSAGES, replay(replica, recordingId));
            assertUnauthorised("purgeRecording", a -> a.purgeRecording(recordingId), replica);
            assertUnauthorised("truncateRecording", a -> a.truncateRecording(recordingId, 0), replica);
            assertUnauthorised("stopReplay", a -> a.stopReplay(1L), replica);

            // a session presenting no credential (the kit's log-start read before it carried the peer credential):
            // rejected at connect, not even the catalog
            final long rejected = member.rejectedSessionCount();
            assertRejectedAtConnect("no credential on the member archive", memberPort, 4020,
                    new NullCredentialsSupplier());
            assertTrue("the rejection is counted", member.rejectedSessionCount() > rejected);

            assertEquals(1, countRecordings(owner));
            owner.purgeRecording(recordingId);
            assertEquals(0, countRecordings(owner));
        }
        assertRejectedAtConnect("a GATEWAY key on the member archive", memberPort, 4020,
                creds(ClusterSessionClass.GATEWAY));
    }

    /**
     * A peer's catch-up path: Aeron's archive replication, where the destination archive's own client session on the
     * source presents the destination's {@code archiveClientContext} credential. With the member's REPLICA credential
     * the recording replicates whole; with none (rejected at connect) nothing is replicated.
     */
    @Test
    public void memberArchive_aPeerWithTheReplicaCredentialReplicatesAndOneWithoutDoesNot() {
        final long recordingId;
        final long stop;
        try (AeronArchive owner = memberClient(member.ownerCredentials())) {
            recordingId = record(owner);
            stop = owner.getStopPosition(recordingId);
        }
        assertEquals(stop, replicateFrom(recordingId, stop, creds(ArchiveAuthority.MEMBER_ARCHIVE_READER),
                "peer-replica", TestPorts.port()));
        assertTrue("an uncredentialed peer replicated the recording",
                replicateFrom(recordingId, stop, new NullCredentialsSupplier(), "peer-none", TestPorts.port()) < stop);
    }

    /**
     * The stop of a peer's replay is refused on the member archive (a REPLICA reader may not stop a replay), and the
     * peer's replication still works: Aeron's replication sends {@code StopReplay} to the source fire-and-forget when
     * a live replication stops (the cluster backup does the same on close); the refusal is counted and the source
     * replay ends when its subscriber goes away. The same peer archive then replicates the recording whole.
     */
    @Test
    public void memberArchive_aRefusedStopReplayLeavesPeerReplicationWorking() {
        final int peerPort = TestPorts.port();
        try (AeronArchive owner = memberClient(member.ownerCredentials());
             Archive peer = Archive.launch(archiveContext("peer-live", peerPort, 4030, 4031)
                     .archiveClientContext(new AeronArchive.Context()
                             .credentialsSupplier(creds(ArchiveAuthority.MEMBER_ARCHIVE_READER))));
             AeronArchive local = connect(peerPort, 4030, new NullCredentialsSupplier())) {
            final Aeron aeron = owner.context().aeron();
            final long subscriptionId = owner.startRecording(RECORDED_CHANNEL, STREAM_ID, SourceLocation.LOCAL);
            final long recordingId;
            long position = 0;
            try (Publication pub = aeron.addExclusivePublication(RECORDED_CHANNEL, STREAM_ID)) {
                final UnsafeBuffer buffer = new UnsafeBuffer(new byte[64]);
                for (int i = 0; i < MESSAGES; i++) {
                    final long deadline = System.nanoTime() + TIMEOUT_NS;
                    while ((position = pub.offer(buffer, 0, 64)) < 0) {
                        assertTrue("offer did not succeed: " + position, System.nanoTime() < deadline);
                        Thread.onSpinWait();
                    }
                }
                recordingId = recordingOf(owner);

                // a live replication (the recording is still open): it follows the source's replay
                final long replicationId = local.replicate(recordingId, 4020,
                        "aeron:udp?endpoint=localhost:" + memberPort, new io.aeron.archive.client.ReplicationParams());
                long replicated = -1;
                long deadline = System.nanoTime() + TIMEOUT_NS;
                while (replicated < position && System.nanoTime() < deadline) {
                    final long id = lastRecording(local);
                    replicated = id < 0 ? -1 : local.getRecordingPosition(id);
                    Thread.yield();
                }
                assertEquals("the live replication caught up", position, replicated);

                // stopping it makes the peer send StopReplay to the member archive: refused, counted, harmless
                final long denied = member.deniedCount();
                local.stopReplication(replicationId);
                deadline = System.nanoTime() + TIMEOUT_NS;
                while (member.deniedCount() == denied && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertEquals("the peer's StopReplay was refused once", denied + 1, member.deniedCount());
            } finally {
                owner.stopRecording(subscriptionId);
            }

            // the same peer archive replicates the (now stopped) recording whole, into a new recording
            final long stop = owner.getStopPosition(recordingId);
            final long first = lastRecording(local);
            local.replicate(recordingId, 4020, "aeron:udp?endpoint=localhost:" + memberPort,
                    new io.aeron.archive.client.ReplicationParams());
            final long deadline = System.nanoTime() + TIMEOUT_NS;
            long second = first;
            long stopped = AeronArchive.NULL_POSITION;
            while (stopped != stop && System.nanoTime() < deadline) {
                second = lastRecording(local);
                stopped = second == first ? AeronArchive.NULL_POSITION : local.getStopPosition(second);
                Thread.yield();
            }
            assertTrue("a second recording on the peer", second > first);
            assertEquals("a second replication from the same peer completed", stop, stopped);
        }
    }

    /** The highest recording id in {@code archive}'s catalog, -1 when it has none. */
    private static long lastRecording(final AeronArchive archive) {
        final long[] last = {-1};
        archive.listRecordings(0, 10, (cs, corr, id, startTs, stopTs, start, stopPos, initialTermId, segLen,
                                       termLen, mtu, sessionId, streamId, stripped, original, source) ->
                last[0] = Math.max(last[0], id));
        return last[0];
    }

    /**
     * Replicates {@code srcRecordingId} from the member archive into a fresh archive: the stop position of the replica
     * once it reaches {@code expected}, else the highest stopped position seen by the deadline (-1: none).
     */
    private long replicateFrom(final long srcRecordingId, final long expected, final CredentialsSupplier peerCredentials,
                               final String name, final int port) {
        try (Archive peer = Archive.launch(archiveContext(name, port, 4030, 4031)
                     .archiveClientContext(new AeronArchive.Context().credentialsSupplier(peerCredentials)));
             AeronArchive local = connect(port, 4030, new NullCredentialsSupplier())) {
            final io.aeron.archive.client.ReplicationParams params = new io.aeron.archive.client.ReplicationParams();
            local.replicate(srcRecordingId, 4020, "aeron:udp?endpoint=localhost:" + memberPort, params);
            final long[] stopped = {-1};
            final long deadline = System.nanoTime() + TIMEOUT_NS;
            while (stopped[0] != expected && System.nanoTime() < deadline) {
                local.listRecordings(0, 10, (cs, corr, id, startTs, stopTs, start, stopPos, initialTermId, segLen,
                                             termLen, mtu, sessionId, streamId, stripped, original, source) -> {
                    if (stopPos != AeronArchive.NULL_POSITION) {
                        stopped[0] = Math.max(stopped[0], stopPos);
                    }
                });
                Thread.yield();
            }
            return stopped[0];
        }
    }

    /**
     * The threat boundary of the owner credential, stated as a test: the owner credential travels in the owner's
     * connect request on the media driver's control stream, so any client of the same media driver can subscribe to
     * that stream, read it, and connect as the owner. Aeron's {@code Authenticator} sees only the presented bytes, so
     * nothing in the authority can tell the copy from the original. The boundary is the driver directory: the deploy
     * rule is that the member's media driver is used by the member only (README, "Archive access";
     * {@code deploy/render-verify.sh} fails a render where another unit or env names it). If this test ever fails
     * because the capture no longer works, the rule may be relaxed, never the other way round.
     */
    @Test
    public void memberArchive_aClientOfTheSameDriverCanCaptureTheOwnerCredential_theDriverIsTheBoundary() {
        final String localControl = "aeron:ipc?term-length=64k";
        final byte[][] captured = {null};
        try (Aeron spy = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Subscription control = spy.addSubscription(localControl, 4021)) {
            final io.aeron.archive.codecs.MessageHeaderDecoder header = new io.aeron.archive.codecs.MessageHeaderDecoder();
            final io.aeron.archive.codecs.AuthConnectRequestDecoder connect =
                    new io.aeron.archive.codecs.AuthConnectRequestDecoder();
            try (AeronArchive owner = AeronArchive.connect(new AeronArchive.Context()
                    .aeronDirectoryName(driver.aeronDirectoryName())
                    .controlRequestChannel(localControl)
                    .controlRequestStreamId(4021)
                    .controlResponseChannel("aeron:ipc")
                    .messageTimeoutNs(TIMEOUT_NS)
                    .credentialsSupplier(member.ownerCredentials()))) {
                final long deadline = System.nanoTime() + TIMEOUT_NS;
                while (captured[0] == null && System.nanoTime() < deadline) {
                    control.poll((buffer, offset, length, h) -> {
                        header.wrap(buffer, offset);
                        if (header.templateId() == io.aeron.archive.codecs.AuthConnectRequestDecoder.TEMPLATE_ID) {
                            connect.wrap(buffer, offset + header.encodedLength(), header.blockLength(),
                                    header.version());
                            connect.responseChannel();
                            final byte[] bytes = new byte[connect.encodedCredentialsLength()];
                            connect.getEncodedCredentials(bytes, 0, bytes.length);
                            captured[0] = bytes;
                        }
                    }, 10);
                }
            }
        }
        assertTrue("the owner's connect request was readable on the shared driver", captured[0] != null);
        assertTrue("what was read is the owner credential", java.util.Arrays.equals(captured[0],
                member.ownerCredentials().encodedCredentials()));

        final long ownersBefore = member.ownerSessionCount();
        final byte[] copy = captured[0];
        try (AeronArchive impostor = memberClient(new CredentialsSupplier() {
            public byte[] encodedCredentials() {
                return copy.clone();
            }

            public byte[] onChallenge(final byte[] encodedChallenge) {
                return new byte[0];
            }
        })) {
            assertEquals("the copy is admitted as the owner", ownersBefore + 1, member.ownerSessionCount());
            assertTrue(impostor.controlSessionId() >= 0);
        }
    }
}

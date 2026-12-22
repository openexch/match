// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.InfrastructureConstants;
import com.match.infrastructure.persistence.EngineDriverLifecycleProcessTest.Node;
import com.openexchange.cluster.ClusterPorts;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.ChannelUri;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.client.ArchiveException;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.security.CredentialsSupplier;
import org.agrona.CloseHelper;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A production member whose archives refuse the same request hundreds of times in a row stays up, still matches and
 * still serves the settlement bridge; the refusals are counted and logged a few times. The same error repeated by a
 * component of the member itself still ends it.
 */
public class RefusedArchiveRequestsProcessTest {

    /** More than the 200 consecutive identical errors that end a member. */
    private static final int REPEATS = 300;
    private static final long GENESIS = 0x6A0E5150L;
    private static final String REPLAY_CHANNEL = "aeron:ipc?term-length=64k";
    private static final int HOT_LOOP = com.match.infrastructure.persistence.AeronCluster.EXIT_HOT_LOOP;
    private static final String REFUSED_TOTAL = "match_archive_refused_requests_total";

    private final EngineDriverLifecycleProcessTest rig = new EngineDriverLifecycleProcessTest();
    private final List<AutoCloseable> open = new ArrayList<>();
    private Node node;

    @After
    public void cleanUp() throws Exception {
        CloseHelper.quietCloseAll(open);
        rig.cleanUp();
    }

    private long metric(final String series) throws IOException {
        final HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + node.probePort()
                + "/metrics").toURL().openConnection();
        c.setConnectTimeout(1_000);
        c.setReadTimeout(2_000);
        final String body = new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return body.lines().filter(l -> l.startsWith(series + " "))
                .mapToLong(l -> Long.parseLong(l.substring(series.length() + 1).trim())).findFirst().orElse(-1);
    }

    private void await(final String what, final Callable<Boolean> done) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (true) {
            assertUp(what);
            if (done.call()) {
                return;
            }
            assertTrue("no " + what + " within 60 s: " + node.log(), System.nanoTime() < deadline);
            Thread.sleep(50);
        }
    }

    private void assertUp(final String after) throws IOException {
        if (!node.engine().isAlive()) {
            throw new AssertionError("the member ended with " + node.engine().exitValue() + " after " + after + ": "
                    + tail(node.log()));
        }
    }

    private static String tail(final String log) {
        return log.substring(Math.max(0, log.length() - 1_500));
    }

    private int port(final int offset) {
        return node.probePort() - ClusterPorts.NODE_ENDPOINT_OFFSET + offset;
    }

    private AeronArchive archive(final int port, final int stream, final CredentialsSupplier credentials) {
        final AeronArchive a = AeronArchive.connect(new AeronArchive.Context()
                .aeronDirectoryName(node.aeronDir().toString())
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + port)
                .controlRequestStreamId(stream)
                .controlResponseChannel("aeron:udp?endpoint=localhost:0")
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(10))
                .errorHandler(t -> System.out.println("[refused requests] test client: " + t))
                .credentialsSupplier(credentials));
        open.add(0, a);
        return a;
    }

    private AeronCluster cluster(final ClusterSessionClass c) {
        return AeronCluster.connect(new AeronCluster.Context()
                .credentialsSupplier(TestAuth.credentials(c))
                .egressListener((sessionId, ts, buffer, offset, length, h) -> { })
                .errorHandler(t -> System.out.println("[refused requests] test client: " + t))
                .egressChannel("aeron:udp?endpoint=localhost:0")
                .ingressChannel("aeron:udp")
                .aeronDirectoryName(node.aeronDir().toString())
                .ingressEndpoints("0=localhost:" + port(ClusterConfig.CLIENT_FACING_PORT_OFFSET))
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(10)));
    }

    private void orders(final int from, final int to) {
        try (AeronCluster client = cluster(ClusterSessionClass.FORWARDER)) {
            for (long o = from; o <= to; o++) {
                assertTrue("order " + o, MeClusterHarness.offer(client,
                        DurableLedgerV2Test.create(o, 0, 100, 0, 59_000 + (o % 100), 1), 10_000) > 0);
            }
            MeClusterHarness.await(client, () -> false, 200);
        }
    }

    private static long journalRecording(final AeronArchive a) {
        final long[] id = {-1};
        a.listRecordings(0, 100, (controlSessionId, correlationId, recordingId, startTimestamp, stopTimestamp,
                startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId,
                streamId, strippedChannel, originalChannel, sourceIdentity) -> {
            if (streamId == InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID) {
                id[0] = recordingId;
            }
        });
        assertTrue("the journal is recorded", id[0] >= 0);
        return id[0];
    }

    private Subscription replay(final AeronArchive a, final long recording, final int stream) throws Exception {
        final long id = a.startReplay(recording, 0, Long.MAX_VALUE, REPLAY_CHANNEL, stream);
        final Subscription s = a.context().aeron().addSubscription(
                ChannelUri.addSessionId(REPLAY_CHANNEL, (int) id), stream);
        open.add(0, s);
        await("replay image", () -> s.imageCount() == 1);
        return s;
    }

    /** {@link #REPEATS} requests on one session, each answered with a refusal. */
    private void refused(final String what, final Runnable request) throws Exception {
        for (int i = 1; i <= REPEATS; i++) {
            try {
                request.run();
            } catch (final RuntimeException e) {
                if (e instanceof ArchiveException a && a.errorCode() == ArchiveException.UNAUTHORISED_ACTION) {
                    continue;
                }
                node.engine().waitFor(10, TimeUnit.SECONDS); // an ending member closes its archives first
                assertUp(i + " " + what);
                throw e;
            }
            throw new AssertionError(what + " was granted");
        }
    }

    @Test(timeout = 300_000)
    public void aMemberOutlivesRequestsItsArchivesRefuse() throws Exception {
        final Path journal = rig.newDir("match-refused-journal-");
        node = rig.startNodeOnDriver(Map.of(
                "SETTLEMENT_JOURNAL_ENABLED", "true",
                "SETTLEMENT_JOURNAL_DIR", journal.toString(),
                "SETTLEMENT_JOURNAL_RING_BYTES", String.valueOf(1 << 20),
                // key 1 is the bridge's, key 3 another reader's
                "SETTLEMENT_JOURNAL_READER_KEY_IDS", "1,3",
                "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS", "1"));
        try (AeronCluster admin = cluster(ClusterSessionClass.ADMIN)) {
            assertTrue("config accepted", MeClusterHarness.offer(admin,
                    BehaviourTwoLog.engineConfig(1, 2, GENESIS, 13, 1_000), 10_000) > 0);
        }
        orders(1, 10);
        final int journalPort = port(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET);
        final int journalStream = InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID;
        final AeronArchive bridge = archive(journalPort, journalStream,
                TestAuth.credentialsOf(ClusterSessionClass.GATEWAY).archiveSupplier());
        final AeronArchive reader = archive(journalPort, journalStream, TestAuth.otherGateway().archiveSupplier());
        final AeronArchive peer = archive(port(ClusterConfig.ARCHIVE_CONTROL_PORT_OFFSET),
                AeronArchive.Configuration.controlStreamId(),
                TestAuth.credentialsOf(ClusterSessionClass.REPLICA).archiveSupplier());
        final long recording = journalRecording(bridge);

        // the reader's share of the replay slots, then one refused replay after another on its session
        for (boolean granted = true; granted;) {
            try {
                replay(reader, recording, 7_000 + open.size());
            } catch (final ArchiveException shareTaken) {
                granted = false;
            }
        }
        refused("replays of the journal", () ->
                reader.startReplay(recording, 0, Long.MAX_VALUE, REPLAY_CHANNEL, 7_100));
        refused("purges of the journal", () -> reader.purgeSegments(recording, 0));
        refused("stops of a replay", () -> reader.stopReplay(1));
        refused("purges on the member archive", () -> peer.purgeSegments(0, 0));
        // two refusals the archive answers with nothing: a session of another connection, and no session at all
        final long before = metric(REFUSED_TOTAL);
        for (int i = 0; i < REPEATS; i++) {
            assertTrue(bridge.archiveProxy().stopReplay(1, i, reader.controlSessionId()));
        }
        for (int i = 0; i < REPEATS; i++) {
            assertTrue(reader.archiveProxy().stopReplay(1, i, Long.MAX_VALUE));
        }
        await("count of the unanswered refusals", () -> metric(REFUSED_TOTAL) == before + 2 * REPEATS);

        assertEquals("every refusal is counted", 1 + 6 * REPEATS, metric(REFUSED_TOTAL));
        // with the one that found the share taken
        assertEquals(1 + REPEATS, metric("match_archive_replays_refused_total{archive=\"journal\"}"));
        assertEquals("none is an error of the member", 0, metric("match_aeron_errors_total"));
        final long lines = node.log().lines().filter(l -> l.contains("an archive refused ")).count();
        assertTrue("logged, a few times only: " + lines, lines >= 1 && lines <= 10);

        // it still matches and journals, and the bridge still reads the journal to its end
        final long tail = metric("match_journal_retention_tail_seq{journal=\"settlement\"}");
        final long at = bridge.getRecordingPosition(recording);
        orders(11, 20);
        await("journal of the new orders", () -> bridge.getRecordingPosition(recording) > at);
        final long end = bridge.getRecordingPosition(recording);
        final Subscription feed = replay(bridge, recording, 7_200);
        final FragmentHandler ignore = (buffer, offset, length, header) -> { };
        await("the bridge at the journal's end (tail " + tail + ")", () -> {
            while (feed.poll(ignore, 100) > 0) {
                Thread.onSpinWait();
            }
            return feed.imageCount() == 1 && feed.imageAtIndex(0).position() >= end;
        });
    }

    private void repeated(final String kind, final int times, final int expectedExit) throws Exception {
        final Path dir = rig.newDir("match-error-handler-");
        final Path log = dir.resolve("out.log");
        final ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ErrorHandlerMain.class.getName(), kind,
                Integer.toString(times));
        pb.environment().putAll(com.match.KitTestSettings.childEnv());
        final Process p = pb.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue("no exit: " + Files.readString(log), p.waitFor(60, TimeUnit.SECONDS));
            assertEquals(times + " of kind " + kind + ": " + tail(Files.readString(log)), expectedExit, p.exitValue());
        } finally {
            p.destroyForcibly();
        }
    }

    @Test(timeout = 240_000)
    public void theMembersOwnRepeatedErrorStillEndsIt() throws Exception {
        repeated("exception", 150, 0);
        repeated("exception", 250, HOT_LOOP);
        // an archive's own fault has the type of a refusal's report and still counts
        repeated("event", 250, HOT_LOOP);
    }
}

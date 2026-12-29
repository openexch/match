// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.InfrastructureConstants;
import com.match.infrastructure.persistence.EngineDriverLifecycleProcessTest.Node;
import com.openexchange.cluster.AgentExit;
import com.openexchange.cluster.ClusterPorts;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.client.ArchiveException;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.security.CredentialsSupplier;
import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A production member that is sent the same refused archive request, or the same malformed frame, hundreds of times in a
 * row stays up, still matches and still serves the settlement bridge; what it was sent is counted and logged a few
 * times. The same error repeated by a component of the member itself still ends it.
 */
public class ClientInputErrorsProcessTest {

    /** More than the 200 consecutive identical errors that end a member. */
    private static final int REPEATS = 300;
    private static final long GENESIS = 0x6A0E5150L;
    private static final String REPLAY_CHANNEL = "aeron:ipc?term-length=64k";
    private static final int HOT_LOOP = com.match.infrastructure.persistence.AeronCluster.EXIT_HOT_LOOP;
    private static final int AGENT_ERROR = AgentExit.EXIT_ERROR;
    private static final String REFUSED_TOTAL = "match_archive_refused_requests_total";
    private static final String MALFORMED_TOTAL = "match_malformed_client_frames_total";
    /** A channel the driver refuses with a generic error, not as an invalid channel. */
    private static final String NO_PORT = "aeron:udp?endpoint=localhost:0";
    private static final int ARCHIVE_SCHEMA = io.aeron.archive.codecs.MessageHeaderDecoder.SCHEMA_ID;
    private static final int CLUSTER_SCHEMA = io.aeron.cluster.codecs.MessageHeaderDecoder.SCHEMA_ID;

    private final EngineDriverLifecycleProcessTest rig = new EngineDriverLifecycleProcessTest();
    private final List<AutoCloseable> open = new ArrayList<>();
    private Node node;
    private Aeron sender;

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
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no " + what + " within 60 s; refused " + metric(REFUSED_TOTAL)
                        + ", malformed " + metric(MALFORMED_TOTAL) + ": " + node.log());
            }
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

    /** A member with its journal on, configured, ten orders in. */
    private void startMember(final Map<String, String> settings) throws Exception {
        final Path journal = rig.newDir("match-client-input-journal-");
        final Map<String, String> env = new HashMap<>(Map.of(
                "SETTLEMENT_JOURNAL_ENABLED", "true",
                "SETTLEMENT_JOURNAL_DIR", journal.toString(),
                "SETTLEMENT_JOURNAL_RING_BYTES", String.valueOf(1 << 20),
                // key 1 is the bridge's, key 3 another reader's
                "SETTLEMENT_JOURNAL_READER_KEY_IDS", "1,3",
                "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS", "1"));
        env.putAll(settings);
        node = rig.startNodeOnDriver(env);
        try (AeronCluster admin = cluster(ClusterSessionClass.ADMIN)) {
            assertTrue("config accepted", MeClusterHarness.offer(admin,
                    BehaviourTwoLog.engineConfig(1, 2, GENESIS, 15, 1_000), 10_000) > 0);
        }
        orders(1, 10);
        sender = Aeron.connect(new Aeron.Context().aeronDirectoryName(node.aeronDir().toString())
                .errorHandler(t -> System.out.println("[client input] test client: " + t)));
        open.add(0, sender);
    }

    /** Orders 11 to 20 are matched and journalled, and the bridge reads the journal to its end. */
    private void stillServes(final AeronArchive bridge, final long recording) throws Exception {
        final long at = bridge.getRecordingPosition(recording);
        orders(11, 20);
        await("journal of the new orders", () -> bridge.getRecordingPosition(recording) > at);
        final long end = bridge.getRecordingPosition(recording);
        final Subscription feed = replay(bridge, recording, 7_200);
        final FragmentHandler ignore = (buffer, offset, length, header) -> { };
        await("the bridge at the journal's end", () -> {
            while (feed.poll(ignore, 100) > 0) {
                Thread.onSpinWait();
            }
            return feed.imageCount() == 1 && feed.imageAtIndex(0).position() >= end;
        });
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
        startMember(Map.of());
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
        final long lines = node.log().lines().filter(l -> l.contains("refused archive request: ")).count();
        assertTrue("logged, a few times only: " + lines, lines >= 1 && lines <= 10);

        stillServes(bridge, recording);
    }

    /** One message: the SBE header, the fixed block and the variable fields; an Integer field is a bare length. */
    private static UnsafeBuffer message(final int schemaId, final int templateId, final int version,
                                        final long[] block, final Object... fields) {
        final ByteBuffer b = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) (block.length * Long.BYTES)).putShort((short) templateId).putShort((short) schemaId)
                .putShort((short) version);
        for (final long value : block) {
            b.putLong(value);
        }
        for (final Object field : fields) {
            if (field instanceof Integer length) {
                b.putInt(length);
            } else {
                final byte[] text = field.toString().getBytes(StandardCharsets.US_ASCII);
                b.putInt(text.length).put(text);
            }
        }
        return new UnsafeBuffer(b.array(), 0, b.position());
    }

    /** {@link #REPEATS} times the same frame to one of the member's remote subscriptions, each one counted. */
    private void malformed(final String what, final int port, final int stream, final UnsafeBuffer frame)
            throws Exception {
        final long before = metric(MALFORMED_TOTAL);
        try (ExclusivePublication out = sender.addExclusivePublication(
                "aeron:udp?term-length=64k|endpoint=localhost:" + port, stream)) {
            for (int i = 0; i < REPEATS; i++) {
                await("offer of a " + what, () -> {
                    final long result = out.offer(frame);
                    return result > 0;
                });
            }
            await("count of every " + what, () -> metric(MALFORMED_TOTAL) == before + REPEATS);
        }
    }

    /**
     * At least {@link #REPEATS} connects to an archive whose response channel the driver refuses. The archive also cuts
     * the connection such a request came on, with the requests it has not read yet, so the client connects again.
     */
    private void refusedChannels(final String what, final int port, final int stream, final UnsafeBuffer frame)
            throws Exception {
        final long target = metric(MALFORMED_TOTAL) + REPEATS;
        await("count of every " + what, () -> {
            try (ExclusivePublication out = sender.addExclusivePublication(
                    "aeron:udp?term-length=64k|endpoint=localhost:" + port, stream)) {
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                for (int sent = 0; sent < 50 && System.nanoTime() < deadline;) {
                    if (out.offer(frame) > 0) {
                        sent++;
                    } else {
                        Thread.sleep(1);
                    }
                }
                Thread.sleep(50); // the frames are read before the publication is gone
            }
            return metric(MALFORMED_TOTAL) >= target;
        });
        // the last of them can still be on their way, and the next case counts from here
        final long[] seen = {-1, System.nanoTime()};
        await("end of the counts of every " + what, () -> {
            final long now = metric(MALFORMED_TOTAL) + metric(REFUSED_TOTAL);
            if (now != seen[0]) {
                seen[0] = now;
                seen[1] = System.nanoTime();
            }
            return System.nanoTime() - seen[1] > TimeUnit.SECONDS.toNanos(2);
        });
    }

    @Test(timeout = 300_000)
    public void aMemberOutlivesFramesItCannotRead() throws Exception {
        startMember(Map.of());
        final int journalPort = port(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET);
        final int journalStream = InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID;

        final UnsafeBuffer otherSchema = message(999, 1, 1, new long[] {1});
        final int archiveVersion = io.aeron.archive.codecs.MessageHeaderDecoder.SCHEMA_VERSION;
        final int archiveConnect = io.aeron.archive.codecs.AuthConnectRequestDecoder.TEMPLATE_ID;
        final long[] connect = {1, 900 | (long) AeronArchive.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        for (final int[] archive : new int[][] {{port(ClusterConfig.ARCHIVE_CONTROL_PORT_OFFSET),
                AeronArchive.Configuration.controlStreamId()}, {journalPort, journalStream}}) {
            final String at = " on archive stream " + archive[1];
            malformed("frame of another schema" + at, archive[0], archive[1], otherSchema);
            malformed("connect with no channel" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA, archiveConnect,
                    archiveVersion, connect, "not a channel\n".repeat(50), "x", "test"));
            malformed("connect with a negative length" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA,
                    archiveConnect, archiveVersion, connect, -16));
            malformed("connect with a bad channel parameter" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA,
                    archiveConnect, archiveVersion, connect, "aeron:udp?endpoint=localhost:9|mtu=33", "x", "test"));
            malformed("connect with a bad term length" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA,
                    archiveConnect, archiveVersion, connect, "aeron:udp?endpoint=localhost:9|term-length=64", "x", "test"));
            refusedChannels("connect with no port" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA,
                    archiveConnect, archiveVersion, connect, NO_PORT, "x", "test"));
            malformed("connect with a long client name" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA,
                    archiveConnect, archiveVersion, connect, "aeron:udp?endpoint=localhost:9", "x", "name".repeat(200)));
            // control session, correlation, recording, position, length, stream and io length, token
            malformed("replay with an unknown token" + at, archive[0], archive[1], message(ARCHIVE_SCHEMA,
                    io.aeron.archive.codecs.ReplayRequestDecoder.TEMPLATE_ID, archiveVersion,
                    new long[] {77, 1, 0, 0, 100, 5, 1234}, "aeron:udp?control-mode=response|control=localhost:9"));
        }

        final int clusterVersion = io.aeron.cluster.codecs.MessageHeaderDecoder.SCHEMA_VERSION;
        final long[] session = {1, 900 | (long) AeronCluster.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        final long[] query = {session[0], session[1], 0};
        final int[] ingress = {port(ClusterConfig.CLIENT_FACING_PORT_OFFSET), AeronCluster.Configuration.ingressStreamId(),
                io.aeron.cluster.codecs.SessionConnectRequestDecoder.TEMPLATE_ID};
        final int[] consensus = {port(ClusterConfig.MEMBER_FACING_PORT_OFFSET),
                io.aeron.cluster.ConsensusModule.Configuration.consensusStreamId(),
                io.aeron.cluster.codecs.BackupQueryDecoder.TEMPLATE_ID};
        for (final int[] cluster : new int[][] {ingress, consensus}) {
            final String at = " on cluster stream " + cluster[1];
            final long[] block = cluster == ingress ? session : query;
            malformed("frame of another schema" + at, cluster[0], cluster[1], otherSchema);
            malformed("connect with no channel" + at, cluster[0], cluster[1], message(CLUSTER_SCHEMA, cluster[2],
                    clusterVersion, block, "not a channel\n".repeat(50), "x", "test"));
            malformed("connect with a negative length" + at, cluster[0], cluster[1], message(CLUSTER_SCHEMA,
                    cluster[2], clusterVersion, block, -16));
            malformed("connect with an invalid endpoint" + at, cluster[0], cluster[1], message(CLUSTER_SCHEMA,
                    cluster[2], clusterVersion, block, "aeron:udp?endpoint=nocolon", "x", "test"));
            malformed("connect with no port" + at, cluster[0], cluster[1], message(CLUSTER_SCHEMA,
                    cluster[2], clusterVersion, block, NO_PORT, "x", "test"));
        }
        malformed("connect with a long client name", ingress[0], ingress[1], message(CLUSTER_SCHEMA, ingress[2],
                clusterVersion, session, "aeron:udp?endpoint=localhost:9", "x", "name".repeat(200)));

        // a login whose response channel nobody listens on: the archive ends the session and says so
        final long ended = metric(REFUSED_TOTAL);
        try (ExclusivePublication out = sender.addExclusivePublication(
                "aeron:udp?term-length=64k|endpoint=localhost:" + journalPort, journalStream)) {
            final UnsafeBuffer login = message(ARCHIVE_SCHEMA, archiveConnect, archiveVersion, connect,
                    "aeron:udp?endpoint=localhost:9", "x", "test");
            await("offer of a login", () -> out.offer(login) > 0);
            await("count of the ended session", () -> metric(REFUSED_TOTAL) == ended + 1);
        }

        final long lines = node.log().lines().filter(l -> l.contains("malformed client frame: ")).count();
        assertTrue("logged, a few times only: " + lines, lines >= 1 && lines <= 20);
        assertTrue("a logged line is bounded", node.log().lines()
                .filter(l -> l.contains("malformed client frame: ")).allMatch(l -> l.length() < 600));
        assertTrue("and is one line", node.log().lines().noneMatch(l -> l.startsWith("not a channel")));
        assertTrue("errors of the member: " + metric("match_aeron_errors_total"),
                metric("match_aeron_errors_total") < 10);
        final AeronArchive bridge = archive(journalPort, journalStream,
                TestAuth.credentialsOf(ClusterSessionClass.GATEWAY).archiveSupplier());
        stillServes(bridge, journalRecording(bridge));
    }

    /** The member's own media driver reports a refused channel to the same handler. */
    @Test(timeout = 300_000)
    public void aMemberOnItsOwnDriverOutlivesResponseChannelsTheDriverRefuses() throws Exception {
        startMember(Map.of("TRANSPORT_DRIVER_MODE", "embedded",
                "JAVA_TOOL_OPTIONS", "-Daeron.dir=" + rig.newDir("match-client-input-driver-").resolve("aeron")));
        final long[] session = {1, 900 | (long) AeronCluster.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        for (final String channel : new String[] {"aeron:udp?endpoint=nocolon", NO_PORT}) {
            malformed("connect to " + channel, port(ClusterConfig.CLIENT_FACING_PORT_OFFSET),
                    AeronCluster.Configuration.ingressStreamId(), message(CLUSTER_SCHEMA,
                            io.aeron.cluster.codecs.SessionConnectRequestDecoder.TEMPLATE_ID,
                            io.aeron.cluster.codecs.MessageHeaderDecoder.SCHEMA_VERSION, session, channel, "x", "test"));
        }
        assertEquals(2 * REPEATS, metric("match_driver_refused_channels_total"));
        assertEquals("none is an error of the member", 0, metric("match_aeron_errors_total"));
        final AeronArchive bridge = archive(port(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET),
                InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID,
                TestAuth.credentialsOf(ClusterSessionClass.GATEWAY).archiveSupplier());
        final long recording = journalRecording(bridge);
        final long at = bridge.getRecordingPosition(recording);
        orders(11, 20);
        await("journal of the new orders", () -> bridge.getRecordingPosition(recording) > at);
    }

    /** One frame that asks an agent for more memory than there is: the member ends, and is never left half running. */
    private void endedBy(final String what, final String agent, final int offset, final int stream,
                         final UnsafeBuffer frame, final Map<String, String> settings) throws Exception {
        startMember(settings);
        try (ExclusivePublication out = sender.addExclusivePublication(
                "aeron:udp?term-length=64k|endpoint=localhost:" + port(offset), stream)) {
            await("offer of a " + what, () -> out.offer(frame) > 0);
            assertTrue("still up after a " + what + ": " + tail(node.log()),
                    node.engine().waitFor(20, TimeUnit.SECONDS));
        }
        assertEquals(what + ": " + tail(node.log()), AGENT_ERROR, node.engine().exitValue());
        assertTrue(node.log(), node.log().contains("FATAL (exit 4): agent " + agent));
        CloseHelper.quietCloseAll(open);
        open.clear();
        rig.cleanUp();
    }

    @Test(timeout = 300_000)
    public void anAgentThatRanOutOfMemoryEndsTheMemberOnEitherDriver() throws Exception {
        final long[] archive = {1, 900 | (long) AeronArchive.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        final long[] cluster = {1, 900 | (long) AeronCluster.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        final String channel = "aeron:udp?endpoint=localhost:9";
        for (final boolean embedded : new boolean[] {false, true}) {
            for (final int credentials : new int[] {Integer.MAX_VALUE, -16}) {
                final Map<String, String> driver = embedded ? Map.of("TRANSPORT_DRIVER_MODE", "embedded",
                        "JAVA_TOOL_OPTIONS", "-Daeron.dir=" + rig.newDir("match-agent-driver-").resolve("aeron"))
                        : Map.of();
                final String at = " with " + credentials + " bytes of credentials, embedded " + embedded;
                endedBy("journal login" + at, "archive-conductor",
                        InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET,
                        InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID, message(ARCHIVE_SCHEMA,
                                io.aeron.archive.codecs.AuthConnectRequestDecoder.TEMPLATE_ID,
                                io.aeron.archive.codecs.MessageHeaderDecoder.SCHEMA_VERSION, archive, channel, credentials),
                        driver);
                endedBy("cluster login" + at, "consensus-module", ClusterConfig.CLIENT_FACING_PORT_OFFSET,
                        AeronCluster.Configuration.ingressStreamId(), message(CLUSTER_SCHEMA,
                                io.aeron.cluster.codecs.SessionConnectRequestDecoder.TEMPLATE_ID,
                                io.aeron.cluster.codecs.MessageHeaderDecoder.SCHEMA_VERSION, cluster, channel, credentials),
                        driver);
            }
        }
    }

    /** Sends {@code times} different messages to one of the member's remote subscriptions, each one counted. */
    private void varied(final String series, final int port, final int stream, final int times,
                        final java.util.function.IntFunction<UnsafeBuffer> message) throws Exception {
        final long before = metric(series);
        try (ExclusivePublication out = sender.addExclusivePublication(
                "aeron:udp?term-length=1m|endpoint=localhost:" + port, stream)) {
            for (int i = 0; i < times; i++) {
                final UnsafeBuffer next = message.apply(i);
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (out.offer(next) <= 0) {
                    assertUp("message " + i);
                    assertTrue("message " + i + " not taken", System.nanoTime() < deadline);
                    Thread.sleep(1);
                }
            }
            await("count of " + times + " in " + series, () -> metric(series) == before + times);
        }
    }

    /**
     * What a client sends to the member's own driver, {@link #REPEATS} times the same: it takes the stream the member
     * opened to it and refuses it, and it opens one that the driver cannot take.
     */
    @Test(timeout = 300_000)
    public void aMemberOutlivesFramesItsDriverReports() throws Exception {
        startMember(Map.of("TRANSPORT_DRIVER_MODE", "embedded",
                "JAVA_TOOL_OPTIONS", "-Daeron.dir=" + rig.newDir("match-client-input-driver-").resolve("aeron")));
        final String series = "match_driver_refused_channels_total";
        final long[] session = {1, 900 | (long) AeronCluster.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        try (DatagramSocket receiver = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             ExclusivePublication out = sender.addExclusivePublication("aeron:udp?term-length=64k|endpoint=localhost:"
                     + port(ClusterConfig.CLIENT_FACING_PORT_OFFSET), AeronCluster.Configuration.ingressStreamId())) {
            final UnsafeBuffer connect = message(CLUSTER_SCHEMA,
                    io.aeron.cluster.codecs.SessionConnectRequestDecoder.TEMPLATE_ID,
                    io.aeron.cluster.codecs.MessageHeaderDecoder.SCHEMA_VERSION, session,
                    "aeron:udp?endpoint=127.0.0.1:" + receiver.getLocalPort(), "x", "test");
            await("offer of a connect", () -> out.offer(connect) > 0);
            receiver.setSoTimeout(20_000);
            final DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            final ByteBuffer setup = ByteBuffer.wrap(packet.getData()).order(ByteOrder.LITTLE_ENDIAN);
            do {
                receiver.receive(packet);
            } while (setup.getShort(6) != 5); // session at 12, stream at 16, active term at 24
            final ByteBuffer status = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN);
            status.putInt(36).putShort((short) 0).putShort((short) 3).putInt(setup.getInt(12)).putInt(setup.getInt(16))
                    .putInt(setup.getInt(24)).putInt(0).putInt(65_536).putLong(77);
            final byte[] why = "not wanted".getBytes(StandardCharsets.US_ASCII);
            final ByteBuffer refusal = ByteBuffer.allocate(40 + why.length).order(ByteOrder.LITTLE_ENDIAN);
            refusal.putInt(40 + why.length).putShort((short) 0).putShort((short) 4).putInt(setup.getInt(12))
                    .putInt(setup.getInt(16)).putLong(77).putLong(0).putInt(13).putInt(why.length).put(why);
            for (int i = 0; i < REPEATS; i++) {
                receiver.send(new DatagramPacket(status.array(), status.capacity(), packet.getSocketAddress()));
                receiver.send(new DatagramPacket(refusal.array(), refusal.capacity(), packet.getSocketAddress()));
                if (i % 20 == 19) {
                    Thread.sleep(1);
                }
            }
            await("count of the refusals", () -> metric(series) >= REPEATS * 9 / 10);

            // a stream whose packets are longer than its window: a first data frame, then its setup
            final long before = metric(MALFORMED_TOTAL);
            final ByteBuffer data = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
            data.putInt(64).put((byte) 0).put((byte) 0xC0).putShort((short) 1).putInt(0).putInt(555)
                    .putInt(AeronCluster.Configuration.ingressStreamId()).putInt(1);
            final ByteBuffer opening = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
            opening.putInt(40).putShort((short) 0).putShort((short) 5).putInt(0).putInt(555)
                    .putInt(AeronCluster.Configuration.ingressStreamId()).putInt(1).putInt(1).putInt(65_536)
                    .putInt(65_504).putInt(0);
            await("count of the openings", () -> {
                for (int i = 0; i < 20; i++) {
                    final ByteBuffer frame = i % 2 == 0 ? data : opening;
                    receiver.send(new DatagramPacket(frame.array(), frame.capacity(),
                            InetAddress.getByName("127.0.0.1"), port(ClusterConfig.CLIENT_FACING_PORT_OFFSET)));
                    Thread.sleep(1);
                }
                return metric(MALFORMED_TOTAL) >= before + REPEATS;
            });
        }
        assertEquals("none is an error of the member", 0, metric("match_aeron_errors_total"));
        orders(11, 20);
    }

    /** What a client sends can differ every time and hold line breaks: the log stays small and has no line of its own. */
    @Test(timeout = 300_000)
    public void theLogStaysSmallWhateverAClientSends() throws Exception {
        startMember(Map.of("TRANSPORT_DRIVER_MODE", "embedded",
                "JAVA_TOOL_OPTIONS", "-Daeron.dir=" + rig.newDir("match-client-input-driver-").resolve("aeron")));
        final int[] archive = {port(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET),
            InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID};
        final int before = node.log().length();
        varied(REFUSED_TOTAL, archive[0], archive[1], 12_000, i -> message(ARCHIVE_SCHEMA,
                io.aeron.archive.codecs.StopReplayRequestDecoder.TEMPLATE_ID,
                io.aeron.archive.codecs.MessageHeaderDecoder.SCHEMA_VERSION, new long[] {1_000_000L + i, i, 5}));
        final String forged = "\nforged line ".repeat(60);
        final long[] login = {1, 900 | (long) AeronArchive.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        varied(MALFORMED_TOTAL, archive[0], archive[1], 1_000, i -> message(ARCHIVE_SCHEMA,
                io.aeron.archive.codecs.AuthConnectRequestDecoder.TEMPLATE_ID,
                io.aeron.archive.codecs.MessageHeaderDecoder.SCHEMA_VERSION, login, i + " is no channel" + forged,
                "x", "test"));
        final long[] session = {1, 900 | (long) AeronCluster.Configuration.PROTOCOL_SEMANTIC_VERSION << 32};
        for (final String channel : new String[] {" is no channel" + forged,
            "aeron:udp?endpoint=localhost:0|alias=%d" + forged}) {
            varied(MALFORMED_TOTAL, port(ClusterConfig.CLIENT_FACING_PORT_OFFSET),
                    AeronCluster.Configuration.ingressStreamId(), 1_000, i -> message(CLUSTER_SCHEMA,
                            io.aeron.cluster.codecs.SessionConnectRequestDecoder.TEMPLATE_ID,
                            io.aeron.cluster.codecs.MessageHeaderDecoder.SCHEMA_VERSION, session,
                            channel.contains("%d") ? channel.formatted(i) : i + channel, "x", "\nforged line"));
        }
        final String log = node.log();
        assertTrue("the log grew by " + (log.length() - before), log.length() - before < 50_000);
        assertTrue("a client wrote a line of its own", log.lines().noneMatch(l -> l.startsWith("forged line")));
        assertEquals("none is an error of the member", 0, metric("match_aeron_errors_total"));
    }

    /** An agent that ends without an Error reports nothing to anyone; the member still ends, and says which it was. */
    @Test(timeout = 300_000)
    public void anAgentOfARunningMemberThatEndedEndsIt() throws Exception {
        final Path agent = rig.newDir("match-interrupted-agent-").resolve("name");
        rig.engineMain = InterruptedAgentMain.class.getName();
        // without the settlement journal, whose archive has a conductor of the same name
        node = rig.startNodeOnDriver(Map.of(InterruptedAgentMain.AGENT_FILE, agent.toString()));
        Files.writeString(agent, "archive-conductor");
        assertTrue("still up: " + tail(node.log()), node.engine().waitFor(30, TimeUnit.SECONDS));
        assertEquals(tail(node.log()), 1, node.engine().exitValue());
        assertTrue(node.log(), node.log().contains("agent archive-conductor ended while the process runs"));
    }

    /** Two reports of each failure, every one with ids of its own: no two in a row are the same. */
    @Test(timeout = 120_000)
    public void aReplayThatFailsAgainAndAgainEndsTheMember() throws Exception {
        final String log = repeated("replay-loop", 1, HOT_LOOP);
        assertTrue(tail(log), log.contains("Aeron errors of one kind within 30 s")
                && log.contains("replayPosition=# (segmentFilePosition=#"));
    }

    private String repeated(final String kind, final int times, final int expectedExit) throws Exception {
        return repeated(kind, times, expectedExit, false);
    }

    /** @param journal the child's streams are what its JOURNAL_STREAM names, as systemd connects them to its journal */
    private String repeated(final String kind, final int times, final int expectedExit, final boolean journal)
            throws Exception {
        final Path dir = rig.newDir("match-error-handler-");
        final Path log = dir.resolve("out.log");
        final ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx48m", "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED", // Agrona's, for the driver's code
                "-cp", System.getProperty("java.class.path"), ErrorHandlerMain.class.getName(), kind,
                Integer.toString(times));
        pb.environment().putAll(com.match.KitTestSettings.childEnv());
        pb.environment().remove("JOURNAL_STREAM");
        if (journal) {
            Files.writeString(log, "");
            pb.environment().put("JOURNAL_STREAM", Files.getAttribute(log, "unix:dev") + ":"
                    + Files.getAttribute(log, "unix:ino"));
        }
        final Process p = pb.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue("no exit: " + Files.readString(log), p.waitFor(60, TimeUnit.SECONDS));
            assertEquals(times + " of kind " + kind + ": " + tail(Files.readString(log)), expectedExit, p.exitValue());
            return Files.readString(log);
        } finally {
            p.destroyForcibly();
        }
    }

    /** A client that keeps coming back makes the embedded driver say so each time, with the same figures. */
    @Test(timeout = 120_000)
    public void theDriversWarningOfLowSpaceNeverEndsTheMember() throws Exception {
        assertTrue(repeated("low-space", 250, 0).contains("space is running low"));
    }

    @Test(timeout = 300_000)
    public void theMembersOwnRepeatedErrorStillEndsIt() throws Exception {
        repeated("exception", 150, 0);
        repeated("exception", 250, HOT_LOOP);
        // an archive's own fault has the type of a refusal's report and still counts
        repeated("event", 250, HOT_LOOP);
        // as do a fault behind a frame that was read, a driver out of space, and a bad channel of its own
        repeated("work", 250, HOT_LOOP);
        repeated("storage", 250, HOT_LOOP);
        repeated("counter", 250, HOT_LOOP);
        repeated("client-closed", 250, HOT_LOOP);
        repeated("cut", 250, 0);
        repeated("channel", 250, HOT_LOOP);
        repeated("log", 250, HOT_LOOP);
    }

    /** One error 250 times: its stack trace once, the others as a count, and the log ends with why the member did. */
    @Test(timeout = 120_000)
    public void aRepeatedErrorIsPrintedOnceAndCountedBeforeTheLastLine() throws Exception {
        final String log = repeated("exception", 250, HOT_LOOP);
        final List<String> lines = log.lines().filter(l -> !l.isBlank()).toList();
        assertEquals(log, 1, lines.stream().filter(l -> l.contains("Aeron error #1: ")).count());
        assertEquals(log, 1, lines.stream().filter(l -> l.startsWith("\tat ") && l.contains("ErrorHandlerMain.error(")).count());
        final List<String> counts = lines.stream().filter(l -> l.contains("the same error ")).toList();
        assertTrue(log, counts.size() == 1 || counts.size() == 2);
        assertTrue(log, counts.get(counts.size() - 1).contains(" 250 in all; "));
        final String last = lines.get(lines.size() - 1);
        assertTrue(log, last.contains("Match Engine node fatal close exceeded") && last.contains("halting with " + HOT_LOOP));
    }

    /** An agent that cannot go on ends the member at once: an Error with 4, any other end of its thread with 1. */
    @Test(timeout = 300_000)
    public void anAgentThatEndedEndsTheMember() throws Exception {
        final String line = "FATAL (exit 4): agent ";
        assertTrue(repeated("memory", 1, AGENT_ERROR).contains(line + "main ended by java.lang.OutOfMemoryError: Java heap"));
        assertTrue(repeated("no-heap", 1, AGENT_ERROR).contains(line + "main ended by java.lang.OutOfMemoryError"));
        assertTrue(repeated("agent-report-fails", 1, AGENT_ERROR).contains(line + "test-agent ended by "));
        assertTrue(repeated("agent-ends", 1, 1).contains("agent test-agent ended while the process runs"));
        repeated("agent-closed", 1, 0);
    }

    /** The line is written past System.err: with its priority in the systemd journal, with its time elsewhere. */
    @Test(timeout = 60_000)
    public void theFatalLineStartsWithItsPriorityInTheJournalAndWithItsTimeElsewhere() throws Exception {
        final String text = " node FATAL \\(exit 4\\): agent main ended by java\\.lang\\.OutOfMemoryError.*";
        final String journal = repeated("memory", 1, AGENT_ERROR, true);
        assertEquals(journal, 1, journal.lines().filter(l -> l.matches("<2>[A-Z][A-Za-z ]*" + text)).count());
        final String file = repeated("memory", 1, AGENT_ERROR, false);
        assertEquals(file, 1, file.lines().filter(l -> l.matches(
                "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z [A-Z][A-Za-z ]*" + text)).count());
    }

    /** Whatever the timing: an agent the member closes is no fault, one that ends during another's close is. */
    @Test(timeout = 300_000)
    public void aClosedAgentIsNeverTakenForOneThatEnded() throws Exception {
        repeated("agent-closed-at-once", 20_000, 0);
        assertTrue(repeated("agent-ends-in-a-close", 1, 1).contains("agent test-agent ended while the process runs"));
    }
}

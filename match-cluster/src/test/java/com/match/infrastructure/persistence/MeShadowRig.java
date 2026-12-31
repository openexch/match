// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.persistence.MeClusterHarness.Member;
import com.openexchange.cluster.auth.ClusterSessionClass;
import com.openexchange.cluster.member.SnapshotModeCounters.C;
import com.openexchange.cluster.member.SnapshotModeSettings;
import com.openexchange.cluster.member.SnapshotModeSettings.Key;
import com.openexchange.cluster.shadow.ShadowHousekeeping;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.client.AeronCluster;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Three members in shadow mode with small segments and the pruner on, one trading client, and the questions to ask them. */
final class MeShadowRig implements AutoCloseable {

    static final int SEGMENT = 64 * 1024;
    static final long GENESIS = 77L;
    private static final long WAIT_MS = 90_000;

    final MeClusterHarness h;
    /** Settings of one member beside {@link #shadow}; a restarted member reads them again. */
    final Map<Key, String> extra = new EnumMap<>(Key.class);
    AeronCluster client;
    private long nextOrder = 1;

    MeShadowRig(final int portBase, final String name) {
        h = new MeClusterHarness(portBase, name);
        System.setProperty("snapshot.prune.enabled", "true");
        System.setProperty("retention.recheck.max.ms", "1000");
        h.segmentFileLength = SEGMENT;
        h.logTermLength = "64k";
        h.serviceFactory = id -> new AppClusteredService(shadow(id));
    }

    SnapshotModeSettings shadow(final int id) {
        final Map<Key, String> s = new EnumMap<>(Key.class);
        s.put(Key.SNAPSHOT_MODE, "shadow");
        s.put(Key.SHADOW_PRODUCER, "every-follower");
        s.put(Key.SHADOW_LEADER_REMOTE_HOLDERS, "2");
        s.put(Key.SHADOW_PULL_SOURCES, IntStream.range(0, MeClusterHarness.MEMBERS).filter(i -> i != id)
                .mapToObj(i -> "localhost:" + ClusterConfig.calculatePort(i, h.portBase,
                        ClusterConfig.ARCHIVE_CONTROL_PORT_OFFSET)).collect(Collectors.joining(",")));
        s.put(Key.SHADOW_PULL_PERIOD_MS, "500");
        s.put(Key.SHADOW_SCAN_PERIOD_MS, "500");
        s.put(Key.SHADOW_PRODUCER_BUFFER_MB, "16");
        s.put(Key.SHADOW_TERM_LENGTH, "64k");
        s.put(Key.SHADOW_PRODUCER_SERIALIZE_ESTIMATE_MS, "20"); // the window here is 32 KiB and the state a few KB
        s.putAll(extra);
        return MatchBootGuard.snapshotMode((env, property) -> s.get(Key.valueOf(env)), true, MeClusterHarness.MEMBERS);
    }

    MeShadowRig start() throws Exception {
        h.startAll();
        h.awaitLeader(null, 30_000);
        try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
            assertTrue("config accepted", MeClusterHarness.offer(admin,
                    BehaviourTwoLog.engineConfig(1, 2, GENESIS, 15, 100_000), 10_000) > 0);
            await(admin, () -> live().stream().allMatch(m -> m.engine().configured()), "the config on every member");
        }
        client = h.connect();
        return this;
    }

    List<Member> live() {
        return Arrays.stream(h.members).filter(m -> m.live).toList();
    }

    List<Member> followers(final Member leader) {
        return live().stream().filter(m -> m != leader).toList();
    }

    void await(final AeronCluster by, final BooleanSupplier done, final String what) {
        if (!MeClusterHarness.await(by, done, WAIT_MS)) {
            throw new AssertionError("timed out waiting for " + what + ": " + state());
        }
    }

    void await(final BooleanSupplier done, final String what) {
        await(client, done, what);
    }

    /** Resting orders of the open client session, then every live member stands at the same commit. */
    /**
     * About 170 bytes of log each. The log's term is 64k here and a follower's window half of it; the leader does not
     * wait for a follower, so more at once makes one lose the log, and it writes no image while it joins again.
     */
    private static final int ORDERS_IN_A_WINDOW = 100;

    void orders(final int count) {
        ordersOf(client, count);
    }

    void ordersOf(final AeronCluster session, final int count) {
        for (int i = 1; i <= count; i++) {
            final long o = nextOrder++;
            assertTrue("offer accepted", MeClusterHarness.offer(session,
                    DurableLedgerV2Test.create(o, 0, 100, (int)(o % 2), 59_000 + o % 100, 1), 10_000) > 0);
            if (i % ORDERS_IN_A_WINDOW == 0 || i == count) {
                await(() -> live().stream().allMatch(m -> applied(m) >= nextOrder - 1), "every order on every member");
            }
        }
    }

    long applied(final Member m) {
        return m.demuxer().createOrderCount() + base[m.id];
    }

    /** What a member's counter does not show because it restarted: set by {@link #restarted}. */
    private final long[] base = new long[MeClusterHarness.MEMBERS];

    void restarted(final Member m) {
        base[m.id] = Long.MAX_VALUE / 2; // its counter began again; the state is compared through the images
    }

    /** One cluster snapshot; returns its position, once every live member has it. */
    long snapshot() {
        if (!"off".equals(extra.get(Key.SNAPSHOT_MODE))) {
            // after a start a member first reads back the images it holds; before that it writes none
            await(() -> live().stream().allMatch(MeShadowRig::armed), "the image writers");
        }
        final long before = live().stream().mapToLong(Member::newestSnapshot).max().orElse(-1);
        h.snapshot(h.awaitLeaderQuietly(), client);
        await(() -> live().stream().allMatch(m -> m.newestSnapshot() > before), "a snapshot above " + before);
        return live().get(0).newestSnapshot();
    }

    private static boolean armed(final Member m) {
        try {
            return m.metrics().contains("\nshadow_producer_armed 1\n");
        } catch (final IllegalStateException starting) {
            return false;
        }
    }

    /** One whole housekeeping pass of this member that began after this call: what it knows is from now on. */
    void awaitPass(final Member m) {
        final long from = polls(m);
        await(() -> polls(m) >= from + 2, "a housekeeping pass of member " + m.id);
    }

    private static long polls(final Member m) {
        return m.service.shadow().housekeeping().counters().get(ShadowHousekeeping.Counter.HOUSEKEEPING_POLLS_TOTAL);
    }

    /**
     * Both followers of the snapshot at {@code position} hold the two equal images, and the leader has heard of it. It
     * looks once every few seconds; a snapshot taken before that finds a leader that knows of no pair, which is right
     * where snapshots are minutes apart and wrong at the pace of a test.
     */
    void awaitVerified(final long position) {
        await(() -> live().stream().allMatch(m -> anchor(m) == position), "a pair of equal images at " + position
                + " that every member knows");
    }

    /** The newest position with a pair, whatever kind the newest snapshot is and whether it has an image already. */
    static long anchor(final Member m) {
        final com.openexchange.cluster.member.FullImageFallback.Witnessed w = com.openexchange.cluster.member.FullImageFallback
                .of(() -> m.service.shadow().housekeeping()).get();
        return w == null ? -1 : w.position();
    }

    static long count(final Member m, final C counter) {
        return m.service.shadow().counters().get(counter);
    }

    void restart(final Member m) {
        m.close();
        m.start();
        restarted(m);
    }

    void awaitJoined(final Member m) throws InterruptedException {
        assertTrue("member " + m.id + " joins: " + state(), h.awaitJoined(m, h.awaitLeaderQuietly(), client, WAIT_MS));
        assertTrue("member " + m.id + " did not stop", m.failFast.get() == 0);
        // the cluster may have timed the session out while it had no leader
        org.agrona.CloseHelper.quietClose(client);
        client = h.connect();
    }

    static File clusterDir(final Member m) {
        return new File(m.baseDir(), ClusterConfig.CLUSTER_SUB_DIR);
    }

    private static long logRecording(final Member m) {
        try (RecordingLog log = new RecordingLog(clusterDir(m), false)) {
            return log.findLastTermRecordingId();
        }
    }

    /** How far this live member's log is recorded: the end of an entry. */
    static long logEnd(final Member m) {
        try (AeronArchive archive = AeronArchive.connect(
                m.cfg.aeronArchiveContext().clone().aeronDirectoryName(m.driverDir()))) {
            return archive.getRecordingPosition(logRecording(m));
        }
    }

    /** The log of this closed member ends at {@code position}, as after a power loss. */
    static void cutLog(final Member closed, final long position) {
        final long recordingId = logRecording(closed);
        final String dir = closed.driverDir() + "-cut";
        try (io.aeron.archive.ArchivingMediaDriver driver = io.aeron.archive.ArchivingMediaDriver.launch(
                new io.aeron.driver.MediaDriver.Context().aeronDirectoryName(dir)
                        .threadingMode(io.aeron.driver.ThreadingMode.SHARED).dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true),
                new io.aeron.archive.Archive.Context().aeronDirectoryName(dir)
                        .archiveDir(new File(closed.baseDir(), ClusterConfig.ARCHIVE_SUB_DIR))
                        .controlChannelEnabled(false).recordingEventsEnabled(false)
                        .archiveClientContext(new AeronArchive.Context().controlResponseChannel("aeron:ipc"))
                        .replicationChannel("aeron:udp?endpoint=localhost:0")
                        .threadingMode(io.aeron.archive.ArchiveThreadingMode.SHARED));
             AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeronDirectoryName(dir)
                     .controlRequestChannel("aeron:ipc").controlResponseChannel("aeron:ipc"))) {
            assertTrue("something to lose", position < archive.getStopPosition(recordingId));
            archive.truncateRecording(recordingId, position);
        }
    }

    /** What a stop between the images and the consensus module's entry leaves: the newest snapshot does not count. */
    static void forgetNewestSnapshot(final Member closed) {
        try (RecordingLog log = new RecordingLog(clusterDir(closed), false)) {
            assertTrue("a snapshot to forget", log.invalidateLatestSnapshot());
        }
    }

    /**
     * What a lost publication leaves in this live member's settlement journal: its recording ends before record
     * {@code lost}, and a second one, named from the record after it, has the rest.
     */
    static void loseJournalRecord(final Member m, final long lost) {
        try (AeronArchive archive = AeronArchive.connect(m.journalRuntime.archiveClientContext())) {
            final int stream = com.match.infrastructure.InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID;
            final long[] recording = {-1, 0};
            assertEquals("one recording", 1, archive.listRecordingsForUri(0, 10, "aeron:ipc", stream, (cs, corr, id,
                    startTs, stopTs, startPos, stopPos, initialTerm, segment, term, mtu, session, streamId, stripped,
                    original, source) -> {
                recording[0] = id;
                recording[1] = startPos;
            }));
            assertTrue("the recording stops", archive.tryStopRecordingByIdentity(recording[0]));
            awaitTrue(() -> archive.getStopPosition(recording[0]) != AeronArchive.NULL_POSITION);
            final List<byte[]> rest = new ArrayList<>();
            final long[] cut = {-1};
            new com.openexchange.cluster.shadow.ShadowReplay(archive.context().aeron(), archive,
                    org.agrona.concurrent.SystemNanoClock.INSTANCE).readAll(recording[0], recording[1],
                    archive.getStopPosition(recording[0]), (buffer, offset, length, header) -> {
                        final long seq = buffer.getLong(offset + 8, java.nio.ByteOrder.LITTLE_ENDIAN);
                        if (seq == lost - 1) {
                            cut[0] = header.position();
                        } else if (seq > lost) {
                            final byte[] frame = new byte[length];
                            buffer.getBytes(offset, frame);
                            rest.add(frame);
                        }
                    }, () -> false, System.nanoTime() + 20_000_000_000L);
            assertTrue("records on both sides of " + lost, cut[0] > 0 && !rest.isEmpty());
            archive.truncateRecording(recording[0], cut[0]);
            final io.aeron.ChannelUri channel = io.aeron.ChannelUri.parse(
                    com.match.infrastructure.InfrastructureConstants.settlementJournalChannel());
            channel.put("alias", "mej.v1.s" + (lost + 1) + ".g" + GENESIS);
            try (io.aeron.ExclusivePublication p = archive.addRecordedExclusivePublication(channel.toString(), stream)) {
                for (final byte[] frame : rest) {
                    awaitTrue(() -> p.offer(new org.agrona.concurrent.UnsafeBuffer(frame)) > 0);
                }
                // The publication takes records before the archive lists its recording.
                final long[] id = {-1};
                awaitTrue(() -> (id[0] = archive.findLastMatchingRecording(0, "aeron:ipc", stream, p.sessionId())) >= 0);
                awaitTrue(() -> archive.getRecordingPosition(id[0]) >= p.position());
            }
        }
    }

    /** The number up to which this member's settlement journal has every record from the first one on. */
    static long journalWithoutGapTo(final Member m) {
        try (AeronArchive archive = AeronArchive.connect(m.journalRuntime.archiveClientContext())) {
            final com.openexchange.cluster.journal.JournalTail.Result r = com.match.infrastructure.journal
                    .SettlementJournalTail.memory(() -> m.journalRuntime::archiveClientContext, () -> 0L)
                    .reader(archive.context().aeron(), archive, org.agrona.concurrent.SystemNanoClock.INSTANCE,
                            com.openexchange.cluster.journal.TailReadBudget.unbounded()).read(20_000_000_000L);
            assertTrue(String.valueOf(r), r instanceof com.openexchange.cluster.journal.JournalTail.Known);
            return ((com.openexchange.cluster.journal.JournalTail.Known) r).seq();
        }
    }

    private static void awaitTrue(final BooleanSupplier done) {
        final long deadline = System.nanoTime() + 20_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue("in time", System.nanoTime() - deadline < 0);
            Thread.yield();
        }
    }

    /** Deletes this live member's images at {@code position}, its own and the fetched one. */
    int deleteImages(final Member m, final long position) {
        final List<Long> found = new ArrayList<>();
        try (AeronArchive archive = AeronArchive.connect(
                m.cfg.aeronArchiveContext().clone().aeronDirectoryName(m.driverDir()))) {
            archive.listRecordings(0, 10_000, (cs, corr, id, startTs, stopTs, startPos, stopPos, initialTerm, segment,
                                               term, mtu, session, stream, stripped, original, source) -> {
                final String alias = com.openexchange.cluster.shadow.ShadowAlias.aliasOfChannel(original);
                final com.openexchange.cluster.shadow.ShadowAlias a = alias == null ? null
                        : com.openexchange.cluster.shadow.ShadowAlias.tryParse(alias);
                if (a != null && a.logPosition() == position) {
                    found.add(id);
                }
            });
            found.forEach(archive::purgeRecording);
        }
        return found.size();
    }

    String state() {
        final StringBuilder b = new StringBuilder();
        for (final Member m : live()) {
            b.append("\nmember ").append(m.id).append(" failFast=").append(m.failFast.get()).append(" snapshot=")
                    .append(m.newestSnapshot()).append(" logStart=").append(m.logStart()).append(" applied=")
                    .append(m.demuxer().createOrderCount()).append(" prunerError=").append(m.prunerLastError());
            final String metrics;
            try {
                metrics = m.metrics();
            } catch (final IllegalStateException starting) {
                b.append("\n  ").append(starting.getMessage()); // this text is built while a member starts, too
                continue;
            }
            metrics.lines().filter(l -> !l.startsWith("#") && !l.endsWith(" 0") && !l.endsWith(" -1")
                    && (l.contains("shadow") || l.contains("snapshot") || l.contains("restore")))
                    .forEach(l -> b.append("\n  ").append(l));
        }
        return b.toString();
    }

    @Override
    public void close() {
        org.agrona.CloseHelper.quietClose(client);
        h.close();
        com.match.KitTestSettings.restore("retention.recheck.max.ms");
        System.setProperty("snapshot.prune.enabled", "false");
    }
}

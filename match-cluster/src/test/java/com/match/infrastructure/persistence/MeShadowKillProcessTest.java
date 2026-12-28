// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.InfrastructureConstants;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.collections.Long2LongHashMap;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Three member processes in shadow mode under orders, with a snapshot every few hundred kilobytes of log, killed with
 * SIGKILL at moments nobody chose: a follower, the leader, both followers at once. Every member starts again from what
 * its disk holds, the followers' images agree afterwards, and no journal has a hole or two records of one number that
 * differ.
 */
public class MeShadowKillProcessTest {

    private static final int BASE = 28_700;
    private static final int KILLS = Integer.getInteger("match.shadow.kills", 6);
    private static final long GENESIS = 77L;
    private static final long NO_RECORD = 0;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    private final MemberProcess[] processes = new MemberProcess[MeClusterHarness.MEMBERS];
    private final int[] runs = new int[MeClusterHarness.MEMBERS];
    private MeClusterHarness h;
    private AeronCluster client;
    private long nextOrder = 1;

    private Map<String, String> env(final int id) {
        final Map<String, String> env = MemberProcess.joiningEnv(h, id);
        env.put("SNAPSHOT_MODE", "shadow");
        env.put("SHADOW_PRODUCER", "every-follower");
        env.put("SHADOW_LEADER_REMOTE_HOLDERS", "2");
        env.put("SHADOW_PULL_SOURCES", IntStream.range(0, MeClusterHarness.MEMBERS).filter(i -> i != id)
                .mapToObj(i -> "localhost:" + ClusterConfig.calculatePort(i, BASE,
                        ClusterConfig.ARCHIVE_CONTROL_PORT_OFFSET)).collect(Collectors.joining(",")));
        env.put("SHADOW_PULL_PERIOD_MS", "500");
        env.put("SHADOW_SCAN_PERIOD_MS", "500");
        env.put("SHADOW_PRODUCER_BUFFER_MB", "16");
        env.put("SHADOW_TERM_LENGTH", "256k");
        // the log window is 512 KiB here: without a time a fresh member assumes 2.5 s for its first image and skips it
        env.put("SHADOW_PRODUCER_SERIALIZE_ESTIMATE_MS", "20");
        env.put("SNAPSHOT_PRUNE_ENABLED", "true");
        // one every 20 s or so: a pair is known to every member after about 10 s, and three snapshots before that would
        // be three without a pair, and full ones from then on
        env.put("SNAPSHOT_LOG_BYTES", "40000000");
        env.put("SHADOW_DEEP_READ_PACE_MS", "100");
        env.put("RETENTION_RECHECK_MAX_MS", "1000");
        env.put("SETTLEMENT_JOURNAL_ENABLED", "true");
        env.put("SETTLEMENT_JOURNAL_DIR", journalRoot(id).getAbsolutePath());
        env.put("SETTLEMENT_JOURNAL_READER_KEY_IDS", TestAuth.JOURNAL_READER_KEY_IDS);
        env.put("SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS", TestAuth.JOURNAL_BRIDGE_KEY_IDS);
        return env;
    }

    private File journalRoot(final int id) {
        return new File(h.root, "journal" + id);
    }

    private void launch(final int id) throws Exception {
        final Path work = h.root.toPath().resolve("run" + id + "-" + runs[id]++);
        processes[id] = MemberProcess.launch(work, MemberProcess.Driver.EMBEDDED, MatchMemberCompat.MEMBER_COMPAT,
                env(id), List.of());
    }

    private String metrics(final int id) {
        try {
            return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                    + ClusterConfig.nodeEndpointPort(id, BASE) + "/metrics")).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        } catch (final java.io.IOException down) {
            return "";
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private long metric(final int id, final String name) {
        return metrics(id).lines().filter(l -> l.startsWith(name + " ")).findFirst()
                .map(l -> Long.parseLong(l.substring(name.length() + 1))).orElse(Long.MIN_VALUE);
    }

    private int leader() throws Exception {
        final long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (int i = 0; i < processes.length; i++) {
                if (metric(i, "match_cluster_role") == 2) {
                    return i;
                }
            }
            orders(20);
        }
        throw new AssertionError("no leader: " + logs());
    }

    /** What the members said last, for a failure's text. */
    private String logs() throws Exception {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < processes.length; i++) {
            final List<String> lines = processes[i].log().lines().toList();
            b.append("\nmember ").append(i).append(" run ").append(runs[i]).append(" alive=")
                    .append(processes[i].engine.isAlive()).append('\n')
                    .append(String.join("\n", lines.subList(Math.max(0, lines.size() - 25), lines.size())));
        }
        return b.toString();
    }

    /** Offered while there is somebody to take them; an order that finds no leader is offered again later. */
    private void orders(final int ms) throws Exception {
        final long until = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < until) {
            for (int i = 0; i < 20; i++) {
                final byte[] frame = DurableLedgerV2Test.create(nextOrder, 0, 100, (int)(nextOrder % 2),
                        59_000 + nextOrder % 100, 1);
                if (client.offer(new UnsafeBuffer(frame), 0, frame.length) <= 0) {
                    break;
                }
                nextOrder++;
            }
            client.pollEgress();
            client.sendKeepAlive();
            Thread.sleep(2);
        }
        if (client.isClosed()) {
            client = h.connect();
        }
    }

    private void awaitReady(final int id) throws Exception {
        final long deadline = System.nanoTime() + 120_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (!processes[id].engine.isAlive()) {
                // a member killed less than 10 s ago still looks alive to its own restart, which exits 1: the service
                // manager starts it again
                assertTrue("member " + id + " runs: " + logs(),
                        processes[id].log().contains("active mark file detected"));
                launch(id);
            }
            final String[] r = MemberProcess.ready(ClusterConfig.nodeEndpointPort(id, BASE));
            if (r != null && "200".equals(r[0])) {
                return;
            }
            orders(100);
        }
        throw new AssertionError("member " + id + " is not ready: " + logs());
    }

    /** By one of the ways through an image, never from a full snapshot: nothing else shows that the images hold. */
    private void cameBackFromAnImage(final int id) throws Exception {
        final long path = metric(id, "match_restore_path");
        System.out.println("  member " + id + " came back by path " + path);
        assertTrue("member " + id + " came back by path " + path + ": " + logs(), path > 1);
    }

    /** Every member writes stubs: the newest snapshot of each one has its state in the images only. */
    private void awaitStubs() throws Exception {
        final long deadline = System.nanoTime() + 180_000_000_000L;
        while (IntStream.range(0, processes.length).anyMatch(i -> metric(i, "snapshot_full_fallback") != 0)) {
            assertTrue("the members write stubs again: " + logs(), System.nanoTime() < deadline);
            orders(200);
        }
    }

    /** Both followers hold a pair of equal images above {@code position}; returns the newest such position. */
    private long awaitPairAbove(final long position) throws Exception {
        final long deadline = System.nanoTime() + 90_000_000_000L;
        while (System.nanoTime() < deadline) {
            final int leader = leader();
            final long[] anchors = IntStream.range(0, processes.length).filter(i -> i != leader)
                    .mapToLong(i -> metric(i, "shadow_attested_anchor_position")).toArray();
            if (anchors[0] > position && anchors[1] > position) {
                return Math.min(anchors[0], anchors[1]);
            }
            orders(200);
        }
        throw new AssertionError("no pair above " + position + ": " + logs());
    }

    @Test(timeout = 1_500_000)
    public void killedAtAnyMomentEveryMemberComesBackAndNoRecordIsMissing() throws Exception {
        final long seed = Long.getLong("match.shadow.kill.seed", System.nanoTime());
        System.out.println("seed " + seed);
        final Random random = new Random(seed);
        try (MeClusterHarness harness = new MeClusterHarness(BASE, "shadow-kill")) {
            h = harness;
            for (int i = 0; i < processes.length; i++) {
                launch(i);
                h.members[i].live = true; // the client connects to all three
            }
            try {
                try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
                    assertTrue(MeClusterHarness.offer(admin, BehaviourTwoLog.engineConfig(1, 2, GENESIS, 15, 100_000),
                            10_000) > 0);
                    MeClusterHarness.await(admin, () -> false, 500);
                }
                client = h.connect();
                for (int i = 0; i < processes.length; i++) {
                    awaitReady(i);
                }
                long pair = awaitPairAbove(0);
                for (int kill = 0; kill < KILLS; kill++) {
                    final int leader = leader();
                    final List<Integer> victims = new ArrayList<>();
                    if (kill % 3 == 0) {
                        victims.add((leader + 1 + random.nextInt(2)) % 3);
                    } else if (kill % 3 == 1) {
                        victims.add(leader);
                    } else {
                        victims.add((leader + 1) % 3);
                        victims.add((leader + 2) % 3);
                    }
                    awaitStubs();
                    orders(random.nextInt(900));
                    for (final int v : victims) {
                        processes[v].close(); // SIGKILL
                    }
                    System.out.println("kill " + kill + ": members " + victims + ", leader was " + leader);
                    orders(random.nextInt(2_000));
                    for (final int v : victims) {
                        launch(v);
                    }
                    for (int i = 0; i < processes.length; i++) {
                        awaitReady(i);
                    }
                    for (final int v : victims) {
                        cameBackFromAnImage(v);
                    }
                    pair = awaitPairAbove(pair);
                }
                for (int i = 0; i < processes.length; i++) {
                    assertEquals("no image differs on member " + i, 0,
                            metrics(i).lines().filter(l -> l.startsWith("match_restore_conflict_total")
                                    && !l.endsWith(" 0")).count());
                }
            } finally {
                org.agrona.CloseHelper.quietClose(client);
                for (final MemberProcess p : processes) {
                    if (p != null) {
                        p.close();
                    }
                }
            }
            Thread.sleep(11_000); // the archive of a killed process looks alive for 10 s, and does not open before
            assertJournals();
        }
    }

    /**
     * Every member's journal: each number from 1 on, once or more with the same bytes, and the same on every member. A
     * run writes millions of records, so a hash stands for the bytes of each: three journals of bytes need more than 2 GB.
     */
    private void assertJournals() {
        final List<Long2LongHashMap> journals = new ArrayList<>();
        for (int id = 0; id < processes.length; id++) {
            final Long2LongHashMap journal = journal(id);
            assertTrue("member " + id + " wrote records", journal.size() > 1_000);
            for (long seq = 1; seq <= journal.size(); seq++) {
                assertTrue("member " + id + " has record " + seq, journal.get(seq) != NO_RECORD);
            }
            journals.add(journal);
        }
        final long common = journals.stream().mapToLong(Long2LongHashMap::size).min().orElseThrow();
        for (long seq = 1; seq <= common; seq++) {
            assertEquals("record " + seq, journals.get(0).get(seq), journals.get(1).get(seq));
            assertEquals("record " + seq, journals.get(0).get(seq), journals.get(2).get(seq));
        }
        System.out.println("journals equal up to " + common);
    }

    /** The first 8 bytes of the record's SHA-256, never {@link #NO_RECORD}. */
    private static long hash(final byte[] record) {
        try {
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(record)).getLong() | 1;
        } catch (final NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private Long2LongHashMap journal(final int id) {
        final File[] dirs = journalRoot(id).listFiles(File::isDirectory);
        assertTrue("one journal under " + journalRoot(id), dirs != null && dirs.length == 1);
        final String aeronDir = new File(h.root, "read" + id).getAbsolutePath();
        final Long2LongHashMap records = new Long2LongHashMap(NO_RECORD);
        try (ArchivingMediaDriver ignored = ArchivingMediaDriver.launch(new MediaDriver.Context()
                        .aeronDirectoryName(aeronDir).dirDeleteOnStart(true).dirDeleteOnShutdown(true)
                        .threadingMode(ThreadingMode.SHARED), new Archive.Context().aeronDirectoryName(aeronDir)
                        .archiveDir(archiveDir(dirs[0])).threadingMode(ArchiveThreadingMode.SHARED)
                        .controlChannel("aeron:udp?endpoint=localhost:0").replicationChannel("aeron:udp?endpoint=localhost:0"));
             AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeronDirectoryName(aeronDir)
                     .controlRequestChannel("aeron:ipc").controlResponseChannel("aeron:ipc"))) {
            final List<long[]> recordings = new ArrayList<>();
            archive.listRecordings(0, 10_000, (cs, corr, rec, startTs, stopTs, start, stop, initial, segment, term, mtu,
                                               session, stream, stripped, original, source) -> {
                if (stream == InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID && stop > start) {
                    recordings.add(new long[] {rec, start, stop});
                }
            });
            for (final long[] r : recordings) {
                try (Subscription replay = archive.replay(r[0], r[1], r[2] - r[1], "aeron:ipc", 7_777)) {
                    final long deadline = System.nanoTime() + 60_000_000_000L;
                    final long[] position = {r[1]};
                    final io.aeron.FragmentAssembler assembler = new io.aeron.FragmentAssembler(
                            (buffer, offset, length, header) -> {
                        final byte[] record = new byte[length];
                        buffer.getBytes(offset, record);
                        final long hash = hash(record);
                        final long before = records.put(buffer.getLong(offset + 8, ByteOrder.LITTLE_ENDIAN), hash);
                        if (before != NO_RECORD) {
                            assertEquals("member " + id + ": two records of one number", before, hash);
                        }
                        position[0] = header.position();
                    });
                    while (position[0] < r[2]) {
                        if (replay.poll(assembler, 100) == 0) {
                            if (replay.imageCount() == 1 && replay.imageAtIndex(0).isEndOfStream()) {
                                break;
                            }
                            assertTrue("replay of recording " + r[0], System.nanoTime() < deadline);
                            Thread.onSpinWait();
                        }
                    }
                }
            }
        }
        return records;
    }

    private static File archiveDir(final File dir) {
        final File nested = new File(dir, "archive");
        return nested.isDirectory() ? nested : dir;
    }
}

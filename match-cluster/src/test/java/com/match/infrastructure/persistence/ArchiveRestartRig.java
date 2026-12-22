// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.InfrastructureConstants;
import com.match.infrastructure.journal.MeJournalArchiveReader;
import com.openexchange.cluster.ClusterPorts;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Test rig of the archive restart stories: a three-member cluster whose members 0 and 1 run in this JVM
 * ({@link MeClusterHarness}, member 0 the appointed leader) and whose member 2 is a production process
 * ({@link MemberProcess}, embedded or external driver) with its settlement journal on. Member 2 is killed with SIGKILL,
 * its files are edited while it is down, and it is started again on the same directories.
 */
final class ArchiveRestartRig implements AutoCloseable {

    static final int VICTIM = 2;

    final MeClusterHarness h;
    final MemberProcess.Driver mode;
    final File victimDir;
    final File journalRoot;
    private final List<AutoCloseable> closeables = new ArrayList<>();
    MemberProcess victim;
    private long nextId = 40_001;
    final List<Long> sent = new ArrayList<>();
    private int runs;

    ArchiveRestartRig(final int portBase, final String name, final MemberProcess.Driver mode) {
        this.mode = mode;
        this.h = new MeClusterHarness(portBase, name + "-" + mode);
        this.victimDir = h.members[VICTIM].baseDir();
        this.journalRoot = new File(h.root, "victim-journal");
        h.afterConfig = m -> m.cfg.consensusModuleContext().appointedLeaderId(0);
    }

    int endpointPort() {
        return h.portBase + VICTIM * ClusterPorts.SHARED_HOST_STRIDE + ClusterPorts.NODE_ENDPOINT_OFFSET;
    }

    int journalControlPort() {
        return ClusterPorts.port(VICTIM, h.portBase, InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET,
                ClusterPorts.SHARED_HOST_STRIDE);
    }

    File archiveDir() {
        return ArchiveFiles.archiveDir(victimDir);
    }

    /** Members 0 and 1 in this JVM, member 2 as a process; waits for a leader and member 2's {@code /ready}. */
    void start() throws Exception {
        h.members[0].start();
        h.members[1].start();
        h.awaitLeader(null, 30_000);
        launchVictim();
        victim.awaitReady(endpointPort(), 90_000);
    }

    /** Start member 2's process on its directories (a new process run). */
    MemberProcess launchVictim() throws Exception {
        final Path work = Files.createTempDirectory("archive-restart-" + mode + "-" + (runs++) + "-");
        final Map<String, String> env = new HashMap<>(MemberProcess.joiningEnv(h, VICTIM));
        env.put("SETTLEMENT_JOURNAL_ENABLED", "true");
        env.put("SETTLEMENT_JOURNAL_DIR", journalRoot.getAbsolutePath());
        env.put("SETTLEMENT_JOURNAL_READER_KEY_IDS", TestAuth.JOURNAL_READER_KEY_IDS);
        env.put("SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS", TestAuth.JOURNAL_BRIDGE_KEY_IDS);
        victim = MemberProcess.launch(work, mode, MatchMemberCompat.current(), env,
                List.of("-Daeron.cluster.appointed.leader.id=0"));
        closeables.add(() -> org.agrona.IoUtil.delete(work.toFile(), true));
        closeables.add(victim);
        return victim;
    }

    /** SIGKILL member 2 (and its driver process in external mode): nothing is flushed or closed. */
    void killVictim() throws Exception {
        victim.close();
    }

    /** The engine config, then {@code orders} orders; every one has an outcome on the in-process members. */
    void configure() throws Exception {
        try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
            assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, 13, 1_000), 10_000) > 0);
            assertTrue(MeClusterHarness.await(admin, () -> h.engineConfigRecords.get() >= 2, 20_000));
        }
    }

    void load(final int orders) throws Exception {
        try (AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
            final List<Long> ids = new ArrayList<>();
            for (int i = 0; i < orders; i++) {
                final long id = nextId++;
                ids.add(id);
                sent.add(id);
                assertTrue(MeClusterHarness.offer(forwarder,
                        create(id, 0, 100 + (id % 7), (int)(id % 2), 59_000 + (id % 5) * 10, 1 + id % 3), 10_000) > 0);
            }
            assertTrue("every order has an outcome", MeClusterHarness.await(forwarder,
                    () -> ids.stream().allMatch(id -> h.outcomes.containsKey(MeClusterHarness.key(id, 0))), 60_000));
            assertTrue(h.awaitQuiescence(forwarder, 30_000));
        }
    }

    /** Member 2's {@code /metrics} body (fails when it does not answer). */
    String victimMetrics() {
        final String[] r = ArchiveFiles.get(endpointPort(), "/metrics");
        assertNotNull("member 2 /metrics answers", r);
        assertEquals("member 2 /metrics status", "200", r[0]);
        return r[1];
    }

    String victimHealth() {
        final String[] r = ArchiveFiles.get(endpointPort(), "/health");
        assertNotNull("member 2 /health answers", r);
        return r[1];
    }

    /** Member 2 applied the log as far as both in-process members (their {@code match_log_position} equal its). */
    void awaitVictimCaughtUp() throws Exception {
        try (AeronCluster client = h.connect(ClusterSessionClass.ADMIN)) {
            final long[] seen = new long[3];
            assertTrue("member 2 applied the log as far as members 0 and 1", MeClusterHarness.await(client, () -> {
                final String[] r = ArchiveFiles.get(endpointPort(), "/metrics");
                if (r == null || !"200".equals(r[0])) {
                    return false;
                }
                seen[0] = ArchiveFiles.series(h.members[0].metrics(), "match_log_position");
                seen[1] = ArchiveFiles.series(h.members[1].metrics(), "match_log_position");
                seen[2] = ArchiveFiles.series(r[1], "match_log_position");
                return seen[0] > 0 && seen[0] == seen[1] && seen[1] == seen[2];
            }, 60_000));
        }
    }

    /**
     * The equal-state checks: a snapshot at one log position has the same state hash on all three members; the log
     * recordings hold the same bytes up to the position all three applied; member 2's settlement journal is dense
     * from 1 to the last journalSeq the in-process members journaled.
     */
    void assertEqualState() throws Exception {
        awaitVictimCaughtUp();
        try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            final long before = leader.newestSnapshot();
            h.snapshot(leader, admin);
            final long[][] series = h.awaitSnapshotSeries(admin, before, 30_000);
            assertNotNull(series[0]);
            assertNotNull(series[1]);
            final long[] v = new long[2];
            assertTrue("member 2 renders the snapshot", MeClusterHarness.await(admin, () -> {
                final String[] r = ArchiveFiles.get(endpointPort(), "/metrics");
                if (r == null) {
                    return false;
                }
                final long[] s = MeClusterHarness.parseSnapshotSeries(r[1]);
                v[0] = s[0];
                v[1] = s[1];
                return s[0] == series[0][0];
            }, 30_000));
            assertEquals("member 1 snapshot position", series[0][0], series[1][0]);
            assertEquals("member 1 snapshot state hash", series[0][1], series[1][1]);
            assertEquals("member 2 snapshot position", series[0][0], v[0]);
            assertEquals("member 2 snapshot state hash", series[0][1], v[1]);
            assertTrue("a state hash was rendered", series[0][1] != -1);
        }
        final long applied = ArchiveFiles.series(victimMetrics(), "match_log_position");
        final File a0 = ArchiveFiles.archiveDir(h.members[0].baseDir());
        final byte[] leaderLog = ArchiveFiles.read(a0, ArchiveFiles.logRecordingId(h.members[0].baseDir()), 0, applied);
        final byte[] victimLog = ArchiveFiles.read(archiveDir(), ArchiveFiles.logRecordingId(victimDir), 0, applied);
        for (int i = 0; i < applied; i++) {
            if (leaderLog[i] != victimLog[i]) {
                throw new AssertionError("log bytes differ between member 0 and member 2 at position " + i
                        + " (applied " + applied + ")");
            }
        }
        final long journaled = h.members[0].lastJournalSeq.get();
        final List<MeJournalArchiveReader.Recording> recordings =
                new MeJournalArchiveReader(h.clientDirectory()).read(journalControlPort());
        final TreeSet<Long> seqs = new TreeSet<>();
        for (final MeJournalArchiveReader.Recording r : recordings) {
            for (final MeJournalArchiveReader.Frame f : r.frames()) {
                seqs.add(f.journalSeq());
            }
        }
        assertEquals("member 2's journal holds journalSeq 1.." + journaled + " (dense): " + seqs.size() + " distinct",
                journaled, seqs.size());
        assertEquals(1L, (long)seqs.first());
        assertEquals(journaled, (long)seqs.last());
        assertEquals("equal journals on the in-process members", 0, h.unionMismatches.get());
    }

    @Override
    public void close() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            try {
                closeables.get(i).close();
            } catch (final Exception e) {
                System.err.println("[ARCHIVE-RIG] close: " + e);
            }
        }
        h.close();
    }
}

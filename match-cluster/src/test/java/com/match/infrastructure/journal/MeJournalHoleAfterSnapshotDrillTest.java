// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.DurableOrderCommandEncoder;
import com.match.infrastructure.generated.EngineConfigEncoder;
import com.match.infrastructure.generated.EngineImpl;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.journal.MeJournalArchiveReader.Frame;
import com.match.infrastructure.journal.MeJournalArchiveReader.Recording;
import io.aeron.cluster.ClusterTool;
import io.aeron.cluster.RecordingLog;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Child-process drill: a journal that is behind at a snapshot. Three forked JVMs
 * run the production bootstrap ({@link MeJournalDrillNodeMain}) as a three-member behaviour-2
 * cluster with the settlement journal on. A follower's journal writer is held (drain gate) while
 * load flows, then the leader snapshots (drill A; also as part of a cluster shutdown). A follower that
 * completed that snapshot could never write the held records again: it must end itself without one, and
 * return with the whole dense sequence. The control (drill B) drains before the snapshot and is killed
 * after it, so the restart re-journals every entry above P byte for byte into a new recording and no
 * node has a hole.
 *
 * <p>Drill C holds the LEADER's writer until its small ring is full: the blocked leader must end itself, another
 * member must lead and take commands, and the member that returns must complete its journal from the log.</p>
 *
 * <p>Drills D to I are about the member archive, which records the cluster log: its recorder thread is suspended by
 * a debugger, what a write that never returns looks like from outside. A leader in that state must be replaced and a
 * follower must end, before its receiver window is full or after; a catch-up from far behind and an idle cluster must end nobody.</p>
 *
 * <p>Opt-in: {@code -Dmatch.drills=true}; run ALONE under {@code taskset -c 0-11} (dev-box rule).</p>
 */
public class MeJournalHoleAfterSnapshotDrillTest {

    private static final long G = 0x1234_5678_9ABC_DEF1L;
    private static final int NODES = 3;
    private static final int STRIDE = 100;
    private static final int CLIENT_FACING_OFFSET = 2;
    private static final long DRAIN_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(90);
    private static final long COMMAND_PACING_NS = TimeUnit.MILLISECONDS.toNanos(2); // about 500 commands/s

    private Path root;
    private File shmRoot;
    private int portBase;
    private final Process[] nodes = new Process[NODES];
    private final int[] starts = new int[NODES];
    private MediaDriver clientDriver;
    private io.aeron.cluster.client.AeronCluster client;
    private MeJournalArchiveReader reader;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Load load = new Load();
    private byte[] pending;
    private final StringBuilder log = new StringBuilder();

    @org.junit.Rule
    public final org.junit.rules.TestName drill = new org.junit.rules.TestName();

    @Before
    public void startCluster() throws Exception {
        Assume.assumeTrue("opt-in drill: -Dmatch.drills=true", Boolean.getBoolean("match.drills"));
        root = Files.createTempDirectory("s3drill");
        shmRoot = new File("/dev/shm/s3drill-" + UUID.randomUUID());
        assertTrue(shmRoot.mkdirs());
        portBase = 11_000 + ThreadLocalRandom.current().nextInt(0, 20) * 1_000;
        for (int i = 0; i < NODES; i++) {
            start(i);
        }
        clientDriver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .aeronDirectoryName(new File(shmRoot, "client").getAbsolutePath())
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(new SleepingMillisIdleStrategy(1)));
        reader = new MeJournalArchiveReader(clientDriver.aeronDirectoryName());
        awaitLeader();
        // The FRESH is ADMIN's (R2); the durable load is the FORWARDER's (R3).
        client = connectAs(com.openexchange.cluster.auth.ClusterSessionClass.ADMIN, ingress());
        send(engineConfigFresh());
        CloseHelper.quietClose(client);
        client = connectAs(com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER, ingress());
        awaitDrained(allNodes());
        note("cluster up: portBase=" + portBase + " root=" + root);
    }

    private String ingress() {
        final StringBuilder ingress = new StringBuilder();
        for (int i = 0; i < NODES; i++) {
            ingress.append(i).append("=localhost:").append(port(i, CLIENT_FACING_OFFSET)).append(i + 1 < NODES ? "," : "");
        }
        return ingress.toString();
    }

    @After
    public void stopCluster() {
        CloseHelper.quietClose(client);
        for (final Process p : nodes) {
            if (p != null) {
                p.destroyForcibly();
                try {
                    p.waitFor(30, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        CloseHelper.quietClose(clientDriver);
        if (log.length() > 0) {
            System.out.println(log);
        }
        if (shmRoot != null) {
            IoUtil.delete(shmRoot, true);
        }
        if (root != null && !Boolean.getBoolean("match.drills.keep")) {
            IoUtil.delete(root.toFile(), true);
        }
    }

    // ---------------------------------------------------------------- drill A

    @Test(timeout = 600_000)
    public void aMemberWithItsJournalBehindTakesNoSnapshotAndReturnsWithACompleteJournal() throws Exception {
        journalBehind(false);
    }

    /** As above with the snapshot of a cluster shutdown: every member stops, the one that is behind without a snapshot. */
    @Test(timeout = 600_000)
    public void aShutdownWithAJournalBehindLeavesNoSnapshotAndTheMemberReturnsComplete() throws Exception {
        journalBehind(true);
    }

    private void journalBehind(final boolean shutdown) throws Exception {
        final int victim = follower();
        // 1. Load, pause, drain; a = the victim's max seq.
        sendCommands(1_000);
        final long a = awaitDrained(allNodes());
        // 2. Hold the victim's writer; load; pause.
        final File hold = holdFile(victim);
        assertTrue(hold.createNewFile());
        sendCommands(400);
        assertEquals("the victim's ring never back-pressured", 0L,
                metric(victim, "match_journal_ring_backpressure_events_total"));

        // 3. The snapshot. A victim that completes it with records missing is the fault: killed as a crash would.
        final int leader = leader();
        final int survivor = NODES - victim - leader;
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        final PrintStream to = new PrintStream(text);
        final long t0 = System.nanoTime();
        assertTrue("ClusterTool on leader " + leader + ": " + text, shutdown
                ? ClusterTool.shutdown(clusterDir(leader), to) : ClusterTool.snapshot(clusterDir(leader), to));
        while (nodes[victim].isAlive() && snapshotPositions(victim).isEmpty()
                && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(90)) {
            if (!shutdown) {
                client.sendKeepAlive();
                client.pollEgress();
            }
            sleep(20);
        }
        final long exitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        final TreeSet<Long> taken = snapshotPositions(victim);
        final boolean ended = !nodes[victim].isAlive();
        final int exit = ended ? nodes[victim].exitValue() : kill(victim);
        nodes[victim] = null;
        final String out = Files.readString(root.resolve("node" + victim + "-run0.out"));
        note("drill A: victim=" + victim + " a=" + a + (ended ? " ended itself" : " killed") + " after " + exitMs
                + " ms, exit " + exit + ", snapshots " + taken);
        assertEquals("the survivors took the snapshot", 1, snapshotPositions(survivor).size());

        // 4. A restart with the writer still held replays the same snapshot from the log, its ring behind again.
        if (ended && !shutdown) {
            restartAfterMarkFilesExpire(victim);
            assertTrue("the replayed snapshot waits too, and ends the member", awaitExit(victim, 90));
            assertEquals("the lifecycle's fatal exit", 1, nodes[victim].exitValue());
            nodes[victim] = null;
            assertTrue("the replayed snapshot's own text", Files.readString(root.resolve("node" + victim + "-run1.out"))
                    .contains("SETTLEMENT JOURNAL STUCK AT A SNAPSHOT"));
            assertEquals("no snapshot from the replay", new TreeSet<Long>(), snapshotPositions(victim));
        }

        // 5. Restart without the hold; load; pause; drain.
        assertTrue(hold.delete());
        if (shutdown) {
            CloseHelper.quietClose(client);
            for (int i = 0; i < NODES; i++) {
                if (nodes[i] != null) {
                    assertTrue("member " + i + " stops", awaitExit(i, 60));
                    nodes[i] = null;
                }
            }
            sleep(15_000); // mark files, as in restartAfterMarkFilesExpire
            for (int i = 0; i < NODES; i++) {
                start(i);
            }
            awaitLeader();
            client = connectAs(com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER, ingress());
        } else {
            restartAfterMarkFilesExpire(victim);
        }
        sendCommands(300);
        final long s = awaitDrained(allNodes());

        // 6. Every member holds every record, the victim with the survivors' bytes.
        final Map<Integer, List<Recording>> journals = readAll();
        final TreeMap<Long, Frame> want = bySeq(journals.get(survivor));
        assertEquals("the survivor holds 1..S", range(1, s), new TreeSet<>(want.keySet()));
        final TreeMap<Long, Frame> got = bySeq(journals.get(victim));
        for (final Frame f : got.values()) {
            assertArrayEquals("victim frame of seq " + f.journalSeq(), want.get(f.journalSeq()).bytes(), f.bytes());
        }
        final TreeSet<Long> missing = range(1, s);
        missing.removeAll(got.keySet());
        assertTrue("records missing for good in the journal of member " + victim + " after its snapshot at " + taken
                + ": " + missing.size() + (missing.isEmpty() ? "" : " [" + missing.first() + ", " + missing.last() + "]"),
                missing.isEmpty());
        assertEquals("no snapshot was left behind", new TreeSet<Long>(), taken);
        assertEquals("the lifecycle's fatal exit", 1, exit);
        assertTrue("the journal's own text", out.contains("SETTLEMENT JOURNAL STUCK AT A SNAPSHOT"));
        assertTrue("not before the limit: " + exitMs, exitMs >= 29_000);
        note("drill A: S=" + s + " dense and equal on the member that was behind; "
                + (shutdown ? "shutdown" : "snapshot"));
    }

    private boolean awaitExit(final int node, final int seconds) {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (nodes[node].isAlive() && System.nanoTime() < until) {
            if (!client.isClosed()) {
                client.sendKeepAlive();
                client.pollEgress();
            }
            sleep(100);
        }
        return !nodes[node].isAlive();
    }

    private static TreeMap<Long, Frame> bySeq(final List<Recording> recordings) {
        final TreeMap<Long, Frame> out = new TreeMap<>();
        for (final Recording r : recordings) {
            for (final Frame f : r.frames()) {
                final Frame prior = out.put(f.journalSeq(), f);
                if (prior != null) {
                    assertArrayEquals("duplicate seq " + f.journalSeq(), prior.bytes(), f.bytes());
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- drill B (control)

    @Test(timeout = 600_000)
    public void drainedRingLeavesNoHoleAndReplayReJournalsByteForByte() throws Exception {
        final int victim = follower();
        // 1. Load, pause, drain (the gate is never held).
        sendCommands(1_000);
        awaitDrained(allNodes());
        // 2. Snapshot at P and the victim's recording-log entry.
        final long p = snapshotAndAwaitVictimEntry(victim);
        // 3. N = 300 above P, pause, drain: every entry above P is in the victim's archive.
        sendCommands(300);
        final long s = awaitDrained(allNodes());
        // 4. Checks, kill -9, restart; it replays from P and re-journals into a new recording.
        assertEquals(0L, metric(victim, "match_journal_ring_backpressure_events_total"));
        assertEquals("exactly one snapshot since the run began", 1, snapshotPositions(victim).size());
        final int exit = kill(victim);
        assertEquals("SIGKILL", 137, exit);
        restartAfterMarkFilesExpire(victim);
        assertEquals("no new seq after the restart (no load)", s, awaitDrained(allNodes()));

        // 5. No hole anywhere; the duplicated set is exactly the seqs above P, byte for byte.
        final Map<Integer, List<Recording>> journals = readAll();
        final TreeMap<Long, Frame> survivor = assertSurvivorsDenseAndEqual(journals, victim, s);
        final TreeSet<Long> aboveP = new TreeSet<>();
        for (final Frame f : survivor.values()) {
            if (f.egressSeq() > p) {
                aboveP.add(f.journalSeq());
            }
        }
        final List<Recording> victimRecordings = journals.get(victim);
        assertEquals("the restart opened a new recording", 2, victimRecordings.size());
        final Map<Long, List<Frame>> bySeq = new HashMap<>();
        for (final Recording r : victimRecordings) {
            for (final Frame f : r.frames()) {
                bySeq.computeIfAbsent(f.journalSeq(), k -> new ArrayList<>()).add(f);
            }
        }
        final TreeSet<Long> twice = new TreeSet<>();
        for (final Map.Entry<Long, List<Frame>> e : bySeq.entrySet()) {
            assertTrue("seq " + e.getKey() + " held at most twice", e.getValue().size() <= 2);
            if (e.getValue().size() == 2) {
                twice.add(e.getKey());
                assertTrue("one copy in each recording", e.getValue().get(0).recordingId() != e.getValue().get(1).recordingId());
            }
            for (final Frame f : e.getValue()) {
                assertArrayEquals("seq " + e.getKey() + " byte-identical in R1, R2 and on the survivors",
                        survivor.get(e.getKey()).bytes(), f.bytes());
            }
        }
        note("drill B: victim=" + victim + " P=" + p + " S=" + s + " duplicated=" + twice.size()
                + (twice.isEmpty() ? "" : " [" + twice.first() + ", " + twice.last() + "]")
                + " victim recordings=" + recordingIds(victimRecordings));
        assertEquals("no hole on the victim", range(1, s), new TreeSet<>(bySeq.keySet()));
        assertEquals("duplicated set == the seqs with egressSeq > P written before the kill", aboveP, twice);
        assertTrue("non-vacuous: at least 200 duplicated seqs (" + twice.size() + ")", twice.size() >= 200);
    }

    /** Snapshot at the head, every member restarted, no order: the new recordings are empty and say where they start. */
    @Test(timeout = 600_000)
    public void aRestartWithoutOrdersNamesWhereTheEmptyRecordingStarts() throws Exception {
        sendCommands(200);
        final long s = awaitDrained(allNodes());
        for (final int i : allNodes()) {
            final Recording first = reader.read(port(i, InfrastructureConstantsAccess.JOURNAL_OFFSET)).get(0);
            assertEquals("no genesis when it was opened", 0, first.genesisId());
            assertEquals(1, first.firstSeq());
        }
        snapshotAndAwaitVictimEntry(leader());
        for (final int i : allNodes()) {
            snapshotAwait(i);
        }
        for (final int i : allNodes()) {
            kill(i);
        }
        sleep(15_000); // mark files, as in restartAfterMarkFilesExpire
        final long t0 = System.nanoTime();
        for (final int i : allNodes()) {
            start(i);
        }
        for (final int i : allNodes()) {
            while (status(i, "/ready") != 200) {
                assertTrue("member " + i + " ready" , msSince(t0) < DRAIN_TIMEOUT_MS);
                sleep(100);
            }
        }
        final long readyMs = msSince(t0);
        for (final int i : allNodes()) {
            final List<Recording> of = reader.read(port(i, InfrastructureConstantsAccess.JOURNAL_OFFSET));
            final Recording newest = of.get(of.size() - 1);
            assertEquals("the restart opened its own", 2, of.size());
            assertEquals("empty", 0, newest.frames().size());
            assertEquals("the number after the snapshot's last", s + 1, newest.firstSeq());
            assertEquals(G, newest.genesisId());
        }
        note("empty recordings named from " + (s + 1) + "; all ready " + readyMs + " ms after the start");
        everybodyReturns();
    }

    /**
     * A member gets a peer's cluster and archive folders, twice from the same peer. With its old journal left in place
     * it refuses to run; with the journal set aside it runs and journals from the snapshot on.
     */
    @Test(timeout = 900_000)
    public void aReseededMemberRunsOnlyWithoutItsOldJournal() throws Exception {
        final int victim = follower();
        final int peer = NODES - victim - leader();
        for (int round = 1; round <= 2; round++) {
            sendCommands(200);
            awaitDrained(allNodes());
            kill(victim);
            sendCommands(200);
            final long s = awaitDrained(survivors(victim));
            final long before = snapshotPositions(peer).isEmpty() ? -1 : snapshotPositions(peer).last();
            assertTrue(ClusterTool.snapshot(clusterDir(leader()), new PrintStream(new ByteArrayOutputStream())));
            final long t0 = System.nanoTime();
            while (snapshotPositions(peer).isEmpty() || snapshotPositions(peer).last() == before) {
                assertTrue("the peer has the snapshot", msSince(t0) < DRAIN_TIMEOUT_MS);
                sleep(50);
            }
            sendCommands(100);
            awaitDrained(survivors(victim));
            CloseHelper.quietClose(client);
            kill(peer);
            for (final String folder : new String[] {"cluster", "archive"}) {
                replace(new File(clusterDir(peer).getParentFile(), folder).toPath(),
                        new File(clusterDir(victim).getParentFile(), folder).toPath());
            }
            sleep(15_000); // mark files, as in restartAfterMarkFilesExpire
            start(peer);
            awaitLeader();
            client = connectAs(com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER, ingress());

            start(victim);
            assertTrue("round " + round + ": the member runs on another state's journal", awaitExit(victim, 60));
            assertEquals("never restarted by the units", 78, nodes[victim].exitValue());
            final String out = Files.readString(root.resolve("node" + victim + "-run" + (starts[victim] - 1) + ".out"));
            assertTrue(out, out.contains("SETTLEMENT JOURNAL REFUSED reason=") && out.contains("do not delete it"));
            nodes[victim] = null;

            final Path journal = root.resolve("journal" + victim).resolve("node" + victim);
            Files.move(journal, journal.resolveSibling("node" + victim + ".aside-" + round));
            restartAfterMarkFilesExpire(victim);
            sendCommands(100);
            final long end = awaitDrained(allNodes());
            final List<Recording> own = reader.read(port(victim, InfrastructureConstantsAccess.JOURNAL_OFFSET));
            assertEquals("one recording, named from the snapshot on", List.of(s + 1),
                    own.stream().map(Recording::firstSeq).toList());
            assertEquals(range(s + 1, end), new TreeSet<>(bySeq(own).keySet()));

            kill(victim);
            restartAfterMarkFilesExpire(victim);
            awaitDrained(allNodes());
            note("reseed round " + round + " from member " + peer + ": member " + victim + " refused with 78 beside its old"
                    + " journal, without it journals " + (s + 1) + ".." + end + " and restarts");
        }
    }

    /** What a reseed copies: everything but the files that say which member this is, and locks. */
    private static void replace(final Path from, final Path to) throws IOException {
        try (var files = Files.list(to)) {
            for (final Path f : files.toList()) {
                if (!ownFile(f)) {
                    IoUtil.delete(f.toFile(), false);
                }
            }
        }
        try (var files = Files.list(from)) {
            for (final Path f : files.toList()) {
                if (!ownFile(f) && Files.isRegularFile(f)) {
                    Files.copy(f, to.resolve(f.getFileName()));
                }
            }
        }
    }

    private static boolean ownFile(final Path f) {
        final String n = f.getFileName().toString();
        return n.startsWith("cluster-mark") && n.endsWith(".dat") || n.equals("node-state.dat")
                || n.equals("archive-mark.dat") || n.endsWith(".lck");
    }

    // ---------------------------------------------------------------- drill C

    @Test(timeout = 600_000)
    public void aLeaderWithAStuckJournalIsReplacedAndReturnsWithACompleteJournal() throws Exception {
        sendCommands(200);
        final long a = awaitDrained(allNodes());
        final int victim = leader();
        final File hold = holdFile(victim);
        assertTrue(hold.createNewFile());
        final long t0 = System.nanoTime();
        sendCommands(1_000); // more than the ring holds
        // the member that never ends is the fault: it leads on, and no command is applied by it
        String at15s = null;
        while (nodes[victim].isAlive() && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(90)) {
            client.sendKeepAlive();
            client.pollEgress();
            if (at15s == null && System.nanoTime() - t0 > TimeUnit.SECONDS.toNanos(15)) {
                at15s = "role " + metric(victim, "match_cluster_role") + ", /health " + status(victim, "/health")
                        + ", /ready " + status(victim, "/ready") + ", back pressure "
                        + metric(victim, "match_journal_ring_backpressure_events_total");
                note("drill C: 15 s into the stall: " + at15s);
            }
            sleep(200);
        }
        final long exitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        final String out = Files.readString(root.resolve("node" + victim + "-run0.out"));
        assertTrue("member alive with a stuck journal after " + exitMs + " ms: role "
                + metric(victim, "match_cluster_role") + ", /health " + status(victim, "/health") + ", /ready "
                + status(victim, "/ready"), !nodes[victim].isAlive());
        assertEquals("the lifecycle's fatal exit", 1, nodes[victim].exitValue());
        assertTrue("the journal's own text", out.contains("SETTLEMENT JOURNAL STUCK"));
        nodes[victim] = null;
        awaitLeader();
        final int now = leader();
        final long led = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        sendCommands(300);
        final long without = awaitDrained(survivors(victim));
        assertTrue("the exchange went on: " + a + " -> " + without, without > a + 1_000);

        assertTrue(hold.delete());
        restartAfterMarkFilesExpire(victim); // its replay is more than the ring holds
        final long s = awaitDrained(allNodes());
        final Map<Integer, List<Recording>> journals = readAll();
        final TreeMap<Long, Frame> survivor = assertSurvivorsDenseAndEqual(journals, victim, s);
        final TreeSet<Long> held = new TreeSet<>();
        for (final Recording r : journals.get(victim)) {
            for (final Frame f : r.frames()) {
                held.add(f.journalSeq());
                assertArrayEquals("victim frame of seq " + f.journalSeq() + " equals the survivors'",
                        survivor.get(f.journalSeq()).bytes(), f.bytes());
            }
        }
        assertEquals("the returned member's journal is complete", range(1, s), held);
        assertTrue("its replay ended nothing", !Files.readString(root.resolve("node" + victim + "-run1.out"))
                .contains("JOURNAL STUCK"));
        note("drill C: leader " + victim + " exited 1 after " + exitMs + " ms, member " + now + " leading at " + led
                + " ms; journal 1.." + a + " before, 1.." + without + " without it, 1.." + s
                + " dense and equal on every member; victim recordings=" + recordingIds(journals.get(victim)));
    }

    // ---------------------------------------------------------------- drills D to I: the member archive

    private static final String STALLED = "match_cluster_log_recording_stalled_seconds";
    private static final long HOLD_MS = 90_000;

    @Test(timeout = 600_000)
    public void aLeaderWhoseArchiveRecordsNothingIsReplaced() throws Exception {
        sendCommands(200);
        final long a = awaitDrained(allNodes());
        final int victim = leader();
        final int other = follower();
        final RecorderHold hold = new RecorderHold(jdwpPort(victim));
        final long t0 = System.nanoTime();
        final List<Long> stalled = new ArrayList<>();
        long taken = 0;
        long nextLook = 10_000;
        byte[] frame = load.next();
        while (nodes[victim].isAlive() && msSince(t0) < HOLD_MS) {
            client.sendKeepAlive();
            client.pollEgress();
            if (client.offer(new UnsafeBuffer(frame), 0, frame.length) > 0) {
                frame = load.next();
                taken++;
            }
            sleep(10);
            if (msSince(t0) >= nextLook) {
                nextLook += 10_000;
                stalled.add(metric(victim, STALLED));
                final StringBuilder at = new StringBuilder().append(msSince(t0) / 1_000).append(" s: commands taken ")
                        .append(taken);
                for (final int i : allNodes()) {
                    at.append(" | member ").append(i).append(i == victim ? " (held)" : "").append(" role ")
                            .append(metric(i, "match_cluster_role")).append(" journaled ")
                            .append(metric(i, "match_engine_next_journal_seq") - 1 - a).append(" stalled ")
                            .append(metric(i, STALLED)).append(" /health ").append(status(i, "/health"))
                            .append(" /ready ").append(readiness(i));
                }
                note("drill D: " + at);
            }
        }
        final long exitMs = msSince(t0);
        assertTrue("the leader's archive recorded nothing for " + exitMs + " ms and it still runs: role "
                + metric(victim, "match_cluster_role") + ", commands taken " + taken + ", applied on member " + other + ": "
                + (metric(other, "match_engine_next_journal_seq") - 1 - a), !nodes[victim].isAlive());
        hold.close();
        assertStuckArchiveExit(victim, exitMs, 29_000, 45_000);
        assertTrue("the waiting time is on /metrics long before the exit: " + stalled,
                stalled.size() >= 2 && stalled.get(0) >= 5 && stalled.get(0) <= 10 && stalled.get(1) >= 15);
        nodes[victim] = null;
        awaitLeader();
        final long led = msSince(t0);
        final int now = leader();
        sendCommands(300);
        awaitDrained(survivors(victim));
        restartAfterMarkFilesExpire(victim);
        sendCommands(100);
        final long s = awaitDrained(allNodes());
        assertDenseAndEqual(victim, s);
        note("drill D: leader " + victim + " exited 1 after " + exitMs + " ms, member " + now + " leading at " + led
                + " ms; journal 1.." + s + " dense and equal on every member");
    }

    @Test(timeout = 600_000)
    public void aFollowerWhoseArchiveRecordsNothingEndsAndTheExchangeGoesOn() throws Exception {
        sendCommands(200);
        long before = awaitDrained(allNodes());
        final int victim = follower();
        final int leader = leader();
        final RecorderHold hold = new RecorderHold(jdwpPort(victim));
        final long t0 = System.nanoTime();
        final List<Long> stalledOnLeader = new ArrayList<>();
        long nextLook = 5_000;
        while (nodes[victim].isAlive() && msSince(t0) < HOLD_MS) {
            sendCommands(10);
            if (msSince(t0) >= nextLook) {
                nextLook += 5_000;
                final long at = metric(leader, "match_engine_next_journal_seq") - 1;
                assertTrue("the leader applied commands in these 5 s: " + before + " -> " + at, at > before + 100);
                stalledOnLeader.add(metric(leader, STALLED));
                before = at;
            }
        }
        final long exitMs = msSince(t0);
        assertTrue("the follower's archive recorded nothing for " + exitMs + " ms and it still runs",
                !nodes[victim].isAlive());
        hold.close();
        assertStuckArchiveExit(victim, exitMs, 9_000, 20_000);
        nodes[victim] = null;
        assertTrue("the leader's own archive records: " + stalledOnLeader,
                stalledOnLeader.stream().allMatch(v -> v == 0));
        assertEquals("no election", leader, leader());
        restartAfterMarkFilesExpire(victim);
        final long s = awaitDrained(allNodes());
        assertDenseAndEqual(victim, s);
        note("drill E: follower " + victim + " exited 1 after " + exitMs + " ms, the exchange went on to " + s
                + ", dense and equal on every member after its return");
    }

    /**
     * The log does not wait for its slowest follower: one that records nothing takes no more than its receiver window, and
     * the leader goes on without it. A 512 KiB window here, so that it is full in seconds and the follower loses the log.
     */
    @Test(timeout = 600_000)
    public void aFollowerWhoseArchiveRecordsNothingAndWhoseWindowIsFullHoldsNobodyAndEnds() throws Exception {
        sendCommands(200);
        final long a = awaitDrained(allNodes());
        final int victim = follower();
        final int leader = leader();
        final RecorderHold hold = new RecorderHold(jdwpPort(victim));
        final long t0 = System.nanoTime();
        final long logBefore = metric(leader, "match_log_position");
        assertTrue("the leader's log position is on /metrics: " + logBefore, logBefore > 0);
        long logAtExit = logBefore;
        long applied = a;
        long movedMs = 0;
        long stoodFromMs = 0;
        long stoodMs = 0;
        long exitMs = -1;
        long nextLook = 0;
        byte[] frame = load.next();
        int sessionsClosed = 0;
        // until 10 s after the member ended, or the hold is over
        while (msSince(t0) < (exitMs < 0 ? HOLD_MS : exitMs + 10_000)) {
            if (client.isClosed()) {
                // a standstill longer than the session timeout: the leader ends the session, a gateway connects again
                sessionsClosed++;
                note("drill G: the leader closed the client's session, seen at " + msSince(t0) + " ms");
                client = connectAs(com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER, ingress());
            }
            client.sendKeepAlive();
            client.pollEgress();
            if (client.offer(new UnsafeBuffer(frame), 0, frame.length) > 0) {
                frame = load.next();
            }
            sleep(2);
            if (exitMs < 0 && !nodes[victim].isAlive()) {
                exitMs = msSince(t0);
                logAtExit = metric(leader, "match_log_position");
            }
            if (msSince(t0) >= nextLook) {
                nextLook += 250;
                final long now = metric(leader, "match_engine_next_journal_seq") - 1;
                if (now > applied) {
                    if (msSince(t0) - movedMs > stoodMs) {
                        stoodMs = msSince(t0) - movedMs;
                        stoodFromMs = movedMs;
                    }
                    applied = now;
                    movedMs = msSince(t0);
                }
            }
        }
        assertTrue("the follower's archive recorded nothing for " + HOLD_MS + " ms, it still runs, and the leader last"
                + " applied a command at " + movedMs + " ms (" + (applied - a) + " in all)", exitMs >= 0);
        hold.close();
        note("drill G: follower " + victim + " exited 1 after " + exitMs + " ms; the leader applied nothing from "
                + stoodFromMs + " ms on for " + stoodMs + " ms at the longest, last at " + movedMs
                + " ms; the log grew " + (logAtExit - logBefore) + " bytes until the exit; sessions closed "
                + sessionsClosed);
        assertEquals("no session ends", 0, sessionsClosed);
        assertStuckArchiveExit(victim, exitMs, 9_000, 20_000);
        nodes[victim] = null;
        assertTrue("the log went past the window while the follower ran, or this shows nothing: "
                + (logAtExit - logBefore), logAtExit - logBefore > 2 * 512 * 1024);
        assertTrue("nobody waits for it: " + stoodMs, stoodMs < 2_000);
        assertTrue("the exchange goes on once the member ended: last applied at " + movedMs, movedMs > exitMs + 8_000);
        assertEquals("no election", leader, leader());
        restartAfterMarkFilesExpire(victim);
        final long s = awaitDrained(allNodes());
        assertDenseAndEqual(victim, s);
    }

    @Test(timeout = 600_000)
    public void aMemberThatCatchesUpAndAnIdleClusterEndNothing() throws Exception {
        final int victim = follower();
        kill(victim);
        sendCommands(10_000);
        restartAfterMarkFilesExpire(victim);
        final long s = awaitDrained(allNodes());
        CloseHelper.quietClose(client); // no keep-alive, no message: nothing is logged
        sleep(75_000);
        for (final int i : allNodes()) {
            assertTrue("member " + i + " runs", nodes[i].isAlive());
            assertEquals("nothing waits on member " + i, 0L, metric(i, STALLED));
            assertTrue("no word of a stuck archive on member " + i,
                    !Files.readString(root.resolve("node" + i + "-run" + (starts[i] - 1) + ".out"))
                            .contains("CLUSTER LOG RECORDING"));
        }
        note("drill F: member " + victim + " caught up " + s + " records and three members idled for 75 s, no exit");
    }

    /** The third member is away: nothing is committed without the held follower, so its exit would free nobody. */
    @Test(timeout = 600_000)
    public void aFollowerTheQuorumNeedsKeepsTheLongLimit() throws Exception {
        sendCommands(200);
        awaitDrained(allNodes());
        final int victim = follower();
        final int away = NODES - victim - leader();
        kill(away);
        sendCommands(100);
        final RecorderHold hold = new RecorderHold(jdwpPort(victim));
        final long t0 = System.nanoTime();
        while (nodes[victim].isAlive() && msSince(t0) < HOLD_MS) {
            offerOne();
            sleep(10);
        }
        final long exitMs = msSince(t0);
        assertTrue("it still runs after " + exitMs, !nodes[victim].isAlive());
        hold.close();
        assertStuckArchiveExit(victim, exitMs, 29_000, 45_000);
        note("drill H: the follower the quorum needs exited after " + exitMs + " ms");
        sleep(15_000); // mark files, as in restartAfterMarkFilesExpire
        start(victim);
        start(away);
        everybodyReturns();
    }

    /** A pause of 17 s ends a follower; restarted as the unit does it, it is back by itself. */
    @Test(timeout = 600_000)
    public void aFollowerThatEndedInALongPauseComesBackByItself() throws Exception {
        sendCommands(200);
        awaitDrained(allNodes());
        final int victim = follower();
        final RecorderHold hold = new RecorderHold(jdwpPort(victim));
        final long t0 = System.nanoTime();
        long restartMs = 2_000; // Restart=on-failure, RestartSec=2s, a backoff to 60 s
        long downSince = -1;
        boolean released = false;
        int again = 0;
        while (msSince(t0) < 17_000 || !nodes[victim].isAlive() || status(victim, "/ready") != 200) {
            assertTrue("back within 120 s, starts " + again, msSince(t0) < 120_000);
            if (!released && msSince(t0) >= 17_000) {
                hold.close();
                released = true;
            }
            offerOne();
            sleep(10);
            if (nodes[victim].isAlive()) {
                downSince = -1;
            } else if (downSince < 0) {
                downSince = msSince(t0);
            } else if (msSince(t0) - downSince >= restartMs) {
                start(victim);
                again++;
                restartMs = Math.min(60_000, restartMs * 2);
                downSince = -1;
            }
        }
        final long backMs = msSince(t0);
        assertTrue("it ended and was started again", again >= 1);
        everybodyReturns();
        note("drill I: after a 17 s pause the follower was ready at " + backMs + " ms, starts " + again);
    }

    /**
     * A member whose log is complete is never sent to repair (exit 78, no restart), however long it finds no quorum and
     * whoever leads afterwards. The limits are the tightest ones: one failed attempt, one second.
     */
    @Test(timeout = 600_000)
    public void aHealthyMemberIsNeverSentToRepairWhenTheQuorumChanges() throws Exception {
        sendCommands(500);
        awaitDrained(allNodes());
        final int healthy = follower();
        final int first = leader();
        final int second = NODES - healthy - first;
        kill(first);
        kill(second);
        CloseHelper.quietClose(client);
        final long t0 = System.nanoTime();
        while (msSince(t0) < 30_000) {
            assertTrue("the member left alone runs on, " + msSince(t0) + " ms", nodes[healthy].isAlive());
            sleep(100);
        }
        final String alone = Files.readString(root.resolve("node" + healthy + "-run" + (starts[healthy] - 1) + ".out"));
        assertTrue("it looked at the positions, or this shows nothing",
                alone.contains("catch-up watchdog: the leader's log was not joined for"));
        start(second);
        awaitLeader();
        start(first);
        everybodyReturns();
        final int next = leader(); // one more change, with the quorum kept
        kill(next);
        final int[] rest = survivors(next);
        final long t1 = System.nanoTime();
        while (metric(rest[0], "match_cluster_role") != 2 && metric(rest[1], "match_cluster_role") != 2) {
            assertTrue("a new leader within 60 s", msSince(t1) < 60_000);
            sleep(100);
        }
        final long electedMs = msSince(t1);
        CloseHelper.quietClose(client);
        sleep(15_000); // mark files, as in restartAfterMarkFilesExpire
        start(next);
        everybodyReturns();
        for (final int i : allNodes()) {
            for (int run = 0; run < starts[i]; run++) {
                assertTrue("member " + i + " was sent to repair in run " + run,
                        !Files.readString(root.resolve("node" + i + "-run" + run + ".out")).contains("needs repair"));
            }
        }
        assertEquals("the healthy member ran through or was the leader that ended", healthy == next ? 2 : 1,
                starts[healthy]);
        note("drill J: member " + healthy + " waited 30 s without a quorum, then followed member " + next
                + "; the next leader came after " + electedMs + " ms; nobody was sent to repair");
    }

    private void offerOne() {
        if (client.isClosed()) {
            return; // the session ran out in a standstill
        }
        client.sendKeepAlive();
        client.pollEgress();
        if (pending == null) {
            pending = load.next();
        }
        if (client.offer(new UnsafeBuffer(pending), 0, pending.length) > 0) {
            pending = null;
        }
    }

    private void everybodyReturns() throws Exception {
        CloseHelper.quietClose(client);
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        for (final int i : allNodes()) {
            while (status(i, "/ready") != 200) {
                assertTrue("member " + i + " ready", System.nanoTime() < until);
                sleep(200);
            }
        }
        client = connectAs(com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER, ingress());
        sendCommands(100);
        final long s = awaitDrained(allNodes());
        TreeMap<Long, Frame> first = null;
        for (final List<Recording> of : readAll().values()) { // a restarted member may hold a record twice
            final TreeMap<Long, Frame> got = bySeq(of);
            assertEquals("complete", range(1, s), new TreeSet<>(got.keySet()));
            if (first == null) {
                first = got;
            }
            for (final Frame f : got.values()) {
                assertArrayEquals("frame of seq " + f.journalSeq(), first.get(f.journalSeq()).bytes(), f.bytes());
            }
        }
    }

    private void assertStuckArchiveExit(final int victim, final long exitMs, final long fromMs,
                                        final long toMs) throws IOException {
        assertEquals("the lifecycle's fatal exit", 1, nodes[victim].exitValue());
        assertTrue("its own text", Files.readString(root.resolve("node" + victim + "-run0.out"))
                .contains("CLUSTER LOG RECORDING STUCK"));
        assertTrue("the limit of its role: " + exitMs, exitMs >= fromMs && exitMs < toMs);
    }

    /** Every member's journal holds 1..s, the victim's with the survivors' bytes. */
    private void assertDenseAndEqual(final int victim, final long s) {
        final Map<Integer, List<Recording>> journals = readAll();
        final TreeMap<Long, Frame> survivor = assertSurvivorsDenseAndEqual(journals, victim, s);
        final TreeMap<Long, Frame> got = bySeq(journals.get(victim));
        assertEquals("the returned member's journal is complete", range(1, s), new TreeSet<>(got.keySet()));
        got.forEach((seq, f) -> assertArrayEquals("frame of seq " + seq, survivor.get(seq).bytes(), f.bytes()));
    }

    private static int[] survivors(final int victim) {
        return java.util.stream.IntStream.range(0, NODES).filter(i -> i != victim).toArray();
    }

    private static long msSince(final long ns) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ns);
    }

    private boolean aboutTheMemberArchive() {
        return drill.getMethodName().contains("ArchiveRecordsNothing") || drill.getMethodName().contains("IdleCluster")
                || drill.getMethodName().contains("QuorumNeeds") || drill.getMethodName().contains("LongPause");
    }

    private int jdwpPort(final int node) {
        return port(node, 90);
    }

    /** Suspends the member archive's recorder thread, and no other thread, until closed. */
    private static final class RecorderHold implements AutoCloseable {
        private final com.sun.jdi.VirtualMachine vm;

        RecorderHold(final int port) throws Exception {
            final com.sun.jdi.connect.AttachingConnector connector = com.sun.jdi.Bootstrap.virtualMachineManager()
                    .attachingConnectors().stream().filter(c -> c.name().equals("com.sun.jdi.SocketAttach"))
                    .findFirst().orElseThrow();
            final Map<String, com.sun.jdi.connect.Connector.Argument> args = connector.defaultArguments();
            args.get("hostname").setValue("127.0.0.1");
            args.get("port").setValue(Integer.toString(port));
            vm = connector.attach(args);
            // the settlement journal's archive runs all its agents on one thread of another name
            final List<com.sun.jdi.ThreadReference> found = vm.allThreads().stream()
                    .filter(t -> t.name().contains("archive-recorder")).toList();
            assertEquals("one recorder thread: " + vm.allThreads(), 1, found.size());
            found.get(0).suspend();
            System.out.println("[DRILL] suspended " + found.get(0).name());
        }

        @Override
        public void close() {
            try {
                vm.dispose();
            } catch (final com.sun.jdi.VMDisconnectedException exited) {
                // the member is gone
            }
        }
    }

    // ---------------------------------------------------------------- assertions

    private TreeMap<Long, Frame> assertSurvivorsDenseAndEqual(final Map<Integer, List<Recording>> journals,
                                                            final int victim, final long s) {
        TreeMap<Long, Frame> first = null;
        for (int i = 0; i < NODES; i++) {
            if (i == victim) {
                continue;
            }
            final List<Frame> frames = new ArrayList<>();
            for (final Recording r : journals.get(i)) {
                frames.addAll(r.frames());
            }
            final TreeMap<Long, Frame> seqs = new TreeMap<>();
            for (int k = 0; k < frames.size(); k++) {
                final Frame f = frames.get(k);
                assertEquals("survivor " + i + " frame " + k + ": dense from 1 in order", k + 1L, f.journalSeq());
                assertEquals("survivor " + i + " frame " + k + ": meEpoch G", G, f.meEpoch());
                seqs.put(f.journalSeq(), f);
            }
            assertEquals("survivor " + i + ": dense 1..S", s, frames.size());
            if (first == null) {
                first = seqs;
            } else {
                for (final Map.Entry<Long, Frame> e : seqs.entrySet()) {
                    assertArrayEquals("survivors byte-equal at seq " + e.getKey(), first.get(e.getKey()).bytes(),
                            e.getValue().bytes());
                }
            }
        }
        assertNotNull(first);
        return first;
    }

    private static TreeSet<Long> range(final long fromInclusive, final long toInclusive) {
        final TreeSet<Long> out = new TreeSet<>();
        for (long v = fromInclusive; v <= toInclusive; v++) {
            out.add(v);
        }
        return out;
    }

    private static List<Long> recordingIds(final List<Recording> recordings) {
        final List<Long> out = new ArrayList<>();
        for (final Recording r : recordings) {
            out.add(r.recordingId());
        }
        return out;
    }

    // ---------------------------------------------------------------- the members

    private int port(final int node, final int offset) {
        return portBase + node * STRIDE + offset;
    }

    /** The child's computed node endpoint port: base + node x stride + the kit's endpoint offset. */
    private int metricsPort(final int node) {
        return portBase + node * STRIDE + com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET;
    }

    private File holdFile(final int node) {
        return root.resolve("hold-node" + node).toFile();
    }

    private File clusterDir(final int node) {
        return root.resolve("node" + node).resolve("cluster").toFile();
    }

    private int[] allNodes() {
        return new int[] {0, 1, 2};
    }

    private void start(final int node) throws IOException {
        final File java = new File(new File(System.getProperty("java.home"), "bin"), "java");
        final List<String> cmd = new ArrayList<>(Arrays.asList(java.getAbsolutePath(),
                "-Xmx768m", "-XX:ActiveProcessorCount=2",
                "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
                "--add-opens", "java.base/java.nio=ALL-UNNAMED",
                "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
                "--add-opens", "java.base/java.util.zip=ALL-UNNAMED",
                "-Daeron.dir=" + new File(shmRoot, "aeron").getAbsolutePath(),
                "-cp", System.getProperty("java.class.path"),
                MeJournalDrillNodeMain.class.getName(), holdFile(node).getAbsolutePath()));
        if (aboutTheMemberArchive()) {
            cmd.add(1, "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + jdwpPort(node));
        }
        final ProcessBuilder pb = new ProcessBuilder(cmd);
        final Map<String, String> env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("SETTLEMENT_JOURNAL_") || k.startsWith("SNAPSHOT_")
                || k.startsWith("TRANSPORT_") || k.startsWith("CLUSTER_") || k.startsWith("MATCH_")
                || k.equals("BASE_DIR") || k.equals("METRICS_PORT") || k.equals("AERON_DIR")
                || k.startsWith("ENGINE_") || k.startsWith("RETENTION_") || k.startsWith("JOURNAL_RETENTION_"));
        // the kit settings a member requires, at the deploy values; the drill's own over them
        env.putAll(com.match.KitTestSettings.childEnv());
        if (drill.getMethodName().contains("SentToRepair")) {
            env.put("ENGINE_CATCHUP_REFUSALS", "1");
            env.put("ENGINE_CATCHUP_REFUSAL_WAIT_MS", "1000");
        }
        env.put("CLUSTER_NODE", Integer.toString(node));
        env.put("CLUSTER_TIME_UNIT", "us");
        env.put("ME_AUTH_KEYS", com.match.infrastructure.persistence.TestAuth.KEYS); // Every node authenticates
        env.put("ME_AUTH_CREDENTIAL", com.match.infrastructure.persistence.TestAuth.MEMBER_CREDENTIAL);
        env.put("CLUSTER_ADDRESSES", "localhost,localhost,localhost");
        env.put("CLUSTER_PORT_BASE", Integer.toString(portBase));
        env.put("CLUSTER_PORT_STRIDE", Integer.toString(STRIDE));
        env.put("BASE_DIR", root.resolve("node" + node).toString());
        env.put("METRICS_PORT", Integer.toString(metricsPort(node)));
        env.put("SETTLEMENT_JOURNAL_ENABLED", "true");
        if (drill.getMethodName().startsWith("aLeaderWithAStuckJournal")) {
            env.put("SETTLEMENT_JOURNAL_RING_BYTES", "65536");
        }
        env.put("SETTLEMENT_JOURNAL_DIR", root.resolve("journal" + node).toString());
        env.put("SETTLEMENT_JOURNAL_READER_KEY_IDS",
                com.match.infrastructure.persistence.TestAuth.JOURNAL_READER_KEY_IDS);
        env.put("SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS",
                com.match.infrastructure.persistence.TestAuth.JOURNAL_BRIDGE_KEY_IDS);
        env.put("TRANSPORT_IDLE_MODE", "backoff");
        // dedicated, as in production, gives the member archive's recorder a thread of its own
        env.put("TRANSPORT_DRIVER_THREADING", aboutTheMemberArchive() ? "dedicated" : "shared");
        // the log's receiver window is half a term at most
        env.put("TRANSPORT_LOG_TERM_LENGTH", drill.getMethodName().contains("WindowIsFull") ? "1m" : "16m");
        env.put("TRANSPORT_SNAPSHOT_TERM_LENGTH", "8m");
        env.put("TRANSPORT_JOURNAL_TERM_LENGTH", "16m");
        env.put("SNAPSHOT_LOG_BYTES", "0");
        env.put("SNAPSHOT_INTERVAL_MINUTES", "0");
        final File out = root.resolve("node" + node + "-run" + (starts[node]++) + ".out").toFile();
        pb.redirectErrorStream(true).redirectOutput(out); // files, never pipes
        nodes[node] = pb.start();
    }

    /**
     * Restart on the same dirs once the killed process's archive and cluster mark files are no
     * longer "active": Aeron refuses a mark file whose activity timestamp is younger than its
     * 10 s liveness timeout, exactly as it would refuse an operator restarting too fast. The
     * client session is kept alive meanwhile.
     */
    private void restartAfterMarkFilesExpire(final int node) throws IOException {
        final long until = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(15);
        while (System.currentTimeMillis() < until) {
            client.sendKeepAlive();
            client.pollEgress();
            sleep(250);
        }
        start(node);
    }

    private int kill(final int node) throws InterruptedException {
        final Process p = nodes[node];
        p.destroyForcibly();
        assertTrue("victim did not die", p.waitFor(30, TimeUnit.SECONDS));
        nodes[node] = null;
        return p.exitValue();
    }

    private long metric(final int node, final String name) {
        try {
            final HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + metricsPort(node) + "/metrics"))
                    .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
            for (final String line : r.body().split("\n")) {
                if (line.startsWith(name + " ")) {
                    return (long) Double.parseDouble(line.substring(name.length() + 1).trim());
                }
            }
            return Long.MIN_VALUE;
        } catch (final IOException e) {
            return Long.MIN_VALUE;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The status of /ready, and why when it is not 200. */
    private String readiness(final int node) {
        try {
            final HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + metricsPort(node) + "/ready"))
                    .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? "200" : r.statusCode() + " (" + r.body().trim() + ")";
        } catch (final IOException e) {
            return "0";
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The status of an answer, 0 without one. */
    private int status(final int node, final String path) {
        try {
            return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + metricsPort(node) + path))
                    .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (final IOException e) {
            return 0;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void awaitLeader() {
        final long deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (int i = 0; i < NODES; i++) {
                if (metric(i, "match_cluster_role") == 2) {
                    return;
                }
            }
            sleep(200);
        }
        fail("no leader within " + DRAIN_TIMEOUT_MS + " ms");
    }

    private int leader() {
        for (int i = 0; i < NODES; i++) {
            if (nodes[i] != null && metric(i, "match_cluster_role") == 2) {
                return i;
            }
        }
        throw new AssertionError("no leader");
    }

    private int follower() {
        final int leader = leader();
        return leader == NODES - 1 ? 0 : leader + 1;
    }

    /**
     * "Drained": every member's journal max seq is equal and equals its
     * {@code match_engine_next_journal_seq - 1}, polled while the load is paused.
     */
    private long awaitDrained(final int... members) {
        final long deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS;
        String last = "";
        while (System.currentTimeMillis() < deadline) {
            client.sendKeepAlive();
            client.pollEgress();
            final long[] next = new long[NODES];
            final long[] max = new long[NODES];
            boolean ok = true;
            for (final int m : members) {
                if (nodes[m] == null || !nodes[m].isAlive()) {
                    throw new AssertionError("member " + m + " is not running (see node" + m + "-run*.out)");
                }
                next[m] = metric(m, "match_engine_next_journal_seq");
                try {
                    max[m] = MeJournalArchiveReader.maxSeq(reader.read(port(m, InfrastructureConstantsAccess.JOURNAL_OFFSET)));
                } catch (final RuntimeException e) {
                    max[m] = -1;
                }
                ok &= next[m] >= 2 && max[m] == next[m] - 1 && max[m] == max[members[0]];
            }
            last = "next=" + Arrays.toString(next) + " max=" + Arrays.toString(max);
            if (ok) {
                return max[members[0]];
            }
            sleep(250);
        }
        throw new AssertionError("not drained within " + DRAIN_TIMEOUT_MS + " ms: " + last);
    }

    private Map<Integer, List<Recording>> readAll() {
        final Map<Integer, List<Recording>> out = new HashMap<>();
        for (int i = 0; i < NODES; i++) {
            out.put(i, reader.read(port(i, InfrastructureConstantsAccess.JOURNAL_OFFSET)));
        }
        return out;
    }

    /** Distinct log positions of valid snapshot entries in the member's recording log. */
    private TreeSet<Long> snapshotPositions(final int node) {
        final TreeSet<Long> out = new TreeSet<>();
        try (RecordingLog recordingLog = new RecordingLog(clusterDir(node), false)) {
            for (final RecordingLog.Entry e : recordingLog.entries()) {
                if (e.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && e.isValid) {
                    out.add(e.logPosition);
                }
            }
        }
        return out;
    }

    private void snapshotAwait(final int node) {
        final long t0 = System.nanoTime();
        while (snapshotPositions(node).isEmpty()) {
            assertTrue("member " + node + " has the snapshot", msSince(t0) < DRAIN_TIMEOUT_MS);
            sleep(50);
        }
    }

    /** ClusterTool snapshot on the leader's cluster dir; P = the victim's service + CM snapshot entry. */
    private long snapshotAndAwaitVictimEntry(final int victim) {
        final int leader = leader();
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        final boolean toggled = ClusterTool.snapshot(clusterDir(leader), new PrintStream(text));
        assertTrue("ClusterTool snapshot on leader " + leader + ": " + text, toggled);
        final long deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            try (RecordingLog recordingLog = new RecordingLog(clusterDir(victim), false)) {
                boolean service = false;
                boolean consensus = false;
                long position = -1;
                for (final RecordingLog.Entry e : recordingLog.entries()) {
                    if (e.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && e.isValid) {
                        position = e.logPosition;
                        service |= e.serviceId == 0;
                        consensus |= e.serviceId == -1;
                    }
                }
                if (service && consensus) {
                    return position;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50)); // the kill follows within one poll
        }
        throw new AssertionError("victim " + victim + " recorded no snapshot entry");
    }

    private void note(final String line) {
        log.append("[DRILL] ").append(line).append('\n');
        System.out.println("[DRILL] " + line);
    }

    private static void sleep(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- the client load

    private io.aeron.cluster.client.AeronCluster connectAs(final com.openexchange.cluster.auth.ClusterSessionClass c,
                                                         final String ingress) {
        return io.aeron.cluster.client.AeronCluster.connect(new io.aeron.cluster.client.AeronCluster.Context()
                .credentialsSupplier(com.match.infrastructure.persistence.TestAuth.credentials(c))
                .aeronDirectoryName(clientDriver.aeronDirectoryName())
                .egressListener((sessionId, ts, buffer, offset, length, header) -> { })
                .egressChannel("aeron:udp?endpoint=localhost:0")
                .ingressChannel("aeron:udp")
                .ingressEndpoints(ingress)
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(10)));
    }

    private void send(final byte[] frame) {
        final UnsafeBuffer buffer = new UnsafeBuffer(frame);
        final long deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS;
        while (client.offer(buffer, 0, frame.length) < 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("ingress offer back-pressured for " + DRAIN_TIMEOUT_MS + " ms");
            }
            client.pollEgress();
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
        }
        client.pollEgress();
    }

    /** Send {@code n} v12 template 9 commands at about 500/s, then return (the load is paused). */
    private void sendCommands(final int n) {
        long lastKeepAlive = System.nanoTime();
        for (int i = 0; i < n; i++) {
            send(load.next());
            LockSupport.parkNanos(COMMAND_PACING_NS);
            if (System.nanoTime() - lastKeepAlive > TimeUnit.SECONDS.toNanos(1)) {
                client.sendKeepAlive();
                lastKeepAlive = System.nanoTime();
            }
        }
    }

    private static byte[] engineConfigFresh() {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        final EngineConfigEncoder encoder = new EngineConfigEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .configVersion(1)
                .impl(EngineImpl.ARRAY)
                .bookCapacity(65_536)
                .maxMatchesPerOrder(100)
                .maxOrdersPerLevel(0)
                .behaviorVersion(2)
                .commandLedgerCapacity(50_000)
                .genesisId(G)
                .maxWireVersion(15);
        encoder.marketsCount(1).next()
                .marketId(1)
                .symbol("BTC-USD")
                .minPrice(FixedPoint.fromDouble(50_000.0))
                .maxPrice(FixedPoint.fromDouble(150_000.0))
                .tickSize(FixedPoint.fromDouble(1.0));
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength());
    }

    /**
     * The drill load: units of five commands (a resting maker bid, a resting ask and a bid that
     * crosses it fully, a replace of the maker, a cancel of the replacement), every tenth command an
     * equal retry of the previous one and every fiftieth a conflicting copy (same id, other price).
     * Order ids are tracked from the FRESH engine's generator (1, +1 per create or accepted replace).
     */
    private static final class Load {
        private long sent;
        private long idLow;
        private long oms;
        private long nextOrderId = 1;
        private long unit;
        private int step;
        private long makerOrderId;
        private long makerUser;
        private long makerOms;
        private long askPrice;
        private byte[] last;
        private long lastIdLow;
        private int lastKind;
        private long lastUser;
        private long lastOms;
        private long lastOld;
        private int lastSide;
        private double lastPrice;

        byte[] next() {
            final long n = sent++;
            if (last != null && n % 50 == 49 && lastKind == 0) {
                // CONFLICT: the previous create's id with another price (never recorded, journaled).
                return frame(lastIdLow, lastKind, lastUser, lastOms, lastOld, lastSide, lastPrice + 1, 1);
            }
            if (last != null && n % 10 == 9) {
                return last; // equal retry: suppressed under behaviour 2
            }
            final byte[] f;
            switch (step) {
                case 0 -> {
                    makerUser = 1_000 + unit % 50;
                    makerOms = ++oms;
                    makerOrderId = nextOrderId++;
                    f = remember(++idLow, 0, makerUser, makerOms, 0, 0, 50_000 + unit % 500);
                }
                case 1 -> {
                    askPrice = 70_000 + unit % 1_000;
                    nextOrderId++;
                    f = remember(++idLow, 0, 2_000 + unit % 50, ++oms, 0, 1, askPrice);
                }
                case 2 -> {
                    nextOrderId++;
                    f = remember(++idLow, 0, 3_000 + unit % 50, ++oms, 0, 0, askPrice);
                }
                case 3 -> {
                    final long old = makerOrderId;
                    makerOrderId = nextOrderId++;
                    f = remember(++idLow, 2, makerUser, makerOms, old, 0, 51_000 + unit % 500);
                }
                default -> f = remember(++idLow, 1, makerUser, makerOms, makerOrderId, 0, 0);
            }
            if (++step == 5) {
                step = 0;
                unit++;
            }
            return f;
        }

        private byte[] remember(final long id, final int kind, final long user, final long omsOrderId,
                                final long old, final int side, final double price) {
            lastIdLow = id;
            lastKind = kind;
            lastUser = user;
            lastOms = omsOrderId;
            lastOld = old;
            lastSide = side;
            lastPrice = price;
            last = frame(id, kind, user, omsOrderId, old, side, price, kind == 1 ? 0 : 1);
            return last;
        }

        private static byte[] frame(final long idLow, final int kind, final long userId, final long omsOrderId,
                                    final long oldOrderId, final int side, final double price, final double qty) {
            final UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);
            new DurableOrderCommandEncoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                    .commandIdHigh(17).commandIdLow(idLow).userId(userId).omsOrderId(omsOrderId)
                    .oldOrderId(oldOrderId).price(FixedPoint.fromDouble(price)).quantity(FixedPoint.fromDouble(qty))
                    .budget(0).marketId(1)
                    .commandKind((short) kind).orderType((short) 0).orderSide((short) side)
                    .timeInForce((short) 0).expectedOldRemaining(0).executeBeforeUs(0);
            return Arrays.copyOf(buffer.byteArray(),
                    MessageHeaderEncoder.ENCODED_LENGTH + DurableOrderCommandEncoder.BLOCK_LENGTH);
        }
    }

    /** The journal archive control port offset, as the runtime derives it. */
    private static final class InfrastructureConstantsAccess {
        static final int JOURNAL_OFFSET = com.match.infrastructure.InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET;
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A member whose host restarted (another kernel boot id in its archive's host state file) at file sync level 0 checks
 * its newest log segments, cuts its log at the first lost write, rejoins and catches up, and stays flagged until an
 * operator acknowledges the possible loss; on an embedded and on an external media driver. Members 0 and 1 run in this
 * JVM, member 2 is the production process ({@link ArchiveRestartRig}). A host restart is simulated: member 2 is killed
 * with SIGKILL, its host state file gets another boot id, and one 4096-byte page of its acknowledged log is zeroed (the
 * page a lost write leaves behind).
 *
 * <ol>
 *   <li>Control, a host restart without damage: nothing is cut ({@code VERIFIED}), and the loss flag is raised
 *       anyway with the end position (a lost suffix reads like a clean end); the acknowledgement clears it without a
 *       restart.</li>
 *   <li>A page zeroed under a frame that straddles into it, frames after it: the log is cut at that frame's start, the
 *       counters, the ERROR line, the boot record and the flag say so, later data is gone, the member catches up and
 *       all three hold the same state (a snapshot is taken for it). The acknowledgement clears the gauge without a
 *       restart.</li>
 *   <li>Control, a process restart over a zeroed page (the same boot id): refused with exit 78 (a process restart
 *       never cuts), files unchanged. Then the same page after a host restart (another boot id), this time a page that
 *       starts on a frame header (length 0, data after) above that snapshot (a cut below the newest snapshot is
 *       refused): cut at the page, flagged again.</li>
 * </ol>
 */
@RunWith(Parameterized.class)
public class MeHostRestartCutClusterTest {

    @Parameterized.Parameters(name = "{0}")
    public static Object[] modes() {
        return MemberProcess.Driver.values();
    }

    private static final String LOSS_TEXT = "rejoined after host restart with possible loss of acknowledged data";
    private static final String GAUGE = "match_archive_host_restart_loss_unacked{archive=\"match\"}";

    private final MemberProcess.Driver mode;

    public MeHostRestartCutClusterTest(final MemberProcess.Driver mode) {
        this.mode = mode;
    }

    private int portBase() {
        return 33_000 + mode.ordinal() * 1_000;
    }

    private static void restartAndAwaitReady(final ArchiveRestartRig rig) throws Exception {
        rig.launchVictim();
        rig.victim.awaitReady(rig.endpointPort(), 120_000);
    }

    /** The kit's acknowledgement command, run as an operator runs it: a process of its own. */
    private static void ack(final File archiveDir, final String note) throws Exception {
        final List<String> cmd = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-cp",
                System.getProperty("java.class.path"), "com.openexchange.cluster.ArchiveLossAck",
                archiveDir.getAbsolutePath(), "--operator", "test", "--note", note));
        final Path out = Files.createTempFile("loss-ack-", ".log");
        try {
            final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            assertTrue("the acknowledgement finished", p.waitFor(60, TimeUnit.SECONDS));
            assertEquals("ArchiveLossAck: " + Files.readString(out), 0, p.exitValue());
        } finally {
            Files.deleteIfExists(out);
        }
    }

    /** The gauge goes to 0 on the running member, without a restart. */
    private static void assertAckClearsGauge(final ArchiveRestartRig rig, final String note) throws Exception {
        ack(rig.archiveDir(), note);
        assertFalse("the pending flag was moved aside",
                Files.exists(rig.archiveDir().toPath().resolve("oe-host-restart-loss.pending")));
        assertEquals("the gauge is 0 after the acknowledgement, same process", Long.valueOf(0),
                ArchiveFiles.series(rig.victimMetrics(), GAUGE));
        assertFalse("the health body no longer carries the loss text", rig.victimHealth().contains(LOSS_TEXT));
        assertTrue("member 2 is the same process", rig.victim.engine.isAlive());
    }

    private static void assertCut(final ArchiveRestartRig rig, final long cut, final long previousEnd,
                                  final String round) throws Exception {
        final String metrics = rig.victimMetrics();
        assertEquals(round + ": one cut of the log: " + metrics, Long.valueOf(1),
                ArchiveFiles.series(metrics, "match_archive_host_restart_cuts_total{archive=\"match\",kind=\"log\"}"));
        assertEquals(round + ": cut bytes = old end - cut", Long.valueOf(previousEnd - cut), ArchiveFiles.series(
                metrics, "match_archive_host_restart_cut_bytes_total{archive=\"match\",kind=\"log\"}"));
        final long recording = ArchiveFiles.logRecordingId(rig.victimDir);
        assertEquals(round + ": cut position", Long.valueOf(cut), ArchiveFiles.series(metrics,
                "match_archive_host_restart_cut_position{archive=\"match\",recording=\"" + recording + "\"}"));
        assertEquals(round + ": the loss gauge", Long.valueOf(1), ArchiveFiles.series(metrics, GAUGE));
        final String log = rig.victim.log();
        assertEquals(round + ": the CUT line names the cut: " + log, Long.toString(cut),
                ArchiveFiles.token(log, "[ARCHIVE-HOST-RESTART] CUT", "cut_position"));
        assertEquals(round + ": the CUT line names the old end", Long.toString(previousEnd),
                ArchiveFiles.token(log, "[ARCHIVE-HOST-RESTART] CUT", "previous_end"));
        assertTrue(round + ": the CUT line is an ERROR line: " + log,
                lineWith(log, "[ARCHIVE-HOST-RESTART] CUT").contains("ERROR"));
        final String record = Files.readString(new File(rig.archiveDir(), "oe-tail-repairs.log").toPath());
        assertTrue(round + ": the boot record names the cut: " + record,
                record.contains("cut_position=" + cut) && record.contains("host_restart=1"));
        final String health = rig.victimHealth();
        assertTrue(round + ": the health body carries the loss text and the cut: " + health,
                health.contains(LOSS_TEXT) && health.contains("cut at " + cut));
        final String pending = Files.readString(rig.archiveDir().toPath().resolve("oe-host-restart-loss.pending"));
        assertTrue(round + ": the flag file names the cut: " + pending, pending.contains("cut_position=" + cut));
    }

    private static String lineWith(final String text, final String marker) {
        for (final String line : text.split("\n")) {
            if (line.contains(marker)) {
                return line;
            }
        }
        return "";
    }

    @Test
    public void aMemberAfterAHostRestartCutsAtTheFirstLostWriteRejoinsAndStaysFlaggedUntilAcknowledged()
            throws Exception {
        try (ArchiveRestartRig rig = new ArchiveRestartRig(portBase(), "host-restart-cut", mode)) {
            rig.start();
            rig.configure();
            rig.load(300);
            rig.awaitVictimCaughtUp();
            final String bootId = ArchiveFiles.hostBootId(rig.archiveDir());

            // 1. control: a host restart without damage
            rig.killVictim();
            final ArchiveFiles.LogSegment clean = ArchiveFiles.newestLogSegment(rig.victimDir);
            assertNotNull("the host state file exists", ArchiveFiles.rewriteBootId(rig.archiveDir()));
            restartAndAwaitReady(rig);
            String metrics = rig.victimMetrics();
            assertEquals("control 1: nothing cut: " + metrics, Long.valueOf(0),
                    ArchiveFiles.series(metrics, "match_archive_host_restart_cuts_total{archive=\"match\"}"));
            assertTrue("control 1: the log was verified: " + rig.victim.log(),
                    rig.victim.log().contains("[ARCHIVE-HOST-RESTART] VERIFIED archive=match"));
            assertEquals("control 1: flagged with the end position (a lost suffix reads as a clean end)",
                    Long.valueOf(1), ArchiveFiles.series(metrics, GAUGE));
            assertTrue("control 1: the flag names the end position",
                    Files.readString(rig.archiveDir().toPath().resolve("oe-host-restart-loss.pending"))
                            .contains("end_position=" + clean.position(clean.walkEnd())));
            assertEquals("the host state file has this boot's id again", bootId,
                    ArchiveFiles.hostBootId(rig.archiveDir()));
            assertAckClearsGauge(rig, "control: clean host restart");

            // 2. a page under a straddling frame
            rig.load(300);
            rig.awaitVictimCaughtUp();
            rig.killVictim();
            ArchiveFiles.LogSegment seg = ArchiveFiles.newestLogSegment(rig.victimDir);
            final int[] at = ArchiveFiles.zeroPageUnderStraddlingFrame(seg, 0);
            final long cut2 = seg.position(at[0]);
            final long end2 = seg.position(seg.endOfData());
            System.err.println("[HOST-RESTART-TEST] zeroed page " + seg.position(at[1]) + " under the frame at " + cut2
                    + ", end of data " + end2);
            assertNotNull(ArchiveFiles.rewriteBootId(rig.archiveDir()));
            restartAndAwaitReady(rig);
            assertCut(rig, cut2, end2, "cut 2");
            rig.load(40);
            rig.assertEqualState();
            assertAckClearsGauge(rig, "reviewed cut 2");

            // 3. control: the same boot id over a zeroed page is refused; then the host restart cuts
            rig.load(600);
            rig.awaitVictimCaughtUp();
            rig.killVictim();
            seg = ArchiveFiles.newestLogSegment(rig.victimDir);
            // above the snapshot the equal-state check took: a cut below the newest snapshot is refused (reseed)
            final long snapshot = rig.h.members[0].newestSnapshot();
            assertTrue("the equal-state check took a snapshot", snapshot > cut2);
            final int page = ArchiveFiles.zeroPageOnFrameHeader(seg, snapshot);
            final long cut3 = seg.position(page);
            final long end3 = seg.position(seg.endOfData());
            System.err.println("[HOST-RESTART-TEST] zeroed the page at " + cut3 + " (a frame header), end of data "
                    + end3);
            final Map<String, String> before = ArchiveFiles.digests(rig.archiveDir());
            rig.launchVictim();
            final MemberProcess.Exit exit = rig.victim.awaitExit(60_000);
            final String refusedLog = rig.victim.log();
            assertEquals("control 3: a process restart over a lost page is refused: " + refusedLog, 78, exit.code());
            final String reason = ArchiveFiles.token(refusedLog, "[ARCHIVE-TAIL] REFUSED", "reason");
            assertTrue("control 3: refused as data after the tail or an interior CRC mismatch: " + reason,
                    "DATA_AFTER_TAIL".equals(reason) || "INTERIOR_CRC_MISMATCH".equals(reason));
            assertEquals("control 3: the refusal changed no file", before, ArchiveFiles.digests(rig.archiveDir()));
            assertNull("control 3: no loss flag",
                    Files.exists(rig.archiveDir().toPath().resolve("oe-host-restart-loss.pending")) ? "pending" : null);

            assertNotNull(ArchiveFiles.rewriteBootId(rig.archiveDir()));
            restartAndAwaitReady(rig);
            assertCut(rig, cut3, end3, "cut 3");
            rig.load(40);
            rig.assertEqualState();
            assertAckClearsGauge(rig, "reviewed cut 3");
        }
    }
}

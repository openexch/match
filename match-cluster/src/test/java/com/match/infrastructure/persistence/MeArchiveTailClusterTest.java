// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * A member killed with SIGKILL whose log recording ends in a torn frame boots, repairs the tail and rejoins, on an
 * embedded and on an external media driver. Members 0 and 1 run in this JVM, member 2 is the production process
 * ({@link ArchiveRestartRig}).
 *
 * <p>The tear is the shape a killed write leaves: the newest DATA frame that straddles a 4096-byte page keeps its
 * bytes up to the page boundary, everything from the boundary on reads zero (so its CRC no longer matches and nothing
 * follows it). Aeron alone refuses such a tail at launch ("Found potentially incomplete last fragment"); the archive
 * boot removes the torn frame, keeps its bytes as evidence and lets Aeron launch on the frames before it.</p>
 *
 * <p>Round 1: member 2 alone is killed and torn; it repairs, rejoins and catches up while the others keep serving.
 * Round 2: member 2 is killed and torn again while member 1 stops too (two members down at once, no quorum); both
 * come back and the cluster serves. After each round: the same snapshot state hash on all three members, the same log
 * bytes up to the position all three applied, and member 2's settlement journal dense.</p>
 */
@RunWith(Parameterized.class)
public class MeArchiveTailClusterTest {

    @Parameterized.Parameters(name = "{0}")
    public static Object[] modes() {
        return MemberProcess.Driver.values();
    }

    private final MemberProcess.Driver mode;

    public MeArchiveTailClusterTest(final MemberProcess.Driver mode) {
        this.mode = mode;
    }

    private int portBase() {
        return 11_000 + mode.ordinal() * 1_000;
    }

    /** Kill member 2, tear its newest log frame, start it again; returns the torn frame's log position. */
    private static long killAndTear(final ArchiveRestartRig rig) throws Exception {
        rig.killVictim();
        final ArchiveFiles.LogSegment seg = ArchiveFiles.newestLogSegment(rig.victimDir);
        final ArchiveFiles.Frame torn = ArchiveFiles.tearLastFrame(seg);
        System.err.println("[ARCHIVE-TAIL-TEST] tore recording " + seg.recordingId() + " frame at "
                + seg.position(torn.offset()) + " length " + torn.length() + " (end of data was "
                + seg.position(seg.endOfData()) + ")");
        return seg.position(torn.offset());
    }

    private static void assertRepaired(final ArchiveRestartRig rig, final long tornAt, final int round)
            throws Exception {
        final String metrics = rig.victimMetrics();
        assertEquals("round " + round + ": one tail repair of the log, this boot: " + metrics, Long.valueOf(1),
                ArchiveFiles.series(metrics, "match_archive_tail_repairs_total{archive=\"match\",kind=\"log\"}"));
        assertEquals("round " + round + ": no host-restart cut", Long.valueOf(0),
                ArchiveFiles.series(metrics, "match_archive_host_restart_cuts_total{archive=\"match\"}"));
        assertEquals("round " + round + ": no loss flag", Long.valueOf(0),
                ArchiveFiles.series(metrics, "match_archive_host_restart_loss_unacked{archive=\"match\"}"));
        final String log = rig.victim.log();
        assertTrue("round " + round + ": the boot line names the torn frame: " + log,
                log.contains("class=TORN") && log.contains("action=zeroed " + tornAt + "-"));
        final String record = Files.readString(new File(rig.archiveDir(), "oe-tail-repairs.log").toPath());
        assertTrue("round " + round + ": the boot record has the done line: " + record,
                record.contains("class=TORN") && record.contains("phase=done"));
        final File[] evidence = new File(rig.archiveDir(), "oe-tail-evidence").listFiles();
        assertNotNull("the evidence directory exists", evidence);
        assertTrue("round " + round + ": evidence kept for each repair", evidence.length >= round);
    }

    @Test
    public void aKilledMemberWithATornLogTailRepairsAndRejoinsAloneAndWithASecondMemberDown() throws Exception {
        try (ArchiveRestartRig rig = new ArchiveRestartRig(portBase(), "archive-tail", mode)) {
            rig.start();
            rig.configure();
            rig.load(300);
            rig.awaitVictimCaughtUp();

            // round 1: member 2 alone
            final long torn1 = killAndTear(rig);
            rig.load(40); // the others keep serving
            rig.launchVictim();
            rig.victim.awaitReady(rig.endpointPort(), 90_000);
            assertRepaired(rig, torn1, 1);
            rig.load(40);
            rig.assertEqualState();

            // round 2: member 2 torn while member 1 is down too (no quorum until both are back)
            rig.load(200);
            rig.awaitVictimCaughtUp();
            final long torn2 = killAndTear(rig);
            rig.h.members[1].close();
            rig.h.members[1].start();
            rig.launchVictim();
            rig.victim.awaitReady(rig.endpointPort(), 90_000);
            assertRepaired(rig, torn2, 2);
            rig.load(40);
            rig.assertEqualState();
        }
    }
}

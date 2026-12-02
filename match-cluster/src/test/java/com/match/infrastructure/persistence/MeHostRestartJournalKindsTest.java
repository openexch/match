// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The settlement journal (stream 4001, kind {@code settlement_journal}) after a host restart: its archive runs at file
 * sync level 1 at least, so after a host restart only its one unforced block may be cut. Whether a cut journal stays
 * continuous for its readers (the next journalSeq the recovered engine writes follows the last one kept) is not shown
 * by any test of this engine, so the member does not cut it: a lost write in the journal's tail after a host restart
 * stops the member with exit 78 {@code HOST_RESTART_CUT_UNSUPPORTED_KIND} (reseed), and no file of either archive
 * changes. This is the outcome for this kind until a continuity test passes and the kind joins
 * {@link MatchArchiveBoot#CONTINUITY_PROVEN}.
 */
public class MeHostRestartJournalKindsTest {

    @Test
    public void aLostWriteInTheSettlementJournalTailAfterAHostRestartRefusesTheCut() throws Exception {
        assertTrue("no journal kind is proven continuous", MatchArchiveBoot.CONTINUITY_PROVEN.isEmpty());
        try (ArchiveRestartRig rig = new ArchiveRestartRig(15_000, "journal-kinds", MemberProcess.Driver.EMBEDDED)) {
            rig.start();
            rig.configure();
            rig.load(300);
            rig.awaitVictimCaughtUp();
            rig.killVictim();

            // the newest journal recording: one page inside its last block zeroed, data after it
            final File journalArchive = new File(new File(rig.journalRoot, "node" + ArchiveRestartRig.VICTIM),
                    ClusterConfig.ARCHIVE_SUB_DIR);
            final TreeMap<Long, File> newest = newestRecordingSegments(journalArchive);
            final File segment = newest.lastEntry().getValue();
            final byte[] bytes = Files.readAllBytes(segment.toPath());
            final int end = ArchiveFiles.endOfData(bytes);
            final int page = (end / ArchiveFiles.PAGE - 1) * ArchiveFiles.PAGE;
            assertTrue("the journal segment has a page before its last one: end " + end, page > 0);
            ArchiveFiles.zero(segment, page, page + ArchiveFiles.PAGE);
            assertNotNull(ArchiveFiles.rewriteBootId(journalArchive));
            assertNotNull(ArchiveFiles.rewriteBootId(rig.archiveDir()));
            final Map<String, String> journalBefore = ArchiveFiles.digests(journalArchive);
            final Map<String, String> memberBefore = ArchiveFiles.digests(rig.archiveDir());

            rig.launchVictim();
            final MemberProcess.Exit exit = rig.victim.awaitExit(60_000);
            final String log = rig.victim.log();
            assertEquals("a cut of the settlement journal is refused: " + log, 78, exit.code());
            assertEquals("HOST_RESTART_CUT_UNSUPPORTED_KIND",
                    ArchiveFiles.token(log, "[ARCHIVE-TAIL] REFUSED", "reason"));
            assertEquals("settlement_journal", ArchiveFiles.token(log, "[ARCHIVE-TAIL] REFUSED", "kind"));
            assertEquals("match-journal", ArchiveFiles.token(log, "[ARCHIVE-TAIL] REFUSED", "archive"));
            assertEquals("the journal archive is unchanged", journalBefore, ArchiveFiles.digests(journalArchive));
            assertEquals("the member archive is unchanged (the journal is prepared first)", memberBefore,
                    ArchiveFiles.digests(rig.archiveDir()));
            assertFalse("no loss flag", Files.exists(rig.archiveDir().toPath()
                    .resolve("oe-host-restart-loss.pending")));
        }
    }

    /** The segment files of the archive's highest recording id (the journal recording the writer appends to). */
    private static TreeMap<Long, File> newestRecordingSegments(final File archiveDir) {
        long newest = -1;
        final File[] files = archiveDir.listFiles((d, n) -> n.endsWith(".rec"));
        assertNotNull(files);
        for (final File f : files) {
            newest = Math.max(newest, Long.parseLong(f.getName().substring(0, f.getName().indexOf('-'))));
        }
        final TreeMap<Long, File> segs = ArchiveFiles.segments(archiveDir, newest);
        assertFalse("journal recording " + newest + " has a segment file", segs.isEmpty());
        return segs;
    }
}

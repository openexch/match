// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.mejournal.generated.TradeDecoder;
import com.openexchange.cluster.journal.JournalProfile;
import com.openexchange.cluster.journal.JournalReaderTool;
import com.openexchange.cluster.journal.JournalReaders;
import com.openexchange.cluster.journal.JournalRetention;
import org.agrona.IoUtil;
import org.agrona.concurrent.SystemNanoClock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The settlement journal's release-forbidden reader, {@code ct-bridge}, as this engine declares it to the kit: a pass
 * built from the settings {@link MatchJournalProfiles#check} returns, over an archive that records every purge call.
 *
 * <p>The archive holds two recordings of this genesis: a stopped one (journalSeq 1..50) and the active one that carries
 * the tail (51..100, under one segment, so it never qualifies). The stopped one is purged whole once the bound reaches
 * 50. {@code oe-marketdata} has applied 100; {@code ct-bridge} has applied 10. Each row has its control: with the
 * kit's rule switched off ({@code Seams.releaseForbiddenOff}) the same files purge the stopped recording, so a row
 * that sees no purge is not blind.</p>
 */
public class SettlementReleaseForbiddenTest {

    private static final long GENESIS = 0x5EED_0000_0011L;
    private static final int SEG = 64 * 1024;
    private static final String JOURNAL = MatchJournalProfiles.SETTLEMENT_NAME;
    private static final String BRIDGE = MatchJournalProfiles.SETTLEMENT_READER;
    private static final String MD = "oe-marketdata";

    private File dir;
    private File clusterDir;
    private final List<String> err = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("match-release-forbidden-").toFile();
        clusterDir = new File(dir, "cluster");
        assertTrue(clusterDir.mkdirs());
    }

    @After
    public void tearDown() {
        JournalRetention.Seams.reset();
        IoUtil.delete(dir, true);
    }

    /** Two recordings of this genesis; every purge call is recorded, none is carried out. */
    private static final class Archive implements JournalRetention.Archive {
        final JournalRetention.Recording stopped = new JournalRetention.Recording(1, 0, 4096, false, SEG, SEG);
        final JournalRetention.Recording active = new JournalRetention.Recording(2, 0, 4096, true, SEG, SEG);
        final Map<Long, long[]> seqs = Map.of(1L, new long[] {1, 50}, 2L, new long[] {51, 100});
        final List<String> purges = new ArrayList<>();

        private static JournalRetention.Peek peek(final long seq) {
            return JournalRetention.Peek.of(new JournalProfile.Key(seq, GENESIS, 1_000 + seq * 64,
                    TradeDecoder.TEMPLATE_ID, TradeDecoder.SCHEMA_VERSION));
        }

        @Override
        public List<JournalRetention.Recording> list() {
            return List.of(stopped, active);
        }

        @Override
        public JournalRetention.Peek first(final JournalRetention.Recording r, final long position, final long deadline) {
            return position == r.start() ? peek(seqs.get(r.id())[0]) : JournalRetention.Peek.unreadable("not a start");
        }

        @Override
        public JournalRetention.Peek last(final JournalRetention.Recording r, final long deadlineNs) {
            return peek(seqs.get(r.id())[1]);
        }

        @Override
        public void purgeSegments(final long recordingId, final long newStartPosition) {
            purges.add("segments " + recordingId + " -> " + newStartPosition);
        }

        @Override
        public void purgeRecording(final long recordingId) {
            purges.add("recording " + recordingId);
        }
    }

    /** The journal settings of the fixture, mode readers, with the required readers given, not yet declared. */
    private static JournalRetention.Settings read(final String requiredReaders) {
        final Map<String, String> env = com.match.KitTestSettings.childEnv();
        env.put("JOURNAL_RETENTION_SETTLEMENT", "readers");
        env.put("JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT", requiredReaders);
        return JournalRetention.Settings.parse((name, prop) -> env.get(name), JOURNAL);
    }

    /** The retention of the settlement journal as the agent builds it from these settings. */
    private JournalRetention retention(final JournalRetention.Settings settings) {
        return new JournalRetention(MatchJournalProfiles.SETTLEMENT, clusterDir, JournalReaders.ENGINE_MATCH, 0,
                settings.mode(JOURNAL), settings.requiredReaders(JOURNAL), settings.releaseForbiddenReaders(JOURNAL),
                settings.alarmBytes(), settings.staleMs(), settings.pollMs(), SystemNanoClock.INSTANCE, l -> { },
                err::add);
    }

    private JournalRetention.Report pass(final JournalRetention retention, final Archive archive) {
        return retention.pass(archive, GENESIS, JournalRetention.OffBox.NONE, System.currentTimeMillis(),
                System.nanoTime() + 10_000_000_000L);
    }

    private int tool(final String... args) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final PrintStream sink = new PrintStream(bytes);
        final int exit = JournalReaderTool.run(args, sink, sink, () -> 1_765_000_000_000L);
        sink.flush();
        err.add("tool " + args[0] + " exit " + exit + ": " + bytes);
        return exit;
    }

    private void set(final String reader, final long applied) {
        assertEquals(String.valueOf(err), 0, tool("set", "--cluster-dir", clusterDir.getAbsolutePath(), "--engine",
                "match", "--cluster-id", "0", "--genesis-id", String.valueOf(GENESIS), "--journal", JOURNAL,
                "--reader", reader, "--applied-journal-seq", String.valueOf(applied), "--source", "test"));
    }

    private int release(final String reader, final long upTo) {
        return tool("release", "--cluster-dir", clusterDir.getAbsolutePath(), "--genesis-id", String.valueOf(GENESIS),
                "--journal", JOURNAL, "--reader", reader, "--up-to-journal-seq", String.valueOf(upTo), "--reason",
                "bridge is down");
    }

    @Test
    public void theSettlementReaderIsDeclaredReleaseForbiddenInEveryMode() {
        assertEquals(Set.of("ct-bridge"), MatchJournalProfiles.RELEASE_FORBIDDEN);
        for (final String mode : new String[] {"off", "report", "readers"}) {
            final Map<String, String> env = com.match.KitTestSettings.childEnv();
            env.put("JOURNAL_RETENTION_SETTLEMENT", mode);
            env.put("JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT", "ct-bridge,oe-marketdata");
            final JournalRetention.Settings checked = MatchJournalProfiles.check(
                    JournalRetention.Settings.parse((name, prop) -> env.get(name), JOURNAL), true);
            assertEquals(mode, Set.of("ct-bridge"), checked.releaseForbiddenReaders(JOURNAL));
        }
        try {
            read("ct-bridge").releaseForbiddenReaders(JOURNAL);
            fail("settings read without the engine's declaration answered");
        } catch (final IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("declared no release-forbidden readers"));
        }
    }

    /**
     * A release on ct-bridge (by the tool before the member's first pass, when the tool cannot know) holds the
     * settlement journal in RELEASE_FORBIDDEN and purges nothing; the pass declares the reader, so the tool refuses
     * the next release and a removal; clear-release keeps the applied journalSeq and the bound is that, below the
     * stopped recording's last record: still nothing purged.
     */
    @Test
    public void aReleaseOnTheSettlementReaderHoldsTheJournalAndPurgesNothing() {
        final JournalRetention.Settings settings = MatchJournalProfiles.check(read("ct-bridge,oe-marketdata"), true);
        set(BRIDGE, 10);
        set(MD, 100);
        assertEquals(String.valueOf(err), 0, release(BRIDGE, 60));
        final Archive archive = new Archive();
        final JournalRetention.Report r = pass(retention(settings), archive);
        assertEquals(r.toString(), JournalRetention.State.RELEASE_FORBIDDEN, r.evaluation.state);
        assertEquals(BRIDGE, r.evaluation.subject);
        assertEquals(-1, r.evaluation.safeSeq);
        assertEquals(List.of(), archive.purges);
        assertEquals(0, r.purges);
        assertTrue(String.valueOf(err), err.stream().anyMatch(l -> l.contains("CRITICAL: settlement journal"
                + " RELEASE_FORBIDDEN: reader ct-bridge of the settlement journal is release-forbidden")));
        assertTrue(r.problem, r.problem.contains("RELEASE_FORBIDDEN"));

        // the pass declares ct-bridge release-forbidden for this genesis, with its pass interval and the time it wrote
        final JournalReaders.Declaration declared = JournalReaders.readReleaseForbidden(clusterDir, JOURNAL);
        assertEquals(Set.of(BRIDGE), declared.readers());
        assertEquals(null, declared.invalid());
        assertEquals(GENESIS, declared.genesisId());
        assertEquals(settings.pollMs(), declared.pollMs());
        assertTrue(declared.writtenAtEpochMs() > 0);
        assertEquals(JournalReaderTool.EXIT_REFUSED, release(BRIDGE, 70));
        assertEquals(JournalReaderTool.EXIT_REFUSED, tool("remove", "--cluster-dir", clusterDir.getAbsolutePath(),
                "--genesis-id", String.valueOf(GENESIS), "--journal", JOURNAL, "--reader", BRIDGE, "--reason", "x"));
        assertEquals(60, JournalReaders.read(clusterDir, JOURNAL, BRIDGE).record.releasedUpToJournalSeq);

        assertEquals(String.valueOf(err), 0, tool("clear-release", "--cluster-dir", clusterDir.getAbsolutePath(),
                "--genesis-id", String.valueOf(GENESIS), "--journal", JOURNAL, "--reader", BRIDGE, "--reason",
                "release was a mistake"));
        final JournalReaders.Record kept = JournalReaders.read(clusterDir, JOURNAL, BRIDGE).record;
        assertEquals(10, kept.appliedJournalSeq);
        assertEquals(JournalReaders.NO_RELEASE, kept.releasedUpToJournalSeq);
        final JournalRetention.Report cleared = pass(retention(settings), archive);
        assertEquals(cleared.toString(), JournalRetention.State.VALID, cleared.evaluation.state);
        assertEquals(10, cleared.evaluation.safeSeq);
        assertEquals(List.of(), archive.purges);
    }

    /** The control of the row above: with the kit's rule off, the same release purges the stopped recording. */
    @Test
    public void releaseControl() {
        final JournalRetention.Settings settings = MatchJournalProfiles.check(read("ct-bridge,oe-marketdata"), true);
        set(BRIDGE, 10);
        set(MD, 100);
        assertEquals(0, release(BRIDGE, 60));
        JournalRetention.Seams.releaseForbiddenOff = true;
        final Archive archive = new Archive();
        final JournalRetention.Report r = pass(retention(settings), archive);
        assertEquals(r.toString(), JournalRetention.State.VALID, r.evaluation.state);
        assertEquals("min(max(10, 60), 100)", 60, r.evaluation.safeSeq);
        assertEquals(List.of("recording 1"), archive.purges);
    }

    /**
     * ct-bridge with no file holds the settlement journal (MISSING) and purges nothing, even with
     * JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT omitting it. The boot check refuses that setting (it is checked
     * here too); the declaration is the layer behind it, so the settings are declared without the check.
     */
    @Test
    public void aMissingSettlementReaderFileHoldsEvenWhenTheRequiredReadersOmitIt() {
        try {
            MatchJournalProfiles.check(read(MD), true);
            fail("readers without ct-bridge passed the boot check");
        } catch (final IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("must include ct-bridge"));
        }
        final JournalRetention.Settings settings = MatchJournalProfiles.declared(read(MD));
        assertEquals(Set.of(MD), settings.requiredReaders(JOURNAL));
        set(MD, 100);
        final Archive archive = new Archive();
        final JournalRetention.Report r = pass(retention(settings), archive);
        assertEquals(r.toString(), JournalRetention.State.MISSING, r.evaluation.state);
        assertEquals(BRIDGE, r.evaluation.subject);
        assertTrue(r.evaluation.detail, r.evaluation.detail.contains("the release-forbidden reader ct-bridge has no"
                + " file"));
        assertEquals(List.of(), archive.purges);
        assertEquals(0, r.purges);
    }

    /** The control of the row above: with the kit's rule off, oe-marketdata alone purges the stopped recording. */
    @Test
    public void missingControl() {
        final JournalRetention.Settings settings = MatchJournalProfiles.declared(read(MD));
        set(MD, 100);
        JournalRetention.Seams.releaseForbiddenOff = true;
        final Archive archive = new Archive();
        final JournalRetention.Report r = pass(retention(settings), archive);
        assertEquals(r.toString(), JournalRetention.State.VALID, r.evaluation.state);
        assertEquals(List.of("recording 1"), archive.purges);
    }
}

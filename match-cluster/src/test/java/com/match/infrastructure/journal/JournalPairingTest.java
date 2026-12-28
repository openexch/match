// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Whether a journal folder belongs to the member archive beside it: when both files are written, and what refuses. */
public class JournalPairingTest {

    private Path root;
    private File archive;
    private File journal;

    @Before
    public void folders() throws Exception {
        root = Files.createTempDirectory("journal-pair-");
        archive = Files.createDirectories(root.resolve("match/archive")).toFile();
        journal = Files.createDirectories(root.resolve("journal/node1/archive")).toFile();
    }

    @After
    public void delete() {
        IoUtil.delete(root.toFile(), true);
    }

    private void check() {
        JournalPairing.check(1, archive, journal, line -> { });
    }

    private static String text(final File dir) throws Exception {
        return Files.readString(dir.toPath().resolve(JournalPairing.FILE));
    }

    private String paired() throws Exception {
        final String text = text(journal);
        assertEquals("the same in both", text, text(archive));
        assertTrue(text, text.matches("format=match-journal-pair/1\nmember=1\nid=[0-9a-f]{32}\n"));
        return text;
    }

    /** A journal archive with one recording of {@code records} records, stopped. */
    private void recording(final int records) {
        final String dir = root.resolve("driver").toString();
        try (ArchivingMediaDriver driver = ArchivingMediaDriver.launch(
                new MediaDriver.Context().aeronDirectoryName(dir).threadingMode(ThreadingMode.SHARED)
                        .dirDeleteOnStart(true).dirDeleteOnShutdown(true),
                new Archive.Context().aeronDirectoryName(dir).archiveDir(journal).segmentFileLength(64 * 1024)
                        .controlChannelEnabled(false).recordingEventsEnabled(false)
                        .archiveClientContext(new AeronArchive.Context().controlResponseChannel("aeron:ipc"))
                        .replicationChannel("aeron:udp?endpoint=localhost:0")
                        .threadingMode(ArchiveThreadingMode.SHARED));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(dir));
             AeronArchive client = AeronArchive.connect(new AeronArchive.Context().aeron(aeron)
                     .controlRequestChannel("aeron:ipc").controlResponseChannel("aeron:ipc"))) {
            final ExclusivePublication p = client.addRecordedExclusivePublication("aeron:ipc?term-length=64k", 4001);
            for (int i = 0; i < records; i++) {
                while (p.offer(new UnsafeBuffer(new byte[64])) < 0) {
                    Thread.yield();
                }
            }
            long id;
            while ((id = client.findLastMatchingRecording(0, "aeron:ipc", 4001, p.sessionId())) < 0) {
                Thread.yield();
            }
            while (client.getRecordingPosition(id) < p.position()) {
                Thread.yield();
            }
            client.stopRecording(p);
        }
    }

    private void refused(final String reason) throws Exception {
        final byte[][] before = {bytes(journal), bytes(archive)};
        try {
            check();
        } catch (final JournalPairing.Refused refused) {
            assertEquals(refused.getMessage(), reason, refused.reason());
            assertEquals(78, refused.exitCode());
            assertTrue(refused.getMessage(), refused.getMessage().startsWith("SETTLEMENT JOURNAL REFUSED reason=" + reason)
                    && refused.getMessage().contains(journal.getParent() + " aside")
                    && refused.getMessage().contains("do not delete it"));
            assertArrayEquals("a refusal changes nothing", before[0], bytes(journal));
            assertArrayEquals("a refusal changes nothing", before[1], bytes(archive));
            return;
        }
        fail("not refused: " + reason);
    }

    private static byte[] bytes(final File dir) throws Exception {
        final Path f = dir.toPath().resolve(JournalPairing.FILE);
        return Files.exists(f) ? Files.readAllBytes(f) : new byte[0];
    }

    /** Genesis, a restart before the first record, and the restarts after it. */
    @Test
    public void aNewPairIsWrittenUntilTheJournalHoldsARecord() throws Exception {
        check();
        final String first = paired();
        recording(0);
        check();
        final String second = paired();
        assertNotEquals("a journal without a record is paired anew", first, second);
        recording(3);
        check();
        check();
        assertEquals("kept from the first record on", second, paired());
    }

    /** Twice from the same peer: the id that came with its archive is never taken over. */
    @Test
    public void aReseedIsRefusedTwiceFromTheSamePeer() throws Exception {
        final File peer = Files.createDirectories(root.resolve("peer")).toFile();
        JournalPairing.write(1, peer, Files.createDirectories(root.resolve("peer-journal")).toFile());
        check();
        for (int round = 1; round <= 2; round++) {
            recording(3);
            check();
            Files.copy(peer.toPath().resolve(JournalPairing.FILE), archive.toPath().resolve(JournalPairing.FILE),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            refused("JOURNAL_OF_ANOTHER_STATE");
            Files.move(journal.toPath().getParent(), root.resolve("journal/aside-" + round));
            Files.createDirectories(journal.toPath());
            check();
            assertNotEquals("not the peer's id", text(peer), paired());
        }
    }

    @Test
    public void anotherMembersJournalIsRefusedAlthoughTheIdsAgree() throws Exception {
        JournalPairing.write(2, archive, journal);
        recording(3);
        refused("JOURNAL_OF_ANOTHER_MEMBER");
    }

    @Test
    public void recordsWithoutAPairOrWithADamagedOneAreRefused() throws Exception {
        recording(3);
        refused("JOURNAL_PAIR_UNREADABLE");
        JournalPairing.write(1, archive, journal);
        check();
        final Path file = archive.toPath().resolve(JournalPairing.FILE);
        final String good = Files.readString(file);
        for (final String bad : new String[] {"", good.substring(0, good.length() - 1), good + "x=1\n",
                good.replace("pair/1", "pair/2")}) {
            Files.write(file, bad.getBytes(StandardCharsets.US_ASCII));
            refused("JOURNAL_PAIR_UNREADABLE");
        }
        Files.delete(file);
        refused("JOURNAL_PAIR_UNREADABLE");
    }

    /** The journal's file is written, the member archive's not yet: the journal is still empty, both are written again. */
    @Test
    public void aCrashBetweenTheTwoWritesIsHealedByTheNextStart() throws Exception {
        check();
        final String old = paired();
        Files.writeString(journal.toPath().resolve(JournalPairing.FILE), old.replaceAll("id=.*", "id=" + "0".repeat(32)));
        check();
        recording(3);
        check();
        paired();
    }

    @Test
    public void aCatalogThatCannotBeReadIsNotAnEmptyJournal() throws Exception {
        check();
        recording(3);
        try (var files = Files.list(journal.toPath())) {
            for (final Path f : files.filter(f -> f.endsWith("archive.catalog")).toList()) {
                Files.write(f, new byte[16]);
            }
        }
        refused("JOURNAL_CATALOG_UNREADABLE");
    }

    @Test
    public void segmentFilesWithoutACatalogAreNotAnEmptyJournal() throws Exception {
        check();
        recording(3);
        try (var files = Files.list(journal.toPath())) {
            for (final Path f : files.filter(f -> f.endsWith("archive.catalog")).toList()) {
                Files.delete(f);
            }
        }
        refused("JOURNAL_CATALOG_UNREADABLE");
    }
}

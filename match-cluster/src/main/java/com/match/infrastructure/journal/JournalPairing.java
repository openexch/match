// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import io.aeron.archive.CatalogView;
import io.aeron.archive.client.AeronArchive;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ties a member's settlement journal to the member archive it was written beside.
 *
 * <p>The two are separate folders. A member that is reseeded gets another member's cluster and archive folders; its old
 * journal, left where it is, was written from another state, and nothing in its records tells: a reader would take them
 * for this member's. So both archive folders hold a small file {@value #FILE} with the member's number and one random
 * id. At every start the two must agree, else the member refuses to run (exit 78).</p>
 *
 * <p>A journal folder without a single record is always accepted, and then both files are written with a new id. Never
 * with the one found: a reseed copies the peer's file along, and an id taken over from it would match again after the
 * next reseed from that peer. The journal's file is written first, forced, then the member archive's; a crash between
 * the two leaves a journal without records, so the next start writes both again.</p>
 *
 * <p>What it does not tell: an older copy of this member's own archive folder put back beside the journal has the same
 * id.</p>
 *
 * <p>The file is text, every line ends with a newline:</p>
 * <pre>
 * format=match-journal-pair/1
 * member=2
 * id=0123456789abcdef0123456789abcdef
 * </pre>
 *
 * <p>A tool that prepares a member with a journal in it calls {@link #write} once both folders are complete.</p>
 */
public final class JournalPairing {

    /** The file's name, in the member archive's folder and in the journal archive's folder. */
    public static final String FILE = "match-journal-pair";
    public static final String FORMAT = "match-journal-pair/1";

    private static final Pattern CONTENT =
            Pattern.compile("format=" + FORMAT + "\\nmember=(0|[1-9][0-9]{0,5})\\nid=([0-9a-f]{32})\\n");

    /** The journal is not this member archive's; the message says what to do. */
    public static final class Refused extends RuntimeException {
        private final String reason;

        Refused(final String reason, final String message) {
            super("SETTLEMENT JOURNAL REFUSED reason=" + reason + ": " + message);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }

        public int exitCode() {
            return com.openexchange.cluster.EngineLifecycle.EXIT_CONFIG;
        }
    }

    /** What one folder's file says; {@code problem} is null when it can be used. */
    private record Side(int member, String id, String problem) {
        @Override
        public String toString() {
            return problem != null ? problem : "id " + id + ", member " + member;
        }
    }

    private JournalPairing() {
    }

    /**
     * At the start of member {@code memberId}, after both archives were prepared and before one is launched.
     *
     * @throws Refused when the journal holds records and is not this member archive's; nothing was changed
     */
    public static void check(final int memberId, final File archiveDir, final File journalArchiveDir,
                             final Consumer<String> log) {
        if (!hasRecords(journalArchiveDir)) {
            log.accept("[JOURNAL-PAIR] the settlement journal in " + journalArchiveDir + " has no record; paired with "
                    + archiveDir + " as id " + write(memberId, archiveDir, journalArchiveDir));
            return;
        }
        final Side journal = read(journalArchiveDir);
        final Side archive = read(archiveDir);
        final String reason;
        if (journal.problem() != null || archive.problem() != null) {
            reason = "JOURNAL_PAIR_UNREADABLE";
        } else if (journal.member() != memberId || archive.member() != memberId) {
            reason = "JOURNAL_OF_ANOTHER_MEMBER";
        } else if (!journal.id().equals(archive.id())) {
            reason = "JOURNAL_OF_ANOTHER_STATE";
        } else {
            return;
        }
        final File folder = journalArchiveDir.getAbsoluteFile().getParentFile();
        throw new Refused(reason, "the settlement journal in " + journalArchiveDir + " (" + journal + ") was not written"
                + " beside the member archive in " + archiveDir + " (" + archive + ") by member " + memberId
                + "; a reseed or a restore replaced one of them. This member stops and is not restarted. What to do:"
                + " set the journal folder " + folder + " aside (rename it, do not delete it: it can hold the only copy"
                + " of a record), then start this member. It journals into a new folder from its snapshot on.");
    }

    /**
     * Writes a new id into both folders, which exist; the journal's file first. Returns the id.
     */
    public static String write(final int memberId, final File archiveDir, final File journalArchiveDir) {
        if (memberId < 0 || memberId > 999_999) {
            throw new IllegalArgumentException("member " + memberId);
        }
        final byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        final String id = HexFormat.of().formatHex(random);
        final byte[] content = ("format=" + FORMAT + "\nmember=" + memberId + "\nid=" + id + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        try {
            writeForced(journalArchiveDir.toPath(), content);
            writeForced(archiveDir.toPath(), content);
        } catch (final IOException e) {
            throw new UncheckedIOException("the settlement journal in " + journalArchiveDir + " could not be paired with "
                    + archiveDir + ": " + e, e);
        }
        return id;
    }

    /** Whether a recording holds a record. Read from the catalog, whose stop positions the archive boot has set. */
    private static boolean hasRecords(final File journalArchiveDir) {
        final boolean[] found = {false};
        try {
            final String[] names = journalArchiveDir.list();
            if (names == null) {
                throw new IOException("the folder cannot be listed");
            }
            if (java.util.Arrays.stream(names).noneMatch(n -> n.endsWith(".rec") || n.equals("archive.catalog"))) {
                return false; // a new folder
            }
            CatalogView.listRecordings(journalArchiveDir, (controlSessionId, correlationId, recordingId, startTimestamp,
                    stopTimestamp, startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength,
                    mtuLength, sessionId, streamId, strippedChannel, originalChannel, sourceIdentity) ->
                    found[0] |= stopPosition == AeronArchive.NULL_POSITION || stopPosition > startPosition);
        } catch (final IOException | RuntimeException unreadable) {
            throw new Refused("JOURNAL_CATALOG_UNREADABLE", "whether the settlement journal in " + journalArchiveDir
                    + " holds records cannot be read (" + unreadable + "); this member stops and is not restarted. What"
                    + " to do: make the folder readable, or set " + journalArchiveDir.getAbsoluteFile().getParentFile()
                    + " aside (rename it, do not delete it), then start this member.");
        }
        return found[0];
    }

    private static Side read(final File dir) {
        final Path file = dir.toPath().resolve(FILE);
        if (!Files.exists(file)) {
            return new Side(-1, null, "no file " + FILE);
        }
        try {
            final Matcher m = CONTENT.matcher(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
            return m.matches() ? new Side(Integer.parseInt(m.group(1)), m.group(2), null)
                    : new Side(-1, null, "its file " + FILE + " is damaged");
        } catch (final IOException e) {
            return new Side(-1, null, "its file " + FILE + " cannot be read: " + e);
        }
    }

    private static void writeForced(final Path dir, final byte[] content) throws IOException {
        final Path file = dir.resolve(FILE);
        final Path temporary = dir.resolve(FILE + ".tmp");
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            final ByteBuffer bytes = ByteBuffer.wrap(content);
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (FileChannel folder = FileChannel.open(dir, StandardOpenOption.READ)) {
            folder.force(true);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.InfrastructureConstants;
import com.match.infrastructure.mejournal.generated.MessageHeaderDecoder;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.concurrent.UnsafeBuffer;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Test-scope reader of one node's ME journal archive (schema 4): every recording on the
 * settlement journal stream, replayed from its start to its current end over UDP into the
 * caller's media driver, through the journal archive's control port. One frame per Aeron
 * message, exactly as the writer agent offered it. Reusable by a {@code JournalProbe}.
 */
public final class MeJournalArchiveReader {

    /** One journal frame: its recording, the schema-4 head and the raw bytes. */
    public record Frame(long recordingId, long journalSeq, long meEpoch, long egressSeq, byte[] bytes) {
    }

    /**
     * One journal recording, its frames in recording order, and what its name says: the number of its first record and
     * the genesis the member knew (0: none). Read only with a name that its first record keeps.
     */
    public record Recording(long recordingId, long startPosition, long endPosition, List<Frame> frames,
                            long firstSeq, long genesisId) {
        public Recording {
            if (startPosition == 0 && !frames.isEmpty() && frames.get(0).journalSeq() != firstSeq
                    || !frames.isEmpty() && frames.get(0).journalSeq() < firstSeq) {
                throw new IllegalStateException("recording " + recordingId + " is named from " + firstSeq
                        + " and starts at " + frames.get(0).journalSeq());
            }
        }
    }

    private static final java.util.regex.Pattern NAME =
            java.util.regex.Pattern.compile("mej\\.v1\\.s([1-9][0-9]*)\\.g(0|[1-9][0-9]*)");

    /** The first record's number and the genesis in the name a recording's channel carries. */
    static long[] nameOf(final String originalChannel) {
        final String alias = String.valueOf(io.aeron.ChannelUri.parse(originalChannel).get("alias"));
        final java.util.regex.Matcher m = NAME.matcher(alias);
        if (!m.matches()) {
            throw new IllegalStateException("a journal recording without a name: " + originalChannel);
        }
        return new long[] {Long.parseLong(m.group(1)), Long.parseLong(m.group(2))};
    }

    private static final int REPLAY_STREAM_ID = 4_099;
    private static final long REPLAY_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(20);

    private final String aeronDirectoryName;

    /** @param aeronDirectoryName the caller's (test JVM's) media driver */
    public MeJournalArchiveReader(final String aeronDirectoryName) {
        this.aeronDirectoryName = aeronDirectoryName;
    }

    /** Every journal recording of the archive at {@code localhost:controlPort}, in recording-id order. */
    public List<Recording> read(final int controlPort) {
        try (AeronArchive archive = AeronArchive.connect(new AeronArchive.Context()
                .aeronDirectoryName(aeronDirectoryName)
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + controlPort)
                .controlRequestStreamId(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID)
                .controlResponseChannel("aeron:udp?endpoint=localhost:0")
                // a remote reader of the journal archive: the GATEWAY reader credential (replay and catalog only)
                .credentialsSupplier(com.match.infrastructure.persistence.TestAuth.credentialsOf(
                        com.match.infrastructure.auth.ArchiveAuthority.JOURNAL_READER).archiveSupplier())
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(10)))) {
            final List<long[]> descriptors = new ArrayList<>(); // {recordingId, start, stop, first number, genesis}
            archive.listRecordingsForUri(0, 1_000, "aeron:ipc", InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID,
                    (controlSessionId, correlationId, recordingId, startTimestamp, stopTimestamp, startPosition,
                     stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId,
                     streamId, strippedChannel, originalChannel, sourceIdentity) ->
                            descriptors.add(new long[] {recordingId, startPosition, stopPosition,
                                nameOf(originalChannel)[0], nameOf(originalChannel)[1]}));
            descriptors.sort((x, y) -> Long.compare(x[0], y[0]));
            final List<Recording> out = new ArrayList<>();
            for (final long[] d : descriptors) {
                long end = d[2];
                if (end == AeronArchive.NULL_POSITION) {
                    end = archive.getRecordingPosition(d[0]);
                    if (end == AeronArchive.NULL_POSITION) {
                        end = archive.getStopPosition(d[0]);
                    }
                }
                out.add(new Recording(d[0], d[1], end, replay(archive, d[0], d[1], end), d[3], d[4]));
            }
            return out;
        }
    }

    private static List<Frame> replay(final AeronArchive archive, final long recordingId, final long start,
                                      final long end) {
        final List<Frame> frames = new ArrayList<>();
        if (end <= start) {
            return frames;
        }
        final long[] reached = {start};
        final FragmentHandler handler = (buffer, offset, length, header) -> {
            final byte[] bytes = new byte[length];
            buffer.getBytes(offset, bytes);
            frames.add(frame(recordingId, bytes));
            reached[0] = header.position();
        };
        final String channel = "aeron:udp?endpoint=localhost:" + freeUdpPort();
        try (Subscription replay = archive.replay(recordingId, start, end - start, channel, REPLAY_STREAM_ID)) {
            final long deadline = System.currentTimeMillis() + REPLAY_TIMEOUT_MS;
            while (reached[0] < end) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("journal replay of recording " + recordingId + " reached "
                            + reached[0] + " of " + end);
                }
                if (replay.poll(handler, 256) == 0) {
                    try {
                        Thread.sleep(1);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        return Collections.unmodifiableList(frames);
    }

    static Frame frame(final long recordingId, final byte[] bytes) {
        final UnsafeBuffer b = new UnsafeBuffer(bytes);
        final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(b, 0);
        if (h.schemaId() != 4 || h.version() != 3) {
            throw new IllegalStateException("journal frame is not schema 4 v3: schemaId=" + h.schemaId()
                    + " version=" + h.version());
        }
        final int head = MessageHeaderDecoder.ENCODED_LENGTH;
        return new Frame(recordingId, b.getLong(head, ByteOrder.LITTLE_ENDIAN),
                b.getLong(head + 8, ByteOrder.LITTLE_ENDIAN), b.getLong(head + 16, ByteOrder.LITTLE_ENDIAN), bytes);
    }

    private static int freeUdpPort() {
        return com.match.TestPorts.port();
    }

    /** The highest journalSeq across every recording, 0 when there is none. */
    public static long maxSeq(final List<Recording> recordings) {
        long max = 0;
        for (final Recording r : recordings) {
            for (final Frame f : r.frames()) {
                max = Math.max(max, f.journalSeq());
            }
        }
        return max;
    }
}

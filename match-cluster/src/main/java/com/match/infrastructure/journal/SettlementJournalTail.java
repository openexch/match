// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.openexchange.cluster.journal.JournalTail;
import com.openexchange.cluster.journal.RecordedJournalTail;
import com.openexchange.cluster.journal.RecordingTail;
import com.openexchange.cluster.journal.TailReadBudget;
import com.openexchange.cluster.shadow.ShadowReplay;
import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import org.agrona.concurrent.NanoClock;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Up to which {@code journalSeq} this member's disk holds every record above its newest snapshot, for the decision
 * whether a restored state may be ahead of the snapshot position: what such a state holds already is never applied again,
 * so a record that is missing below it stays missing. The highest number alone does not tell. A publication that is lost
 * can lose its last records, and the next recording starts behind them.
 *
 * <p>Each recording says in its name where it starts ({@link JournalWriterAgent}), holds every number from there to its
 * last record, and answers only for the numbers below the start of every later one: a reader takes the rest from the
 * later one. So the answer is the last number before the first gap. A gap whose next record was made at or before the
 * snapshot position does not count: no restart applies those entries again, with or without a skip. One whose next
 * record is above it counts, also when only its last numbers could be written again.</p>
 *
 * <p>The settlement journal has an archive of its own, so every read opens a client of that archive and
 * closes it again; the member archive the kit hands in is not used. The reads are rare: one at a restore, and one per
 * housekeeping wake while a shadow stands ahead of the newest snapshot.
 *
 * <p>A member without a journal has no record that could be missing: nothing it skips leaves a hole.</p>
 */
public final class SettlementJournalTail implements JournalTail {

    private static final String CHANNEL = "aeron:ipc";
    private static final Pattern NAME = Pattern.compile("[?|]alias=mej\\.v1\\.s([0-9]{1,18})\\.g-?[0-9]+(\\||$)");

    private final Supplier<AeronArchive.Context> journalArchive;
    private final Aeron aeron;
    private final NanoClock clock;
    private final RecordingTail<Long> tail;
    private final TailReadBudget budget;
    private final LongSupplier snapshotPosition;
    private int answered;

    private SettlementJournalTail(final Supplier<AeronArchive.Context> journalArchive, final Aeron aeron,
                                  final NanoClock clock, final RecordingTail<Long> tail, final TailReadBudget budget,
                                  final LongSupplier snapshotPosition) {
        this.journalArchive = journalArchive;
        this.aeron = aeron;
        this.clock = clock;
        this.tail = tail;
        this.budget = budget;
        this.snapshotPosition = snapshotPosition;
    }

    /**
     * A memory over several reads, for one owner thread.
     *
     * @param journalArchive the journal archive's client contexts; null (now, at a read) on a member without a journal
     * @param snapshotPosition the log position of this member's newest snapshot, asked at a read
     */
    public static JournalTail.Memory memory(final Supplier<Supplier<AeronArchive.Context>> journalArchive,
                                            final LongSupplier snapshotPosition) {
        final RecordingTail<Long> tail = RecordedJournalTail.newTail(MatchJournalProfiles.JOURNAL_SEQ_OFFSET);
        return new JournalTail.Memory() {
            @Override
            public JournalTail reader(final Aeron aeron, final AeronArchive memberArchive, final NanoClock clock,
                                      final TailReadBudget budget) {
                return new SettlementJournalTail(journalArchive.get(), aeron, clock, tail, budget,
                        snapshotPosition);
            }

            @Override
            public long replayBytes() {
                return tail.replayBytes();
            }
        };
    }

    @Override
    public Result read(final long timeoutNs) {
        answered = 0;
        if (journalArchive == null) {
            return new Known(Long.MAX_VALUE, 0, 0);
        }
        final long startNs = clock.nanoTime();
        try (AeronArchive archive = AeronArchive.connect(journalArchive.get().aeron(aeron).ownsAeronClient(false))) {
            final RecordedJournalTail recorded = new RecordedJournalTail(aeron, archive, clock, CHANNEL,
                    com.match.infrastructure.InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID, tail, budget);
            final Result result = recorded.read(timeoutNs - (clock.nanoTime() - startNs));
            answered = recorded.answered();
            return result instanceof Known known ? withoutGap(known, archive, startNs + timeoutNs) : result;
        } catch (final RuntimeException unreadable) {
            return new Unknown("the settlement journal archive: " + unreadable, TailReadBudget.isDeadline(unreadable));
        }
    }

    /** A recording: the number in its name, and its last record; {@code last < first} while it is empty. */
    private record Part(long id, long first, long last, long start, long stop, int termLength) {
        Part to(final long lastNumber, final long stopPosition) {
            return new Part(id, first, lastNumber, start, stopPosition, termLength);
        }
    }

    private Result withoutGap(final Known known, final AeronArchive archive, final long deadlineNs) {
        final List<Part> parts = parts(archive, deadlineNs);
        final List<Part> held = new ArrayList<>();
        long limit = Long.MAX_VALUE;
        for (int i = parts.size() - 1; i >= 0; i--) { // the newest first: it limits the ones before it
            final Part p = parts.get(i);
            final long last = Math.min(p.last(), limit - 1);
            if (last >= p.first()) {
                held.add(0, p.to(last, p.stop()));
            }
            limit = Math.min(limit, p.first());
        }
        final long snapshot = snapshotPosition.getAsLong();
        long end = 0;
        for (final Part p : held) {
            if (p.first() > end + 1) {
                final long madeAt = firstLogPosition(archive, p, deadlineNs);
                if (madeAt > snapshot) {
                    System.out.println("[restore] settlement journal: records " + (end + 1) + "-" + (p.first() - 1)
                            + " are in no recording and the next one was made at " + madeAt + ", after the snapshot at "
                            + snapshot + ": only the numbers up to " + end + " count, a replay of the log writes the rest");
                    break;
                }
            }
            end = p.last();
        }
        return new Known(end, known.recordings(), known.active());
    }

    /** Every recording of the journal, oldest first, with its last record. */
    private List<Part> parts(final AeronArchive archive, final long deadlineNs) {
        final List<Part> listed = new ArrayList<>();
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, CHANNEL,
                com.match.infrastructure.InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID,
                (controlSessionId, correlationId, recordingId, startTimestamp, stopTimestamp, startPosition, stopPosition,
                        initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, streamId,
                        strippedChannel, originalChannel, sourceIdentity) -> listed.add(new Part(recordingId,
                                firstNumber(recordingId, originalChannel), 0, startPosition, stopPosition,
                                termBufferLength)));
        listed.sort(Comparator.comparingLong(Part::id));
        final List<Part> parts = new ArrayList<>();
        for (final Part p : listed) {
            long stop = p.stop();
            if (stop == AeronArchive.NULL_POSITION
                    && (stop = archive.getRecordingPosition(p.id())) == AeronArchive.NULL_POSITION) {
                stop = archive.getStopPosition(p.id()); // it stopped since the listing
            }
            if (stop <= p.start()) {
                parts.add(p.to(p.first() - 1, stop));
                continue;
            }
            final Long last = lastNumber(archive, p, stop, deadlineNs);
            if (last == null || last < p.first()) {
                throw new IllegalStateException("recording " + p.id() + " is named from " + p.first()
                        + " and its last record is " + last);
            }
            parts.add(p.to(last, stop));
        }
        return parts;
    }

    /** Replays nothing for a recording that did not grow since the read before: {@link #tail} knows it. */
    private Long lastNumber(final AeronArchive archive, final Part p, final long stop, final long deadlineNs) {
        final long want = TailReadBudget.estimate(p.start(), stop, p.termLength(), tail.resumePosition(p.id()));
        budget.acquireOrThrow(want, deadlineNs);
        final long before = tail.replayBytes();
        try {
            return tail.last(new ShadowReplay(aeron, archive, clock), p.id(), p.start(), stop, p.termLength(),
                    deadlineNs);
        } finally {
            budget.settle(want, tail.replayBytes() - before);
        }
    }

    /** The log position of the oldest record a recording still holds: retention may have taken the ones before it. */
    private long firstLogPosition(final AeronArchive archive, final Part p, final long deadlineNs) {
        budget.acquireOrThrow(Math.min(p.stop() - p.start(), p.termLength() / 2), deadlineNs);
        final long[] position = {Long.MIN_VALUE};
        new ShadowReplay(aeron, archive, clock).readAll(p.id(), p.start(), p.stop(),
                (buffer, offset, length, header) -> {
                    if (position[0] == Long.MIN_VALUE) {
                        position[0] = buffer.getLong(offset + MatchJournalProfiles.LOG_POSITION, ByteOrder.LITTLE_ENDIAN);
                    }
                }, () -> position[0] != Long.MIN_VALUE, deadlineNs);
        if (position[0] == Long.MIN_VALUE) {
            throw new IllegalStateException("no record at the start of recording " + p.id());
        }
        return position[0];
    }

    private static long firstNumber(final long recordingId, final String channel) {
        final Matcher name = NAME.matcher(channel);
        if (!name.find()) {
            throw new IllegalStateException("recording " + recordingId + " does not say where it starts: " + channel);
        }
        return Long.parseLong(name.group(1));
    }

    @Override
    public int answered() {
        return answered;
    }
}

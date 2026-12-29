// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.Logger;
import com.match.infrastructure.mejournal.generated.MessageHeaderEncoder;
import com.match.infrastructure.mejournal.generated.TradeEncoder;
import com.openexchange.cluster.ArchiveSessions;
import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.status.RecordingPos;
import org.agrona.CloseHelper;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.ControlledMessageHandler;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.status.CountersReader;

import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Drains the {@link SettlementJournal} ring into a RECORDED exclusive publication on the
 * node's journal archive (the second, disk-backed archive — see InfrastructureConstants).
 *
 * Runs on its own AgentRunner thread (backoff idle): the cluster service thread never
 * touches Aeron or the archive for journaling, it only writes the in-memory ring.
 *
 * Every recording says where it starts, from the moment it exists: its channel carries the alias
 * {@code mej.v1.s<number of its first record>.g<genesisId>} (genesis 0: none yet), which the archive keeps in the
 * recording's descriptor. A reader needs it while the recording is empty: until then nothing else tells up to which
 * number an older recording of this member still holds. The first recording of a process starts at the number the
 * loaded snapshot leaves off, so the writer opens it only once the service has loaded its state
 * ({@link SettlementJournal#startsAt}); one that replaces a lost publication starts after the last record that
 * publication took (what of it the archive then lacks is a hole of the older recording, see {@link Loss}). A first
 * record with another number is not written and ends the member. A purge moves a recording's start position, never its
 * name: the name says which numbers it answers for, the start position which of them are still there.
 *
 * The writer keeps no index of what it wrote: the recording is its own index. Journal retention
 * (cluster-kit {@code JournalRetention}, run inside this member) reads a record's
 * {@code (meEpoch, journalSeq)} from the recording at a segment base.
 *
 * Failure policy: never drop. A record leaves the ring only once the publication took it: while the
 * archive connection or the publication is unavailable the agent retries and the ring absorbs the burst; if
 * the ring also fills, {@link SettlementJournal} blocks the service thread (loudly) — the node degrades to a
 * lagging replica rather than losing a settlement.
 *
 * It follows the archive's recorded position and tells the journal's {@link JournalWait} when every record it ever gave
 * to a publication is in the archive: a snapshot waits for that. A lost publication is part of it: what it took and the
 * archive had not confirmed is checked against the stopped recording over the next connection.
 */
public final class JournalWriterAgent implements Agent {

    private static final Logger log = Logger.getLogger(JournalWriterAgent.class);

    private static final int DRAIN_LIMIT = 64;
    private static final long CONNECT_RETRY_NS = TimeUnit.SECONDS.toNanos(1);
    /** Between two looks at the recording of a lost publication. */
    private static final long LOSS_CHECK_NS = TimeUnit.MILLISECONDS.toNanos(10);
    /** Between two reads of the archive session: the archive ends one whose answers and pings nobody reads. */
    private static final long SESSION_READ_NS = TimeUnit.SECONDS.toNanos(1);

    // every record starts with its journalSeq and meEpoch
    private static final int JOURNAL_SEQ_OFFSET =
            MessageHeaderEncoder.ENCODED_LENGTH + TradeEncoder.journalSeqEncodingOffset();
    private static final int EPOCH_OFFSET = MessageHeaderEncoder.ENCODED_LENGTH + TradeEncoder.meEpochEncodingOffset();

    /** A lost publication whose last records the archive had not confirmed: up to where its recording must reach. */
    private record Loss(int sessionId, long position) {
    }

    private final SettlementJournal journal;
    private final OneToOneRingBuffer ring;
    private final JournalWait writerWait;
    private final Supplier<AeronArchive.Context> archiveClientContext;
    private final String channel;
    private final int streamId;
    // Drill seam: doWork does nothing while false. Production passes a constant true.
    private final BooleanSupplier drainGate;
    /** One handler for every poll: a method reference at the call would be a new object per poll, empty ones included. */
    private final ControlledMessageHandler handler = this::onRingMessage;
    /** Oldest first; empty but for the time after a publication was lost. */
    private final ArrayDeque<Loss> losses = new ArrayDeque<>();
    private long nextLossCheckNs = System.nanoTime();

    private long nextSessionReadNs = System.nanoTime();

    private AeronArchive archive;
    private ExclusivePublication publication;
    private CountersReader counters;
    private long archiveId;
    private int recordingCounterId = CountersReader.NULL_COUNTER_ID;
    /** The publication's position after the last record it took, and the part of it the archive has recorded. */
    private long offered;
    private long recorded;
    /** The number after the last record a publication took, and the genesis of that record; 0: nothing known yet. */
    private long nextSeq;
    private long genesisId;
    /** The publication took its first record. */
    private boolean begun;
    /** The archive lists the publication's recording, and the journal knows it. */
    private boolean listed;
    private boolean refused;
    private String lostReason;
    /** Monotonic, as every time here: a wall clock that is set back would hold the writer off for as long. */
    private long nextConnectNs = System.nanoTime();

    private volatile long writtenEntries;
    private volatile long journalPosition;
    private volatile long connectFailures;
    private volatile long reconnects;

    public JournalWriterAgent(
            final SettlementJournal journal,
            final Supplier<AeronArchive.Context> archiveClientContext,
            final String channel,
            final int streamId) {
        this(journal, archiveClientContext, channel, streamId, () -> true);
    }

    /** As above with a drain gate (the drills hold it; production never does). */
    JournalWriterAgent(
            final SettlementJournal journal,
            final Supplier<AeronArchive.Context> archiveClientContext,
            final String channel,
            final int streamId,
            final BooleanSupplier drainGate) {
        if (ChannelUri.parse(channel).containsKey(CommonContext.ALIAS_PARAM_NAME)) {
            throw new IllegalArgumentException("the settlement journal channel " + channel
                    + " has an alias; the writer names its recordings there");
        }
        this.drainGate = drainGate;
        this.journal = journal;
        this.ring = journal.ringBuffer();
        this.writerWait = journal.writerWait();
        this.archiveClientContext = archiveClientContext;
        this.channel = channel;
        this.streamId = streamId;
    }

    @Override
    public int doWork() {
        writerWait.writerRuns();
        if (refused || !drainGate.getAsBoolean()) {
            return 0;
        }
        if (publication == null) {
            return tryConnect() ? 1 : 0;
        }
        readSession();
        final int confirmed = confirmLosses() + confirmRecorded();
        tellListed();
        final int work = confirmed + ring.controlledRead(handler, DRAIN_LIMIT);
        if (lostReason != null) {
            dropPublication();
            return 1;
        }
        return work;
    }

    /**
     * Connect lazily with a retry cadence so a slow-starting journal archive never blocks
     * node boot; the ring buffers entries in the meantime.
     */
    private boolean tryConnect() {
        if (nextSeq == 0) {
            final SettlementJournal.Start start = journal.start();
            if (start == null) {
                return false; // the service loads its state
            }
            nextSeq = start.journalSeq();
            genesisId = start.genesisId();
        }
        final long nowNs = System.nanoTime();
        if (nowNs - nextConnectNs < 0) {
            return false;
        }
        nextConnectNs = nowNs + CONNECT_RETRY_NS;
        try {
            archive = AeronArchive.connect(archiveClientContext.get());
            // No wait for the recording to start: the archive's recording subscription is the only subscriber of
            // this ipc stream on the node's driver, so an offer answers NOT_CONNECTED (and is retried) until the
            // recording is there, and no frame can go out unrecorded.
            final String named = named(channel, nextSeq, genesisId);
            publication = archive.addRecordedExclusivePublication(named, streamId);
            begun = false;
            counters = archive.context().aeron().countersReader();
            archiveId = archive.archiveId();
            offered = publication.position();
            recorded = offered;
            log.info("Settlement journal writer connected: channel=" + named
                    + " stream=" + streamId + " session=" + publication.sessionId());
            return true;
        } catch (Exception e) {
            connectFailures = connectFailures + 1;
            closeClients();
            log.error("Settlement journal archive connect failed (attempt "
                    + connectFailures + "): " + e.getMessage());
            return false;
        }
    }

    /** The channel of a recording whose first record is {@code firstSeq}. */
    static String named(final String channel, final long firstSeq, final long genesisId) {
        final ChannelUri uri = ChannelUri.parse(channel);
        uri.put(CommonContext.ALIAS_PARAM_NAME, "mej.v1.s" + firstSeq + ".g" + genesisId);
        return uri.toString();
    }

    /**
     * ABORT leaves the entry in the ring: a transient negative result (BACK_PRESSURED, NOT_CONNECTED, ADMIN_ACTION) is
     * tried again on the next duty cycle, a CLOSED or MAX_POSITION_EXCEEDED one after the publication was replaced.
     */
    private ControlledMessageHandler.Action onRingMessage(
            final int msgTypeId, final MutableDirectBuffer buffer, final int index, final int length) {
        final long seq = buffer.getLong(index + JOURNAL_SEQ_OFFSET, ByteOrder.LITTLE_ENDIAN);
        final long epoch = buffer.getLong(index + EPOCH_OFFSET, ByteOrder.LITTLE_ENDIAN);
        if (!begun && (seq != nextSeq || genesisId != 0 && epoch != genesisId)) {
            refused = true;
            writerWait.refused("NUMBER MISMATCH: the recording is named from " + nextSeq + " of genesis " + genesisId
                    + ", its first record is " + seq + " of genesis " + epoch
                    + "; nothing is written to it and this member stops");
            return ControlledMessageHandler.Action.ABORT;
        }
        final long result;
        try {
            result = publication.offer(buffer, index, length);
        } catch (final RuntimeException failed) {
            // thrown on, it would take the entry out of the ring
            lostReason = "offer failed: " + failed;
            return ControlledMessageHandler.Action.ABORT;
        }
        if (result > 0) {
            begun = true;
            nextSeq = seq + 1;
            genesisId = epoch;
            offered = result;
            journalPosition = result;
            writerWait.offered();
            writtenEntries = writtenEntries + 1;
            return ControlledMessageHandler.Action.COMMIT;
        }
        if (result == Publication.CLOSED) {
            lostReason = "closed";
        } else if (result == Publication.MAX_POSITION_EXCEEDED) {
            lostReason = "max position exceeded";
        }
        return ControlledMessageHandler.Action.ABORT;
    }

    /**
     * Keeps the archive session alive: the writer asks it nothing for as long as its publication lives. One that has
     * ended all the same is left alone: the recording goes on without it, and the publication is the client's.
     */
    private void readSession() {
        final long nowNs = System.nanoTime();
        if (nowNs - nextSessionReadNs >= 0) {
            nextSessionReadNs = nowNs + SESSION_READ_NS;
            ArchiveSessions.read(archive);
        }
    }

    /**
     * Says once that the archive lists the recording in use: its position counter is there, which the archive makes after
     * the entry in its catalog. Not while the recording of a lost publication may still lack records this one goes past.
     */
    private void tellListed() {
        if (listed || !losses.isEmpty()) {
            return;
        }
        if (recordingCounterId == CountersReader.NULL_COUNTER_ID) {
            recordingCounterId = RecordingPos.findCounterIdBySession(counters, publication.sessionId(), archiveId);
            if (recordingCounterId == CountersReader.NULL_COUNTER_ID) {
                return;
            }
        }
        listed = true;
        writerWait.recordingListed();
    }

    /** Reads how far the archive has recorded this publication. */
    private int confirmRecorded() {
        if (recorded == offered) {
            return 0;
        }
        if (recordingCounterId == CountersReader.NULL_COUNTER_ID) {
            recordingCounterId = RecordingPos.findCounterIdBySession(counters, publication.sessionId(), archiveId);
            if (recordingCounterId == CountersReader.NULL_COUNTER_ID) {
                return 0;
            }
        }
        if (counters.getCounterState(recordingCounterId) != CountersReader.RECORD_ALLOCATED
                || counters.getCounterTypeId(recordingCounterId) != RecordingPos.RECORDING_POSITION_TYPE_ID) {
            recordingCounterId = CountersReader.NULL_COUNTER_ID;
            return 0;
        }
        final long position = counters.getCounterValue(recordingCounterId);
        if (position <= recorded) {
            return 0;
        }
        recorded = Math.min(position, offered);
        writerWait.recorded(recorded == offered && losses.isEmpty());
        return 1;
    }

    /**
     * What a lost publication took and the archive had not confirmed: its recording goes on to the end of what the
     * publication holds and then stops, so it is asked for until it reached the position or stopped short of it.
     */
    private int confirmLosses() {
        if (losses.isEmpty() || System.nanoTime() - nextLossCheckNs < 0) {
            return 0;
        }
        nextLossCheckNs = System.nanoTime() + LOSS_CHECK_NS;
        final Loss loss = losses.peek();
        final long reached;
        final boolean stopped;
        try {
            final long recordingId = archive.findLastMatchingRecording(0, "aeron:ipc", streamId, loss.sessionId());
            final long stop = recordingId == Aeron.NULL_VALUE ? 0 : archive.getStopPosition(recordingId);
            stopped = stop != AeronArchive.NULL_POSITION;
            reached = stopped ? stop : archive.getRecordingPosition(recordingId);
        } catch (final RuntimeException failed) {
            lostReason = "the recording of the lost publication could not be read: " + failed;
            return 0;
        }
        if (reached < loss.position() && !stopped) {
            return 0;
        }
        losses.poll();
        if (reached < loss.position()) {
            final String why = "the recording of a lost publication stopped at " + reached + ", the publication took"
                    + " records up to " + loss.position();
            log.error("SETTLEMENT JOURNAL RECORDS MISSING: " + why
                    + "; the next restart that replays them writes them again");
            writerWait.missing(why);
        }
        writerWait.recorded(recorded == offered && losses.isEmpty());
        return 1;
    }

    /**
     * The publication is unusable: close it and the archive client and connect again on a later duty cycle. The entry
     * that found it so is still in the ring; what the publication took stays with the old recording, which the archive
     * writes to its end.
     */
    private void dropPublication() {
        reconnects = reconnects + 1;
        log.error("Settlement journal publication unusable (" + lostReason + ") at position " + journalPosition + ", "
                + (offered - recorded) + " bytes offered but not confirmed recorded; reconnecting, entries preserved"
                + " and retried (reconnects=" + reconnects + ")");
        lostReason = null;
        if (recorded < offered) {
            losses.add(new Loss(publication.sessionId(), offered));
        }
        closeClients();
    }

    private void closeClients() {
        listed = false;
        writerWait.recordingLost(); // first: no reader of the tail goes by a recording that is about to end
        CloseHelper.quietClose(publication);
        CloseHelper.quietClose(archive);
        publication = null;
        archive = null;
        counters = null;
        recordingCounterId = CountersReader.NULL_COUNTER_ID;
        offered = 0;
        recorded = 0;
    }

    public long writtenEntries() {
        return writtenEntries;
    }

    public long journalPosition() {
        return journalPosition;
    }

    /** Count of publications replaced because they were unusable. */
    public long reconnects() {
        return reconnects;
    }

    @Override
    public void onClose() {
        closeClients();
    }

    @Override
    public String roleName() {
        return "settlement-journal-writer";
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.InfrastructureConstants;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.match.infrastructure.mejournal.generated.CommandReleaseDecoder;
import com.match.infrastructure.mejournal.generated.EngineConfigDecoder;
import com.match.infrastructure.mejournal.generated.MarketAddedDecoder;
import com.match.infrastructure.mejournal.generated.MessageHeaderDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import com.match.infrastructure.mejournal.generated.TradeDecoder;
import com.openexchange.cluster.journal.JournalProfile;
import com.openexchange.cluster.journal.JournalReaders;
import com.openexchange.cluster.journal.JournalRetention;
import org.agrona.BitUtil;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The matching engine's one journal, the settlement journal, as the kit's journal retention reads it: where it is
 * recorded and where its records carry {@code journalSeq}, the epoch and the log position. Every offset comes from
 * the generated decoders, so a schema change moves it here with the codec.
 *
 * <p>All six records of schema 4 start with {@code journalSeq}, {@code meEpoch}, {@code egressSeq}. The epoch is
 * {@code meEpoch}: the {@code genesisId} of the recorded {@code EngineConfig}, the same number the member publishes
 * as its genesis. The log position is {@code egressSeq}: the position in the cluster log of the frame end of the
 * command that produced the record. A record is one unfragmented frame of at most
 * {@link SettlementJournal#MAX_FRAME_LENGTH} bytes.</p>
 */
public final class MatchJournalProfiles {

    /** The settlement journal's name in settings, reader files and metrics. */
    public static final String SETTLEMENT_NAME = JournalReaders.MATCH_SETTLEMENT;

    private static final int HEADER = MessageHeaderDecoder.ENCODED_LENGTH;
    private static final int DATA_HEADER_LENGTH = 32;
    private static final int FRAME_ALIGNMENT = 32;
    /** Where every record carries its {@code journalSeq}, the SBE header included. */
    static final int JOURNAL_SEQ_OFFSET = HEADER + TradeDecoder.journalSeqEncodingOffset();
    static final int LOG_POSITION = HEADER + TradeDecoder.egressSeqEncodingOffset();

    /** The largest aligned frame of one record, data header included. */
    public static final int MAX_FRAME_LENGTH =
            BitUtil.align(SettlementJournal.MAX_FRAME_LENGTH + DATA_HEADER_LENGTH, FRAME_ALIGNMENT);

    /** Stream 4001 of the member's journal archive, schema 4. */
    public static final JournalProfile SETTLEMENT = new JournalProfile(SETTLEMENT_NAME,
            InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID, "aeron:ipc", TradeDecoder.SCHEMA_ID,
            JOURNAL_SEQ_OFFSET, HEADER + TradeDecoder.meEpochEncodingOffset(),
            Map.of(TradeDecoder.TEMPLATE_ID, LOG_POSITION,
                    TerminalDecoder.TEMPLATE_ID, LOG_POSITION,
                    CommandOutcomeDecoder.TEMPLATE_ID, LOG_POSITION,
                    CommandReleaseDecoder.TEMPLATE_ID, LOG_POSITION,
                    EngineConfigDecoder.TEMPLATE_ID, LOG_POSITION,
                    MarketAddedDecoder.TEMPLATE_ID, LOG_POSITION),
            0, MAX_FRAME_LENGTH)
            // the engine journals nothing of an epoch before it is bound to it (pre-config frames are rejected
            // without a record, an epoch is never rebound): a recording that starts at epoch 0 and ends in this
            // genesis is not this engine's doing and is never purged
            .strictStartEpoch();

    /** The engine's journals, in the order the retention passes them. */
    public static final List<JournalProfile> ALL = List.of(SETTLEMENT);

    private MatchJournalProfiles() {
    }

    /**
     * The reader that settles the journal's fills into the core: {@code ct-bridge}, whose cursor is the lowest
     * {@code core_feed_cursor} (the core's replicated applied journal seq) over the core members, delivered to every
     * member by the reader pusher. The journal carries the fills the core settles, so a member that prunes it without
     * this reader in its required set could purge a fill before the core applied it.
     */
    public static final String SETTLEMENT_READER = "ct-bridge";

    /**
     * The settlement journal's release-forbidden readers ({@code JournalRetention.Settings.releaseForbidden}):
     * {@link #SETTLEMENT_READER}, whose unapplied records are fills the core has not settled. Its bound is what it
     * applied; a file of it that carries any release ({@code JournalReaderTool release}, or edited by hand) holds the
     * journal ({@code RELEASE_FORBIDDEN}), a missing file of it holds the journal ({@code MISSING}) whatever
     * {@code JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT} says, and the tool refuses to release or remove it.
     */
    public static final Set<String> RELEASE_FORBIDDEN = Set.of(SETTLEMENT_READER);

    /**
     * A refused journal retention setting: exit {@value #EXIT_CONFIG} ({@code EngineLifecycle.EXIT_CONFIG}), which the
     * units never restart. An {@link IllegalArgumentException}, so a caller that catches that still sees it.
     */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        Refused(final String reason, final Throwable cause) {
            super("[JOURNAL-RETENTION] REFUSED " + reason, cause);
        }

        public int exitCode() {
            return EXIT_CONFIG;
        }
    }

    /** The exit status of a refused setting (cluster-kit's {@code EngineLifecycle.EXIT_CONFIG}). */
    public static final int EXIT_CONFIG = 78;

    /**
     * The journal retention settings of this process ({@code JOURNAL_RETENTION_SETTLEMENT}, its required readers,
     * the poll, the pass budget and the two alarm bounds), checked before anything is launched, with the settlement
     * journal's release-forbidden readers ({@link #RELEASE_FORBIDDEN}) declared.
     *
     * @param journalEnabled whether this member writes the settlement journal ({@code SETTLEMENT_JOURNAL_ENABLED})
     * @throws Refused naming a missing, malformed or out-of-range setting; a mode other than {@code off} on a member
     *                 that writes no journal (a mode that could never act); or a mode other than {@code off} whose
     *                 required readers are {@code none} or do not include {@link #SETTLEMENT_READER}
     */
    public static JournalRetention.Settings checkBoot(final boolean journalEnabled) {
        try {
            return check(JournalRetention.Settings.fromEnv(SETTLEMENT_NAME), journalEnabled);
        } catch (final Refused refused) {
            throw refused;
        } catch (final IllegalArgumentException refused) {
            throw new Refused(refused.getMessage(), refused);
        }
    }

    /**
     * The settings with this engine's release-forbidden declaration ({@link #RELEASE_FORBIDDEN} for the settlement
     * journal), which the kit requires of every journal before the retention agent is built. Every mode carries it.
     */
    static JournalRetention.Settings declared(final JournalRetention.Settings settings) {
        return settings.releaseForbidden(SETTLEMENT_NAME, RELEASE_FORBIDDEN);
    }

    /** As {@link #checkBoot} for settings already read (tests). */
    static JournalRetention.Settings check(final JournalRetention.Settings read, final boolean journalEnabled) {
        final JournalRetention.Settings settings = declared(read);
        final JournalRetention.Mode mode = settings.mode(SETTLEMENT_NAME);
        if (mode == JournalRetention.Mode.OFF) {
            return settings;
        }
        if (!journalEnabled) {
            throw new Refused("JOURNAL_RETENTION_SETTLEMENT=" + mode.text() + " on a member that"
                    + " writes no settlement journal (SETTLEMENT_JOURNAL_ENABLED is not true): there is no journal"
                    + " to retain. Enable the journal or leave the mode off", null);
        }
        // The settlement journal carries the fills the core settles: a member that prunes it (any mode but off) holds
        // it for the reader that settles them, never for no reader at all.
        final Set<String> readers = settings.requiredReaders(SETTLEMENT_NAME);
        if (readers.isEmpty()) {
            throw new Refused("JOURNAL_RETENTION_SETTLEMENT=" + mode.text() + " with"
                    + " JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT=" + JournalRetention.Settings.NO_READERS
                    + ": the settlement journal carries the fills the core settles; name its readers, "
                    + SETTLEMENT_READER + " among them, or leave the mode off", null);
        }
        if (!readers.contains(SETTLEMENT_READER)) {
            throw new Refused("JOURNAL_RETENTION_SETTLEMENT=" + mode.text() + " with"
                    + " JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT=" + String.join(",", readers)
                    + ": the required readers must include " + SETTLEMENT_READER + ", the reader that settles the"
                    + " journal's fills into the core", null);
        }
        return settings;
    }
}

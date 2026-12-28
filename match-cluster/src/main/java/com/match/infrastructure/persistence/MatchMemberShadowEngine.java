// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.journal.SettlementJournalTail;
import com.openexchange.cluster.journal.JournalTail;
import com.openexchange.cluster.member.MemberShadowEngine;
import com.openexchange.cluster.shadow.ShadowHeader;
import com.openexchange.cluster.shadow.ShadowSelfCheck;
import io.aeron.archive.client.AeronArchive;
import org.agrona.DirectBuffer;

import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** The matching engine's half of a member's shadow mode: its id, its name, the image check and the journal's tail. */
final class MatchMemberShadowEngine implements MemberShadowEngine {

    private final Supplier<Supplier<AeronArchive.Context>> journalArchive;
    private final LongSupplier snapshotPosition;

    /**
     * @param journalArchive   this member's journal archive as the service holds it at a read; it answers null without one
     * @param snapshotPosition the log position of this member's newest snapshot, asked at a read of its journal
     */
    MatchMemberShadowEngine(final Supplier<Supplier<AeronArchive.Context>> journalArchive,
                            final LongSupplier snapshotPosition) {
        this.journalArchive = Objects.requireNonNull(journalArchive, "journalArchive");
        this.snapshotPosition = Objects.requireNonNull(snapshotPosition, "snapshotPosition");
    }

    @Override
    public int engineId() {
        return ShadowHeader.ENGINE_MATCH;
    }

    @Override
    public String name() {
        return "match";
    }

    /**
     * Before an image is recorded: its envelope is whole and its checksum fits. The image is not restored into a second
     * engine, which would need the memory of all books once more. That two followers wrote equal images is what
     * verifies one.
     */
    @Override
    public ShadowSelfCheck selfCheck(final String logPrefix) {
        return new ShadowSelfCheck() {
            @Override
            public boolean verify(final DirectBuffer payload, final int length) {
                try {
                    SnapshotCodec.clusterTimeUnit(payload, 0, MatchLogApplier.imageLength(payload, length));
                    return true;
                } catch (final RuntimeException refused) {
                    System.err.println(logPrefix + " CRITICAL: the image just written does not read back: " + refused);
                    return false;
                }
            }
        };
    }

    @Override
    public JournalTail.Memory journalTail() {
        return SettlementJournalTail.memory(journalArchive, snapshotPosition);
    }
}

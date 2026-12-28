// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.journal.SettlementJournal;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;

import java.util.ArrayList;
import java.util.List;

/** Test scope: what a one-member service journals, read from the ring: the only place an order's outcome is told. */
final class JournalTap {

    final SettlementJournal journal = new SettlementJournal(1 << 20);
    private final List<byte[]> outcomes = new ArrayList<>();

    static JournalTap on(final AppClusteredService service) {
        final JournalTap tap = new JournalTap();
        service.setSettlementJournal(tap.journal);
        return tap;
    }

    private void drain() {
        journal.ringBuffer().read((type, buffer, index, length) -> {
            final byte[] frame = new byte[length];
            buffer.getBytes(index, frame);
            if (MeClusterHarness.templateId(frame) == CommandOutcomeDecoder.TEMPLATE_ID) {
                outcomes.add(frame);
            }
        }, 4_096);
    }

    int outcomes() {
        drain();
        return outcomes.size();
    }

    /** The order id of the newest outcome of {@code userId} with {@code status} (OrderStatusType), -1 when none. */
    long orderId(final int marketId, final long userId, final int status) {
        drain();
        long found = -1;
        for (final byte[] frame : outcomes) {
            final CommandOutcomeDecoder o = MeClusterHarness.outcome(frame);
            if (o.marketId() == marketId && o.userId() == userId && o.status() == status) {
                found = o.orderId();
            }
        }
        return found;
    }
}

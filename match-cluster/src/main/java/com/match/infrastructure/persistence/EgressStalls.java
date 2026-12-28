// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.InfrastructureConstants;
import org.agrona.collections.Long2ObjectHashMap;

import java.util.concurrent.TimeUnit;

/**
 * The sessions whose egress offers are refused, and how long the leader keeps them.
 *
 * <p>A client that keeps its session alive but does not read its egress fills its flow control window, and every
 * further offer to it is refused; an accepted offer ends the stall. A session that accepts nothing for
 * {@link #CLOSE_AFTER_FIRES} fires of the leader's flush timer is due to be
 * closed. The bound equals the cluster's session timeout: a client whose process stalls sends no keep-alive either
 * and is closed by the consensus module after the same time, so this bound asks nothing new of an honest client. It
 * counts timer fires, not clock time, so a pause of the leader itself (one fire, however long) is not held against
 * its clients.</p>
 *
 * <p>Leader-local egress bookkeeping: nothing here is replicated, journaled or in the snapshot. Service thread only.
 * A session gets its record at its first refused offer and keeps it until it closes.</p>
 */
final class EgressStalls {

    /** Flush timer fires without one accepted offer after which the session is due to be closed. */
    static final int CLOSE_AFTER_FIRES = (int) (InfrastructureConstants.SESSION_TIMEOUT_NS
            / TimeUnit.MILLISECONDS.toNanos(AppClusteredService.MARKET_DATA_FLUSH_INTERVAL_MS));

    private static final class Record {
        boolean stalled;           // the last offer was refused
        int fires;                 // timer fires since the last accepted offer
    }

    private final Long2ObjectHashMap<Record> bySession = new Long2ObjectHashMap<>();

    void accepted(final long sessionId) {
        if (bySession.isEmpty()) {
            return;
        }
        final Record r = bySession.get(sessionId);
        if (r != null) {
            r.stalled = false;
            r.fires = 0;
        }
    }

    void refused(final long sessionId) {
        Record r = bySession.get(sessionId);
        if (r == null) {
            r = new Record();
            bySession.put(sessionId, r);
        }
        r.stalled = true;
    }

    /** One fire of the leader's flush timer: true when the session is due to be closed. */
    boolean dueToClose(final long sessionId) {
        if (bySession.isEmpty()) {
            return false;
        }
        final Record r = bySession.get(sessionId);
        return r != null && r.stalled && ++r.fires >= CLOSE_AFTER_FIRES;
    }

    /** The session closed. */
    void remove(final long sessionId) {
        bySession.remove(sessionId);
    }

    /** The member's role changed: a new leader starts every count from zero. */
    void clear() {
        bySession.clear();
    }
}

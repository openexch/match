// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.InfrastructureConstants;
import org.agrona.collections.Long2ObjectHashMap;

import java.util.concurrent.TimeUnit;

/**
 * The sessions whose egress offers are refused, and what the leader still spends on them.
 *
 * <p>A client that keeps its session alive but does not read its egress fills its flow control window, and every
 * further offer to it is refused. The leader offers on the thread that applies commands, so each refused session is
 * given a fixed number of offers per flush, however many frames are queued:
 * {@link #REFUSALS_PER_FLUSH} in the flush where the refusals start, one in every later flush. An accepted offer
 * ends the stall. A frame that is not offered is lost for that session only, as a frame whose retries are used up
 * always was; the others receive it.</p>
 *
 * <p>A session that accepts nothing for {@link #CLOSE_AFTER_FIRES} fires of the leader's flush timer is due to be
 * closed. The bound equals the cluster's session timeout: a client whose process stalls sends no keep-alive either
 * and is closed by the consensus module after the same time, so this bound asks nothing new of an honest client. It
 * counts timer fires, not clock time, so a pause of the leader itself (one fire, however long) is not held against
 * its clients.</p>
 *
 * <p>Leader-local egress bookkeeping: nothing here is replicated, journaled or in the snapshot. Service thread only.
 * A session gets its record at its first refused offer and keeps it until it closes, so a delivered frame costs one
 * emptiness check while no session has ever been refused.</p>
 */
final class EgressStalls {

    /** Refused offers a session may cost in the flush where its stall starts (about 64 spins of the idle strategy). */
    static final int REFUSALS_PER_FLUSH = 64;

    /** Flush timer fires without one accepted offer after which the session is due to be closed. */
    static final int CLOSE_AFTER_FIRES = (int) (InfrastructureConstants.SESSION_TIMEOUT_NS
            / TimeUnit.MILLISECONDS.toNanos(AppClusteredService.MARKET_DATA_FLUSH_INTERVAL_MS));

    private static final class Record {
        boolean stalled;           // the last offer was refused
        boolean stalledAtFlush;    // ... and it already was when this flush began
        int refusedThisFlush;
        int fires;                 // timer fires since the last accepted offer
    }

    private final Long2ObjectHashMap<Record> bySession = new Long2ObjectHashMap<>();

    /** A flush begins: every session has its offers of this flush again. */
    void beginFlush() {
        if (bySession.isEmpty()) {
            return;
        }
        for (final Record r : bySession.values()) {
            r.stalledAtFlush = r.stalled;
            r.refusedThisFlush = 0;
        }
    }

    /** Whether this flush may still offer to the session. */
    boolean mayOffer(final long sessionId) {
        if (bySession.isEmpty()) {
            return true;
        }
        final Record r = bySession.get(sessionId);
        return r == null || r.refusedThisFlush < (r.stalledAtFlush ? 1 : REFUSALS_PER_FLUSH);
    }

    void accepted(final long sessionId) {
        if (bySession.isEmpty()) {
            return;
        }
        final Record r = bySession.get(sessionId);
        if (r != null) {
            r.stalled = false;
            r.stalledAtFlush = false;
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
        r.refusedThisFlush++;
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

    /** Sessions whose last offer was refused. */
    int stalledCount() {
        int n = 0;
        for (final Record r : bySession.values()) {
            n += r.stalled ? 1 : 0;
        }
        return n;
    }
}

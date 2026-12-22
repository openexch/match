// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import java.util.concurrent.TimeUnit;

/**
 * How many of the settlement journal archive's replay slots are taken, as the archive's authorisation service can know
 * it, and how many the readers other than the settlement bridge may use.
 *
 * <p>An archive runs at most {@link #MAX_REPLAYS} replays and refuses every reader beyond that, whoever holds the
 * slots. Fills reach the core only through the bridge's replay, so {@link #BRIDGE_RESERVE} slots are its own: another
 * reader is refused once {@link #OTHER_READERS_LIMIT} are taken, by anyone.</p>
 *
 * <p>The numbers. A reader process runs one replay at a time, but a replay whose client is gone keeps its slot until
 * the archive sees the subscriber missing (5 s). The bridge waits at least 5 s after a fault before it opens the next
 * replay, so it holds at most two: the live one and the one it left. The market data reader comes back to a journal
 * after 1 s by default, so it can hold three, and more while every replay it opens fails at once. Two bridges and four
 * market data instances, all reading one member's journal, take 4 + 12 = 16: they fit the readers' limit. A market data
 * reader above that is refused and asks again after its wait; the replays it left end meanwhile. The reserve of 8 holds
 * both bridges with one abandoned replay each, twice over (bridges restarted within the 5 s, or a journal tail an
 * operator runs with a bridge's key). The maximum is set here, so no system property moves it.</p>
 *
 * <p>The archive's replay count rises only when the replay's publication exists, some driver round trips after the
 * request was authorised. Granted requests are therefore kept as pending and added to the count until the count has
 * risen by them. A request that never becomes a replay (an unknown recording, a bad position) stays pending for
 * {@link #PENDING_NS}, the driver timeout, after which the archive has given up on the publication too. The sum is
 * never below the slots taken; it can be above them for that time, which delays a reader and never the bridge.</p>
 *
 * <p>Archive conductor thread only; no allocation.</p>
 */
final class ReplaySlots {

    static final int MAX_REPLAYS = 24;
    static final int BRIDGE_RESERVE = 8;
    static final int OTHER_READERS_LIMIT = MAX_REPLAYS - BRIDGE_RESERVE;
    static final long PENDING_NS = TimeUnit.SECONDS.toNanos(10);

    private final long[] grantedAtNs = new long[MAX_REPLAYS];
    private int oldest;
    private int pending;
    private long lastCount;

    /** Slots taken at most: the archive's {@code count} of running replays and the granted ones not in it yet. */
    long taken(final long count, final long nowNs) {
        // at least as many pending replays started as the count rose by; ends in between only hide some
        for (long rise = count - lastCount; rise > 0 && pending > 0; rise--) {
            dropOldest();
        }
        lastCount = count;
        while (pending > 0 && nowNs - grantedAtNs[oldest] >= PENDING_NS) {
            dropOldest();
        }
        return count + pending;
    }

    /** A replay request was authorised (any reader's: every replay is in the archive's count). */
    void granted(final long nowNs) {
        if (pending == MAX_REPLAYS) {
            dropOldest(); // the sum stays at the maximum: no other reader is admitted either way
        }
        grantedAtNs[(oldest + pending) % MAX_REPLAYS] = nowNs;
        pending++;
    }

    private void dropOldest() {
        oldest = (oldest + 1) % MAX_REPLAYS;
        pending--;
    }
}

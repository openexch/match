// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import com.match.application.engine.DurableCommandLedgerV2;
import com.match.application.engine.EngineConfigState;
import com.match.infrastructure.persistence.SnapshotCodec;

/**
 * The {@code commandLedgerCapacity} for a heap, for whoever writes a genesis: the engine itself never asks. The
 * capacity is recorded and the same on every member, so it is computed once, from the smallest heap a member gets, and
 * never read from the heap of a running one.
 *
 * <p>A member with this capacity can hold a full command ledger, as many resting orders with a floor for each, and a
 * snapshot of all of it at that moment. The figures are those of {@link ListingRoom}.</p>
 */
public final class HeapPlan {

    /** Of the heap, left free: what lives in it beside the engine, the collector's work, pages that are not full. */
    static final int FREE_PERCENT = 15;

    /** A snapshot image is one array: an entry, a resting order, its floor and a range of released ids for each place. */
    static final long MOST_CAPACITY = Integer.MAX_VALUE
            / (DurableCommandLedgerV2.ENTRY_BYTES + SnapshotCodec.IMAGE_BYTES_PER_RESTING_ORDER + 4 * Long.BYTES);

    private HeapPlan() {
    }

    /** Heap that the engine with {@code config} comes to need, full and in a snapshot. */
    public static long neededBytes(final EngineConfigState config) {
        return DurableCommandLedgerV2.readyHeapBytes(config.commandLedgerCapacity) + ListingRoom.reserveBytes(config)
                + config.markets.length * ListingRoom.costBytes(config);
    }

    /**
     * The largest {@code commandLedgerCapacity} that a member with {@code heapBytes} can hold with the markets and books
     * of {@code config}, whose own capacity is not read. 0 when the books alone are too large.
     */
    public static long largestCapacity(final long heapBytes, final EngineConfigState config) {
        final long usable = heapBytes / 100 * (100 - FREE_PERCENT);
        long fits = 0;
        long over = MOST_CAPACITY + 1;
        while (over - fits > 1) {
            final long c = (fits + over) >>> 1;
            if (neededBytes(withCapacity(config, c)) <= usable) {
                fits = c;
            } else {
                over = c;
            }
        }
        return fits;
    }

    private static EngineConfigState withCapacity(final EngineConfigState c, final long capacity) {
        return EngineConfigState.of(c.configVersion, c.impl, c.bookCapacity, c.maxMatchesPerOrder, c.maxOrdersPerLevel,
                c.markets, c.behaviorVersion, capacity, c.genesisId, c.maxWireVersion);
    }
}

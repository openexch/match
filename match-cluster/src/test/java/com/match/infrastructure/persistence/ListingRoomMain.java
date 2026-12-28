// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.DurableCommandLedgerV2;
import org.agrona.ExpandableArrayBuffer;

import java.util.concurrent.TimeUnit;

/**
 * A member that takes listings until its heap ends, for {@link ListingRoomProcessTest}; it runs in a JVM with the heap
 * of a deployment. {@code <bookCapacity> ignore} lists until the listing that kills it and prints the two gauges as
 * they were before each one. {@code <bookCapacity> obey} stops when room &lt; cost, then fills the member ({@link #fill})
 * and writes a snapshot image.
 */
public final class ListingRoomMain {

    static final int LEDGER = 100_000;
    /** Orders before the listings: the ledger and the indexes grow after them. */
    private static final int FIRST = 10_000;
    /**
     * Exit code of a listing that did not fit. A heap that is full to the last page holds no line that says so, and at times
     * not even the way out: then the JVM ends the program and names the OutOfMemoryError itself.
     */
    static final int DIED = 3;

    private ListingRoomMain() {
    }

    public static void main(final String[] args) {
        final ListingRig rig = new ListingRig(Long.parseLong(args[0]), LEDGER);
        final boolean obey = args[1].equals("obey");
        for (int i = 0; i < FIRST; i++) {
            rig.rest(1 + i % ListingRig.GENESIS_MARKETS, i / ListingRig.GENESIS_MARKETS % 2);
        }
        // A collection that ran while the engine was built may have seen it: the page then subtracts it once more.
        System.gc();
        try {
            while (rig.markets() < 64) {
                final long room = rig.gauge("match_listing_room_bytes");
                final long cost = rig.gauge("match_listing_cost_bytes");
                System.out.println("ROOM next=" + (rig.markets() + 1) + " room=" + room + " cost=" + cost);
                if (obey && room < cost) {
                    break;
                }
                rig.list();
            }
            System.out.println("LISTED " + rig.markets());
            if (obey) {
                fill(rig, FIRST);
                final int length = SnapshotCodec.serialize(rig.engine, TimeUnit.MICROSECONDS, new ExpandableArrayBuffer());
                System.out.println("SNAPSHOT orders=" + rig.engine.getOrderIdToOmsOrderId().size() + " ledger="
                        + rig.engine.ledgerV2().size() + " floors=" + rig.engine.ledgerV2().floorCount() + " bytes=" + length);
            }
        } catch (final OutOfMemoryError e) {
            Runtime.getRuntime().halt(DIED);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    /**
     * As many resting orders as the engine lets rest, each with the floor that the release of its create leaves, and a
     * ledger full of other orders. The rig's first {@code sent} orders rest already.
     */
    static void fill(final ListingRig rig, final int sent) {
        final int capacity = rig.engine.ledgerV2().capacity();
        final long[] high = new long[1];
        final long[] floor = new long[1];
        final int[] scope = {DurableCommandLedgerV2.SCOPE_UP_TO};
        for (int i = 0; i < capacity; i++) {
            if (i >= sent) {
                rig.rest(1 + i % rig.markets(), i / rig.markets() % 2);
            }
            high[0] = ListingRig.FIRST_ID + i;
            rig.engine.applyRelease(i, 1, high, floor, scope);
        }
        for (int i = 0; rig.engine.ledgerV2().size() < capacity; i++) {
            rig.miss(1 + i % rig.markets());
        }
        if (rig.engine.restingOrdersGauge() != capacity || rig.engine.ledgerV2().floorCount() != capacity) {
            throw new IllegalStateException("not full: " + rig.engine.restingOrdersGauge() + " of " + capacity);
        }
    }
}

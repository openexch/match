// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.DurableCommandLedgerV2;
import com.match.infrastructure.metrics.ListingRoom;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;

/**
 * The reserve of {@link ListingRoom} against a member whose ledger is full of resting orders: what its engine then holds
 * more than an empty one, and a snapshot beside it. It walks the objects, so another layout of the ledger, of the engine's
 * indexes or of a book's index that takes more than the constants say fails here.
 */
public class ListingReserveTest {

    /** Resting orders, a little above a doubling of the hash maps (0.65 of a power of two) and of the ledger's slab. */
    private static final int[] FULL = {10_700, 16_500, 21_400, 42_700};

    @Test
    public void theReserveHoldsAFullMemberAndItsSnapshot() throws Exception {
        for (final int orders : FULL) {
            final ListingRig rig = full(orders);
            try {
                final long grown = heldBy(rig.engine) - emptyEngine(orders);
                final long image = SnapshotCodec.serialize(rig.engine, TimeUnit.MICROSECONDS, new ExpandableArrayBuffer());
                final long needed = grown + image * 5 / 2 + 32L * orders;
                final long reserve = ListingRoom.reserveBytes(rig.engine.getEngineConfig());
                System.out.println("RESERVE orders=" + orders + " grown=" + grown + " image=" + image + " needed=" + needed
                        + " reserve=" + reserve);
                assertTrue(orders + " orders need " + needed + ", reserved " + reserve, needed <= reserve);
                assertTrue("and not twice as much: " + needed + " of " + reserve, reserve < 2 * needed);
            } finally {
                rig.close();
            }
        }
    }

    /** The ledger alone: the largest part, and full in every member that runs long enough. */
    @Test
    public void theLedgersFormulaIsWhatAFullOneHolds() throws Exception {
        for (final int orders : FULL) {
            final ListingRig rig = full(orders);
            try {
                final long held = heldBy(rig.engine.ledgerV2());
                final long formula = DurableCommandLedgerV2.heapBytes(orders);
                assertTrue(orders + ": holds " + held + ", formula " + formula, held <= formula * 102 / 100);
            } finally {
                rig.close();
            }
        }
    }

    private static ListingRig full(final int orders) {
        final ListingRig rig = new ListingRig(16_384, orders);
        for (int i = 0; i < orders; i++) {
            rig.rest(1 + i % ListingRig.GENESIS_MARKETS, i / ListingRig.GENESIS_MARKETS % 2);
        }
        final int resting = rig.engine.getOrderIdToOmsOrderId().size();
        assertTrue("the ledger is full: " + resting, resting == orders);
        return rig;
    }

    private static long emptyEngine(final int ledger) throws Exception {
        final ListingRig rig = new ListingRig(16_384, ledger);
        try {
            return heldBy(rig.engine);
        } finally {
            rig.close();
        }
    }

    /** Bytes of the arrays reachable from {@code root} through objects of this product and of Agrona. */
    private static long heldBy(final Object root) throws Exception {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final ArrayDeque<Object> open = new ArrayDeque<>();
        seen.add(root);
        open.add(root);
        long bytes = 0;
        while (!open.isEmpty()) {
            final Object o = open.poll();
            final Class<?> type = o.getClass();
            if (type.isArray()) {
                final Class<?> item = type.getComponentType();
                final int length = Array.getLength(o);
                bytes += 16 + (long) length * (item == long.class || item == double.class ? 8
                        : item == int.class || !item.isPrimitive() ? 4 : item == byte.class || item == boolean.class ? 1 : 2);
                for (int i = 0; !item.isPrimitive() && i < length; i++) {
                    follow(Array.get(o, i), seen, open);
                }
                continue;
            }
            bytes += 16;
            for (Class<?> c = type; c != null && ours(c); c = c.getSuperclass()) {
                for (final Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) {
                        f.setAccessible(true);
                        follow(f.get(o), seen, open);
                    }
                }
            }
        }
        return bytes;
    }

    private static boolean ours(final Class<?> c) {
        return c.getName().startsWith("com.match.application.") || c.getName().startsWith("org.agrona.collections.");
    }

    private static void follow(final Object o, final Set<Object> seen, final ArrayDeque<Object> open) {
        if (o != null && (o.getClass().isArray() || ours(o.getClass())) && seen.add(o)) {
            open.add(o);
        }
    }
}

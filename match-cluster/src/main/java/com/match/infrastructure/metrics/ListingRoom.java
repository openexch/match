// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import com.match.application.engine.DurableCommandLedgerV2;
import com.match.application.engine.EngineConfigState;
import com.match.application.index.SteadyLongMap;
import com.match.application.orderbook.ArrayOrderBook;
import com.match.infrastructure.persistence.SnapshotCodec;
import com.sun.management.GcInfo;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.Map;

/**
 * Whether this node's heap holds one more market. A listing is a logged command: one that exhausts the heap stops every
 * member of that heap size, and again at each start, because the entry stays in the log. The engine cannot refuse it
 * on its own heap (members would differ), so the sender asks first, through two gauges that are computed here, on the
 * scrape, and that no engine code reads.
 *
 * <p>room = max heap - live - reserve, never below 0:</p>
 * <ul>
 *   <li><b>live</b>: the heap in use after the last collection of any kind (garbage a young collection left in the
 *       old generation counts as live, which errs to less room), plus the books of the markets built after
 *       that collection started, so a listing is subtracted at once and not at the next collection. Before the first
 *       collection it is all the heap in use now, garbage included: never less than what is live, and a quiet member
 *       with a large heap may not collect for days;</li>
 *   <li><b>reserve</b>: {@link #RESERVE_PER_COMMAND} bytes for every entry the command ledger can hold, because finished
 *       orders stay in it until they are released, and {@link #RESERVE_PER_ORDER} for every order the present books and
 *       one more of the same size can hold, at most the ledger's capacity: the engine lets no more orders rest. It is
 *       what a snapshot of a full member needs and what the node's indexes take beside the books when they are full; it
 *       is there as garbage headroom while they are not. What the ledger has yet to allocate is added; what it
 *       allocates with the engine is live from the first market on, and counts as the books do until a collection has
 *       seen it.</li>
 * </ul>
 *
 * <p>What was prepared for a market that is not listed ({@link ListingPreparation}) is no reason to refuse one: the
 * same row takes it over and another row replaces it. The room is therefore the one without it, and it is added back
 * exactly when the live figure holds it.</p>
 */
public final class ListingRoom {

    /** No config is recorded: never to be read as room. */
    static final long UNKNOWN = -1L;

    /**
     * A snapshot image while it is written: its buffer grows by half and copies, so up to 2.5 images are alive at once,
     * and a ledger entry adds the sort of the ledger (a reference, an Integer, a key: 32 bytes).
     */
    static final long RESERVE_PER_COMMAND = DurableCommandLedgerV2.ENTRY_BYTES * 5 / 2 + 32;

    /**
     * The same for a resting order whose create is released, so that the ledger holds another order in its place: its book
     * entry, its orderId pair and the floor of the release (two longs) in the image, two leg index entries and the floor
     * in the engine, and the floor's key in a sort. The order-id index of a book is part of the book.
     */
    static final long RESERVE_PER_ORDER = (SnapshotCodec.IMAGE_BYTES_PER_RESTING_ORDER + 2 * Long.BYTES) * 5 / 2
            + 3 * SteadyLongMap.HEAP_BYTES_PER_ENTRY + Long.BYTES;

    /** What the market data publisher keeps for one market, rounded up: the views, the frames, a byte per reader. */
    static final long PUBLISHER_HEAP_BYTES = 16 * 1024;

    /** One match of an order, five longs: every book holds room for {@code maxMatchesPerOrder} of them. */
    private static final long BYTES_PER_MATCH = 5 * Long.BYTES;

    /** A collection this close before a market was built may not have seen it: the two clocks are read apart. */
    private static final long CLOCK_MARGIN_MS = 100;

    /** The last finished collection: when it started, in milliseconds of JVM uptime, and the heap in use after it. */
    record Collection(long startMs, long heapUsed) { }

    private ListingRoom() {
    }

    public static long uptimeMs() {
        return ManagementFactory.getRuntimeMXBean().getUptime();
    }

    /** {@code match_listing_cost_bytes}: the heap the book and the publisher of one more market take, whatever its row. */
    public static long costBytes(final EngineConfigState config) {
        if (config == null) {
            return UNKNOWN;
        }
        return PUBLISHER_HEAP_BYTES + BYTES_PER_MATCH * config.maxMatchesPerOrder
                + 2 * ArrayOrderBook.heapBytes((int) config.bookCapacity);
    }

    /** For every entry of the ledger, and for every order that the present books and one more can hold. */
    public static long reserveBytes(final EngineConfigState config) {
        // Two sides of at most 2^31 orders a book, and at most 2^31 markets: a double, a long could overflow.
        final double orders = 2.0 * config.bookCapacity * (config.markets.length + 1);
        return RESERVE_PER_ORDER * (long) Math.min(orders, config.commandLedgerCapacity)
                + RESERVE_PER_COMMAND * config.commandLedgerCapacity
                + DurableCommandLedgerV2.heapBytes(config.commandLedgerCapacity)
                - DurableCommandLedgerV2.readyHeapBytes(config.commandLedgerCapacity);
    }

    /** {@code match_listing_room_bytes}. */
    static long roomBytes(final NodeMetrics.RecordedConfig recorded, final ListingPreparation preparation,
                          final long maxHeap, final Collection last) {
        final EngineConfigState config = recorded.config();
        if (config == null) {
            return UNKNOWN;
        }
        long room = maxHeap - last.heapUsed() - reserveBytes(config);
        for (final ListingPreparation.Parts parts : preparation.parts()) {
            room += seenBy(last, parts) ? parts.bytes() : 0;
        }
        if (!builtBefore(last, recorded.builtAtMs()[0])) { // the ledger is built with the first market
            room -= DurableCommandLedgerV2.readyHeapBytes(config.commandLedgerCapacity);
        }
        for (int i = 0; i < config.markets.length; i++) {
            if (!builtBefore(last, recorded.builtAtMs()[i])) {
                room -= costBytes(config);
            }
        }
        return Math.max(0, room);
    }

    private static boolean builtBefore(final Collection last, final long builtAtMs) {
        return builtAtMs + CLOCK_MARGIN_MS < last.startMs();
    }

    /** Whether the live figure holds all of {@code parts}: whole before the collection began, and still held then. */
    private static boolean seenBy(final Collection last, final ListingPreparation.Parts parts) {
        return builtBefore(last, parts.builtAtMs()) && parts.droppedAtMs() - CLOCK_MARGIN_MS >= last.startMs();
    }

    /** {@code parts} without those dropped so long ago that no later room counts them. */
    public static List<ListingPreparation.Parts> stillCounted(final List<ListingPreparation.Parts> parts) {
        final Collection last = lastCollection();
        return parts.stream().filter(p -> last == null || p.droppedAtMs() - CLOCK_MARGIN_MS >= last.startMs()).toList();
    }

    /** The collection that finished last, or null when none has. */
    static Collection lastCollection() {
        Collection last = null;
        long lastEnd = -1;
        for (final GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            final GcInfo info = bean instanceof com.sun.management.GarbageCollectorMXBean gc ? gc.getLastGcInfo() : null;
            if (info == null || info.getEndTime() < lastEnd) {
                continue;
            }
            final long used = heapUsed(info.getMemoryUsageAfterGc());
            if (used > 0) { // the beans of ZGC's pauses report no memory
                last = new Collection(info.getStartTime(), used);
                lastEnd = info.getEndTime();
            }
        }
        return last;
    }

    /** {@code match_heap_live_bytes}: the heap in use after the last collection of any kind, -1 before the first. */
    static long liveBytes() {
        final Collection last = lastCollection();
        return last == null ? UNKNOWN : last.heapUsed();
    }

    /** {@link #lastCollection}, and before the first one the whole heap in use at this moment. */
    static Collection live() {
        final Collection last = lastCollection();
        return last != null ? last
                : new Collection(uptimeMs(), ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
    }

    private static long heapUsed(final Map<String, MemoryUsage> afterGc) {
        long used = 0;
        for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            final MemoryUsage usage = pool.getType() == MemoryType.HEAP ? afterGc.get(pool.getName()) : null;
            used += usage == null ? 0 : usage.getUsed();
        }
        return used;
    }
}

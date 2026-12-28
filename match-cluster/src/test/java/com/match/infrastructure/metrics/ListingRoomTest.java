// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import com.match.application.engine.DurableCommandLedgerV2;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigState.MarketDef;
import com.match.application.index.SteadyRanges;
import com.match.infrastructure.metrics.ListingPreparation.Parts;
import com.match.infrastructure.metrics.ListingRoom.Collection;
import com.match.infrastructure.metrics.NodeMetrics.RecordedConfig;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ListingRoomTest {

    private static final long HEAP = 2_000_000_000L;
    private static final long LIVE = 500_000_000L;
    /** The last collection began at 10 s. */
    private static final Collection AT_10S = new Collection(10_000, LIVE);

    private static MarketDef row(final int id) {
        return new MarketDef(id, "M" + id, 1, 1_001, 1);
    }

    private static EngineConfigState config(final long size, final int ledger, final int markets) {
        final MarketDef[] rows = new MarketDef[markets];
        for (int i = 0; i < markets; i++) {
            rows[i] = row(i + 1);
        }
        return EngineConfigState.of(1, "array", size, 100, 0, rows,
                2, ledger, 7, 15);
    }

    private static final EngineConfigState TWO = config(65_536, 1_000_000, 2);
    private static final long COST = ListingRoom.costBytes(TWO);
    private static final long FREE = HEAP - LIVE - ListingRoom.reserveBytes(TWO);

    private static long room(final ListingPreparation preparation, final long... builtAtMs) {
        return ListingRoom.roomBytes(new RecordedConfig(TWO, builtAtMs, null), preparation, HEAP, AT_10S);
    }

    private static ListingPreparation holding(final Parts... parts) {
        return new ListingPreparation(3, 1, 1, List.of(parts));
    }

    /** What the formulas say is what building a market allocates, to one percent. */
    @Test
    public void theCostIsWhatABuildAllocates() {
        final EngineConfigState config = config(65_536, 1_000, 1);
        final MarketDef market = new MarketDef(2, "NEW", 1, 20_001, 1);
        allocated(() -> build(config, market)); // the classes
        final long measured = allocated(() -> build(config, market));
        final long cost = ListingRoom.costBytes(config);
        assertEquals(measured, cost, cost / 100.0);
    }

    /** The room for the matches of one order can be larger than the book itself. */
    @Test
    public void theCostHoldsTheMatchesOfOneOrder() {
        final EngineConfigState config = EngineConfigState.of(1, "array", 1_024, 1_000_000, 0,
                new MarketDef[]{row(1)}, 2, 1_000, 7, 15);
        allocated(() -> build(config, row(2)));
        final long measured = allocated(() -> build(config, row(2)));
        final long cost = ListingRoom.costBytes(config);
        assertEquals(measured, cost, cost / 100.0);
        assertTrue(cost > 40_000_000);
    }

    private static void build(final EngineConfigState config, final MarketDef m) {
        new com.match.infrastructure.marketdata.MarketPublisher(m.marketId, Engine.buildBook(config, m),
                Engine.deferredUntilConfig().versions(), new com.match.infrastructure.marketdata.RecordingAudience());
    }

    private static long allocated(final Runnable r) {
        final var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        final long before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId());
        r.run();
        return threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;
    }

    @Test
    public void theCostIsTheBookTheMatchesAndTheMarketData() {
        assertEquals("both sides of 92 bytes per order, two buckets, a link in whole pages of 4,096",
                16_384 + 40 * 100 + 2 * (92 * 65_536 + 4 * 2 * 65_536 + 8 * (65_536 + 4_096)), COST);
    }

    @Test
    public void unknownIsMinusOneAndNoRoomIsZero() {
        final RecordedConfig recorded = new RecordedConfig(TWO, new long[]{0, 0}, null);
        assertEquals("no config", -1, ListingRoom.roomBytes(new RecordedConfig(null, new long[0], null),
                ListingPreparation.NONE, HEAP, AT_10S));
        assertEquals(-1, ListingRoom.costBytes(null));
        assertEquals("never negative", 0, ListingRoom.roomBytes(recorded, ListingPreparation.NONE, LIVE, AT_10S));
    }

    private static final long LEDGER_1K = 1_024 * 136 + 2 * (32_768 + 32_768) + (8_192 + 1_024) * 8
            + SteadyRanges.heapBytes(1_000);
    private static final long INDEXES_1M = 2 * (4 * 2 * 1_048_576 + 245 * 32_768);
    private static final long LEDGER_1M = 1_000_192 * 136 + INDEXES_1M + (8_192 + 4 * 1_024) * 8
            + SteadyRanges.heapBytes(1_000_000);

    @Test
    public void theLedgerCountsAtItsFullSize() {
        assertEquals(LEDGER_1K, DurableCommandLedgerV2.heapBytes(1_000));
        assertEquals(LEDGER_1M, DurableCommandLedgerV2.heapBytes(1_000_000));
    }

    /** The books of today and one more, full, but no more orders than the command ledger holds. */
    @Test
    public void theReserveIsASnapshotOfFullBooks() {
        assertEquals("(12 longs, 9 ints) * 5 / 2 + 32", 362, ListingRoom.RESERVE_PER_COMMAND);
        assertEquals("(48 + 16) * 5 / 2, three index entries of 40, a key", 288, ListingRoom.RESERVE_PER_ORDER);
        // a ledger that is allocated whole at the start is live and not reserved
        assertEquals(LEDGER_1K, DurableCommandLedgerV2.readyHeapBytes(1_000));
        assertEquals((288L + 362) * 1_000, ListingRoom.reserveBytes(config(65_536, 1_000, 2)));
        // of a larger one the slots past the ready ones are missing
        assertEquals(131_072 * 136 + INDEXES_1M + (8_192 + 1_024) * 8 + SteadyRanges.heapBytes(131_072),
                DurableCommandLedgerV2.readyHeapBytes(1_000_000));
        final long million = 362L * 1_000_000 + (1_000_192 - 131_072) * 136 + 3 * 1_024 * 8
                + SteadyRanges.heapBytes(1_000_000) - SteadyRanges.heapBytes(131_072);
        assertEquals(288L * 3 * 2 * 65_536 + million, ListingRoom.reserveBytes(TWO));
        assertEquals("no overflow", (288L + 362) * 1_000,
                ListingRoom.reserveBytes(config(2_000_000_000, 1_000, 64)));
    }

    /** Until a collection has seen the ledger, what it allocated is subtracted like a book. */
    @Test
    public void aLedgerBuiltSinceTheLastCollectionIsNotRoom() {
        assertEquals(FREE - 2 * COST - DurableCommandLedgerV2.readyHeapBytes(1_000_000),
                room(ListingPreparation.NONE, 10_001, 10_001));
    }

    /** A market the last collection cannot have seen is subtracted at once. */
    @Test
    public void aMarketBuiltSinceTheLastCollectionIsNotRoom() {
        assertEquals(FREE, room(ListingPreparation.NONE, 0, 0));
        assertEquals(FREE - COST, room(ListingPreparation.NONE, 0, 10_001));
        assertEquals("too close to tell", FREE - COST, room(ListingPreparation.NONE, 0, 9_950));
    }

    @Test
    public void aPreparedMarketIsFreeRoom() {
        // the live figure holds it: added back
        assertEquals("prepared and collected", FREE + COST, room(holding(new Parts(COST, 5_000, Parts.HELD)), 0, 0));
        // the live figure does not hold it, or not surely all of it: nothing to add
        assertEquals("prepared since", FREE, room(holding(new Parts(COST, 10_500, Parts.HELD)), 0, 0));
        assertEquals("too close to tell", FREE, room(holding(new Parts(COST, 9_950, Parts.HELD)), 0, 0));
        assertEquals("being built", FREE, room(new ListingPreparation(0, 0, 1, List.of()), 0, 0));
    }

    @Test
    public void whatAnotherRowReplacedIsFreeRoomUntilACollectionTookIt() {
        assertEquals("garbage the live figure still holds", FREE + COST,
                room(holding(new Parts(COST, 5_000, 10_500)), 0, 0));
        assertEquals("gone before the collection", FREE, room(holding(new Parts(COST, 5_000, 9_000)), 0, 0));
        assertEquals("too close to tell", FREE, room(holding(new Parts(COST, 5_000, 10_050)), 0, 0));
        assertEquals("and the one that replaced it", FREE + COST,
                room(holding(new Parts(COST, 5_000, 10_500), new Parts(COST, 11_000, Parts.HELD)), 0, 0));
    }

    /** AddMarket took it: a market like any other, by the time it was built. */
    @Test
    public void aMarketThatTookThePartsIsNoLongerFree() {
        assertEquals("the live figure holds it", FREE, room(ListingPreparation.NONE, 0, 5_000));
        assertEquals("it does not yet", FREE - COST, room(ListingPreparation.NONE, 0, 10_500));
    }

    @Test
    public void thePageShowsTheGauges() {
        final NodeMetrics metrics = new NodeMetrics();
        final NodeMetricsServer server = new NodeMetricsServer(metrics);
        assertTrue(server.render().contains("\nmatch_listing_room_bytes -1\n"));
        assertTrue(server.render().contains("\nmatch_listing_cost_bytes -1\n"));
        assertTrue(server.render().contains("\nmatch_listing_prepared_market 0\n"));
        assertTrue(server.render().contains("\nmatch_listing_prepared_hash 0\n"));
        assertTrue(server.render().contains("\nmatch_listing_prepare_attempts_total 0\n"));
        metrics.engineConfig(config(1_024, 1_000, 2), null);
        metrics.preparation(() -> new ListingPreparation(3, -2, 5, List.of()));
        final String page = server.render();
        assertTrue(page.contains("\nmatch_listing_cost_bytes " + (16_384 + 40 * 100 + 2 * (92 * 1_024 + 32_768 + 32_768)) + "\n"));
        assertTrue("unsigned", page.contains("\nmatch_listing_prepared_hash 18446744073709551614\n"));
        assertTrue(page.contains("\nmatch_listing_prepared_market 3\n"));
        assertTrue(page.contains("\nmatch_listing_prepare_attempts_total 5\n"));
        assertTrue(page.contains("\nmatch_heap_max_bytes " + Runtime.getRuntime().maxMemory() + "\n"));
        System.gc();
        final long live = ListingRoom.liveBytes();
        assertTrue("after a collection: " + live, live > 0 && live < Runtime.getRuntime().maxMemory());
        assertTrue(server.render().contains("\nmatch_heap_live_bytes "));
        assertTrue("known without a collection too", metrics.listingRoomBytes() > 0);
        assertTrue(ListingRoom.live().heapUsed() > 0);
    }
}

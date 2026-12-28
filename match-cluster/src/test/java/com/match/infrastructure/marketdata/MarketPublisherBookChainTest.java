// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.domain.FixedPoint;
import com.match.infrastructure.marketdata.PublisherRig.BookFrame;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression test for match#115: the emitted Book* stream must be chain-continuous — every
 * BookDelta's {@code fromVersion} names the {@code bookVersion} of the frame the consumer actually
 * received before it.
 *
 * <p>The defect: a book mutation below the visible top-{@code MAX_BOOK_LEVELS} depth bumps the side
 * version (so {@code encodeBookSnapshot} sees a change) but produces an EMPTY visible diff, so no
 * frame is broadcast — yet {@code lastPublishedBookVersion} advanced anyway. The next visible delta
 * then carries a {@code fromVersion} no consumer ever saw, the gateway flags a chain break
 * (match#96), and the book freezes until the next periodic resnapshot (match#112). Observed live as
 * continuous steady-state chain flaps (~4/market/min) with zero cluster-side shed.
 */
public class MarketPublisherBookChainTest {

    private static final long BASE = FixedPoint.fromDouble(100.0);
    private static final long MAX = FixedPoint.fromDouble(200.0);
    private static final long TICK = FixedPoint.fromDouble(1.0);

    private MarketPublisher pub;
    private ArrayMatchingEngine engine;
    private RecordingAudience audience;
    private final RecordingAudience.RecordingReader reader = new RecordingAudience.RecordingReader();
    private final List<BookFrame> frames = new ArrayList<>();
    private long term = 1;
    private long nextOrderId = 1;

    @Before
    public void setUp() {
        engine = new ArrayMatchingEngine(BASE, MAX, TICK, 1024);
        audience = new RecordingAudience(reader);
        pub = new MarketPublisher(1, engine, com.match.application.engine.Engine.deferredUntilConfig().versions(), audience);
        NegativeControlSeams.apply(pub);
    }

    /** One tick of the publisher; what the reader got is added to {@link #frames}. */
    private void flush() {
        PublisherRig.flush(pub);
        frames.addAll(reader.books());
        reader.frames.clear();
    }

    /** Rest a bid at {@code BASE + ticksAboveBase * TICK} (no asks in the test, so nothing matches). */
    private void restBid(int ticksAboveBase) {
        engine.processLimitOrder(nextOrderId++, 7, true, BASE + ticksAboveBase * TICK, FixedPoint.fromDouble(1.0));
    }

    /** The writer-thread protocol around each mutating command: version, then publish. */
    private void commit(long bookVersion) {
        engine.setBookVersion(bookVersion);
    }

    @Test
    public void deepBookChangeMustNotBreakTheEmittedVersionChain() {
        // 25 resting bids: best 20 are visible, ranks 21-25 are below the published depth.
        for (int i = 6; i <= 30; i++) {
            restBid(i);
        }
        commit(1000);
        flush();
        assertEquals("initial full snapshot expected", 1, frames.size());
        assertEquals(1000, frames.get(0).bookVersion);

        // Deep-only change: a bid at rank 26 (BASE+1 < the 20 visible prices). The bid side version
        // bumps, but the visible top-20 is unchanged — by design nothing needs to be broadcast.
        restBid(1);
        commit(2000);
        flush();
        assertEquals("a deep-only change has an empty visible diff — no frame expected",
                1, frames.size());

        // Visible change: a new best bid. This MUST be delivered as a delta that extends the last
        // frame the consumer received (bookVersion=1000) — not the silently-skipped 2000.
        restBid(31);
        commit(3000);
        flush();
        assertEquals("visible change must emit a delta", 2, frames.size());

        BookFrame delta = frames.get(1);
        assertTrue("expected a BookDelta", !delta.isSnapshot());
        assertEquals(3000, delta.bookVersion);
        assertEquals("match#115: delta must chain from the last EMITTED frame's bookVersion; a "
                        + "fromVersion the consumer never received breaks the chain and freezes the book",
                1000, delta.fromVersion);
    }

    @Test
    public void emittedStreamIsChainContinuousAcrossManyMixedFlushes() {
        // Seed 30 bids and snapshot.
        for (int i = 6; i <= 35; i++) {
            restBid(i);
        }
        commit(1000);
        flush();

        // Interleave deep-only and visible mutations across flush cycles.
        long v = 1000;
        for (int round = 0; round < 10; round++) {
            v += 100;
            if (round % 2 == 0) {
                restBid(1 + round % 4); // deep: far below the visible window
            } else {
                restBid(36 + round);    // visible: new best bid
            }
            commit(v);
            flush();
        }

        assertTrue("expected the snapshot plus several deltas", frames.size() >= 2);
        long consumerVersion = -1;
        for (BookFrame f : frames) {
            if (!f.isSnapshot()) {
                assertEquals("delta does not extend the previously emitted frame", consumerVersion, f.fromVersion);
            }
            consumerVersion = f.bookVersion;
        }
    }

    // ---- an emptied book is published ----

    private static String describe(List<BookFrame> frames) {
        return frames.isEmpty() ? "length 0" : frames.toString();
    }

    @Test
    public void emptiedBookPublishesAllDeleteDelta() {
        restBid(6);
        restBid(7);
        restBid(8);
        commit(1000);
        flush();
        assertEquals("initial full snapshot expected", 1, frames.size());
        engine.cancelOrder(1, true);
        engine.cancelOrder(2, true);
        engine.cancelOrder(3, true);
        commit(2000);
        frames.clear();
        flush();
        if (frames.size() != 1 || frames.get(0).isSnapshot()) {
            fail("expected a BookDelta after the last level went, got " + describe(frames));
        }
        final BookFrame d = frames.get(0);
        assertEquals(2000, d.bookVersion);
        assertEquals("chains to the last emitted frame", 1000, d.fromVersion);
        assertEquals("one DELETE per vanished level", List.of(2, 2, 2), d.updateTypes);
        // and the chain continues from the empty state
        restBid(9);
        commit(3000);
        frames.clear();
        flush();
        assertEquals(1, frames.size());
        assertEquals(2000, frames.get(0).fromVersion);
        assertEquals(List.of(0), frames.get(0).updateTypes);
        // second cycle of the reset: empty again, then silent
        engine.cancelOrder(4, true);
        commit(4000);
        frames.clear();
        flush();
        if (frames.size() != 1 || frames.get(0).isSnapshot()) {
            fail("expected a BookDelta after the last level went again, got " + describe(frames));
        }
        assertEquals(4000, frames.get(0).bookVersion);
        assertEquals("chains to the NEW frame", 3000, frames.get(0).fromVersion);
        assertEquals("one DELETE for the one vanished level", List.of(2), frames.get(0).updateTypes);
        frames.clear();
        flush();
        assertEquals("the emptied state was published, the next flush is silent", "length 0", describe(frames));
    }

    @Test
    public void emptyBookAfterPromotionSendsEmptySnapshot() {
        restBid(6);
        commit(1000);
        flush();
        engine.cancelOrder(1, true);
        commit(2000);
        flush();
        audience.lead(new RecordingAudience.Lead(++term, RecordingAudience.EPOCH));
        frames.clear();
        flush();
        if (frames.size() != 1 || !frames.get(0).isSnapshot()) {
            fail("expected an empty BookSnapshot at a promotion, got " + describe(frames));
        }
        assertEquals(2000, frames.get(0).bookVersion);
        assertEquals(0, frames.get(0).bids + frames.get(0).asks);
        // a consumer holding the empty snapshot: the returning level chains from it
        restBid(7);
        commit(3000);
        frames.clear();
        flush();
        if (frames.size() != 1 || frames.get(0).isSnapshot()) {
            fail("expected a BookDelta from the empty snapshot, got " + describe(frames));
        }
        assertEquals("chains to the empty snapshot", 2000, frames.get(0).fromVersion);
        assertEquals(3000, frames.get(0).bookVersion);
        assertEquals("one NEW", List.of(0), frames.get(0).updateTypes);
        // the reset's second cycle, from the non-empty side
        audience.lead(new RecordingAudience.Lead(++term, RecordingAudience.EPOCH));
        frames.clear();
        flush();
        if (frames.size() != 1 || !frames.get(0).isSnapshot()) {
            fail("expected a BookSnapshot after the second promotion, got " + describe(frames));
        }
        assertEquals(3000, frames.get(0).bookVersion);
        assertEquals(1, frames.get(0).bids + frames.get(0).asks);
    }

    @Test
    public void emptyBookWithNothingPublishedStaysSilent() {
        // a versioned empty book: the published state is empty (sent once after a reset) ...
        restBid(6);
        engine.cancelOrder(1, true);
        commit(1000);
        flush();
        final int afterFirst = frames.size();
        assertEquals("the empty state was published once", 1, afterFirst);
        // ... and an add + cancel between two flushes changes the side versions, not the empty state
        restBid(7);
        engine.cancelOrder(2, true);
        commit(2000);
        flush();
        flush();
        assertEquals("no frame while the published state is empty and stays empty", afterFirst, frames.size());
    }

    /** A market no command has touched: a full book of version 0 at every leadership, then the first order's. */
    @Test
    public void anUntouchedMarketIsSentWithVersionZero() {
        flush();
        audience.lead(new RecordingAudience.Lead(++term, RecordingAudience.EPOCH));
        flush();
        flush();
        assertEquals(describe(frames), 2, frames.size());
        for (final BookFrame f : frames) {
            assertTrue(f.isSnapshot());
            assertEquals(0, f.bookVersion);
            assertEquals(0, f.bids + f.asks);
        }
        frames.clear();
        restBid(6);
        commit(1000);
        flush();
        assertEquals(describe(frames), 1, frames.size());
        assertTrue("a reader ignores a delta from version 0", frames.get(0).isSnapshot());
        assertEquals(1000, frames.get(0).bookVersion);
        assertEquals(1, frames.get(0).bids);
        // from here on deltas
        frames.clear();
        restBid(7);
        commit(2000);
        flush();
        assertEquals(describe(frames), 1, frames.size());
        assertEquals(1000, frames.get(0).fromVersion);
    }
}

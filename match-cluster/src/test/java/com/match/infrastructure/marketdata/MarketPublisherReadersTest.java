// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.publisher.MarketDataAudience.Lead;
import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.LastTradeDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.marketdata.PublisherRig.BookFrame;
import com.match.infrastructure.marketdata.RecordingAudience.RecordingReader;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * What each reader of one market is sent. The rule: a reader never gets a delta from a state it was not sent, whatever
 * happened to it or to another reader; and a reader's own trouble costs only that reader a full book.
 */
public class MarketPublisherReadersTest {

    private static final long BASE = FixedPoint.fromDouble(100.0);
    private static final long TICK = FixedPoint.fromDouble(1.0);

    private final ArrayMatchingEngine book = new ArrayMatchingEngine(BASE, FixedPoint.fromDouble(200.0), TICK, 1024);
    private final RecordingReader a = new RecordingReader();
    private final RecordingReader b = new RecordingReader();
    private final RecordingAudience audience = new RecordingAudience(a, b);
    private final MarketPublisher pub = publisher();
    private long version;

    private MarketPublisher publisher() {
        final MarketPublisher p = new MarketPublisher(1, book,
                com.match.application.engine.Engine.deferredUntilConfig().versions(), audience);
        NegativeControlSeams.apply(p);
        return p;
    }

    /** One more bid at a new price, and one tick of the publisher. */
    private void bidAndFlush() {
        version += 64;
        book.setBookVersion(version);
        book.processLimitOrder(version, 7, true, BASE + version / 64 * TICK, FixedPoint.fromDouble(1.0));
        PublisherRig.flush(pub);
    }

    private void trade(final long id) {
        pub.view().traded(id, BASE + id * TICK, 1_000 + id);
    }

    private static List<Long> tradeIds(final RecordingReader r) {
        return r.of(LastTradeDecoder.TEMPLATE_ID).stream().map(f -> new LastTradeDecoder()
                .wrapAndApplyHeader(new UnsafeBuffer(f), 0, new MessageHeaderDecoder()).tradeId()).toList();
    }

    /** Apply the frames as a strict reader does; the first one that does not fit is an error. */
    private static Map<Long, Long> bids(final RecordingReader r) {
        final TreeMap<Long, Long> levels = new TreeMap<>();
        long at = -1;
        for (final byte[] f : r.of(BookSnapshotDecoder.TEMPLATE_ID, BookDeltaDecoder.TEMPLATE_ID)) {
            final UnsafeBuffer buffer = new UnsafeBuffer(f);
            final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(buffer, 0);
            if (h.templateId() == BookSnapshotDecoder.TEMPLATE_ID) {
                final BookSnapshotDecoder d = new BookSnapshotDecoder().wrapAndApplyHeader(buffer, 0, h);
                at = d.bookVersion();
                levels.clear();
                d.bids().forEach(l -> levels.put(l.price(), l.quantity()));
            } else {
                final BookDeltaDecoder d = new BookDeltaDecoder().wrapAndApplyHeader(buffer, 0, h);
                assertEquals("a delta from a state the reader was not sent", at, d.fromVersion());
                at = d.bookVersion();
                d.changes().forEach(c -> {
                    if (c.updateTypeRaw() == 2) {
                        levels.remove(c.price());
                    } else {
                        levels.put(c.price(), c.quantity());
                    }
                });
            }
        }
        return levels;
    }

    /** The visible bids of the engine itself. */
    private Map<Long, Long> engineBids() {
        final com.match.application.orderbook.TopOfBook top = new com.match.application.orderbook.TopOfBook();
        book.top(top);
        final TreeMap<Long, Long> levels = new TreeMap<>();
        for (int i = 0; i < top.bids.count; i++) {
            levels.put(top.bids.prices[i], top.bids.quantities[i]);
        }
        return levels;
    }

    @Test
    public void aRefusedDeltaCostsThatReaderASnapshotAndTheOtherNothing() {
        bidAndFlush();
        b.refusals = 1;
        bidAndFlush();
        assertEquals("b missed the delta", 1, b.books().size());
        assertEquals("one attempt, no retry in the same flush", 2, b.offers);
        bidAndFlush();
        bidAndFlush();
        assertEquals("b: snapshot, then after the miss a snapshot and a delta", List.of(true, true, false),
                b.books().stream().map(BookFrame::isSnapshot).toList());
        assertEquals("a: one snapshot and three deltas", List.of(true, false, false, false),
                a.books().stream().map(BookFrame::isSnapshot).toList());
        assertEquals(engineBids(), bids(a));
        assertEquals(engineBids(), bids(b));
        assertEquals(1, audience.counters().failedOffers.get());
        assertEquals(1, audience.counters().forcedSnapshots.get());
        assertEquals("every frame taken is counted", a.frames.size() + b.frames.size(),
                audience.counters().framesSent.get());
    }

    /** The same script on a publisher that forgets the miss (the seam off): the strict reader finds the hole. */
    @Test
    public void controlAForgottenMissIsFound() {
        pub.snapshotAfterMissedFrame = false;
        bidAndFlush();
        b.refusals = 1;
        bidAndFlush();
        bidAndFlush();
        assertEquals(engineBids(), bids(a));
        final AssertionError e = org.junit.Assert.assertThrows(AssertionError.class, () -> bids(b));
        assertTrue(e.getMessage(), e.getMessage().startsWith("a delta from a state the reader was not sent"));
    }

    /** Refused snapshots, trades and deltas in every order: each reader ends with the engine's book. */
    @Test
    public void anyPatternOfRefusalsEndsWithTheRightBook() {
        final java.util.Random random = new java.util.Random(7);
        long trades = 0;
        for (int i = 0; i < 90; i++) {
            if (random.nextInt(3) == 0) {
                trade(++trades);
            }
            a.refusals = random.nextInt(4) == 0 ? 1 + random.nextInt(2) : 0;
            b.refusals = random.nextInt(2) == 0 ? 1 + random.nextInt(2) : 0;
            b.connected = random.nextInt(8) != 0;
            bidAndFlush();
        }
        a.refusals = b.refusals = 0;
        b.connected = true;
        bidAndFlush();
        bidAndFlush();
        assertEquals(engineBids(), bids(a));
        assertEquals(engineBids(), bids(b));
        assertTrue("non-vacuous", audience.counters().failedOffers.get() > 20);
        assertEquals("the newest trade reached both", List.of(trades, trades),
                List.of(last(tradeIds(a)), last(tradeIds(b))));
    }

    private static long last(final List<Long> ids) {
        return ids.get(ids.size() - 1);
    }

    /** A reader can stop reading after any frame: with a new book it has to hold the trade that made it already. */
    @Test
    public void theTradeComesBeforeTheBookItChanged() {
        bidAndFlush();
        trade(1);
        bidAndFlush();
        assertEquals("in step", List.of(BookSnapshotDecoder.TEMPLATE_ID, LastTradeDecoder.TEMPLATE_ID,
                BookDeltaDecoder.TEMPLATE_ID), templates(a));
        a.frames.clear();
        audience.lead(new Lead(2, RecordingAudience.EPOCH));
        PublisherRig.flush(pub);
        assertEquals("a full book", List.of(LastTradeDecoder.TEMPLATE_ID, BookSnapshotDecoder.TEMPLATE_ID),
                templates(a));
    }

    /** The trade is not taken: no book for that reader now, then the whole state, the trade first again. */
    @Test
    public void withoutTheTradeAReaderIsNotOfferedTheBook() {
        bidAndFlush();
        for (final boolean inStep : new boolean[]{true, false}) {
            if (!inStep) {
                audience.lead(new Lead(2, RecordingAudience.EPOCH));
            }
            b.frames.clear();
            b.offers = 0;
            b.refusals = 1;
            trade(inStep ? 1 : 2);
            bidAndFlush();
            assertEquals("only the trade was offered", 1, b.offers);
            assertEquals(List.of(), templates(b));
            PublisherRig.flush(pub); // the book did not change
            assertEquals(List.of(LastTradeDecoder.TEMPLATE_ID, BookSnapshotDecoder.TEMPLATE_ID), templates(b));
            assertEquals(engineBids(), bids(b));
        }
        assertEquals(engineBids(), bids(a));
    }

    private static List<Integer> templates(final RecordingReader r) {
        return r.frames.stream()
                .map(f -> new MessageHeaderDecoder().wrap(new UnsafeBuffer(f), 0).templateId()).toList();
    }

    @Test
    public void aReaderThatJoinsLaterStartsWithTheFullBookAndTheOthersGoOn() {
        audience.readers(a);
        trade(1);
        bidAndFlush();
        bidAndFlush();
        audience.readers(a, b);
        PublisherRig.flush(pub); // the book did not change
        assertEquals("the new reader gets the book at once", 1, b.books().size());
        assertTrue(b.books().get(0).isSnapshot());
        assertEquals("and the last trade", List.of(1L), tradeIds(b));
        assertEquals("the one before it gets nothing more", 2, a.books().size());
        bidAndFlush();
        assertEquals(engineBids(), bids(a));
        assertEquals(engineBids(), bids(b));
    }

    @Test
    public void aReaderNotConnectedYetGetsItsBookWhenItIs() {
        b.connected = false;
        bidAndFlush();
        bidAndFlush();
        assertEquals("nothing is offered to a stream nobody receives", 0, b.offers);
        assertEquals("and that is no failure", 0, audience.counters().failedOffers.get());
        b.connected = true;
        PublisherRig.flush(pub);
        assertEquals(engineBids(), bids(b));
    }

    /** Trades between two flushes are not all sent: the newest one is. */
    @Test
    public void theLastTradeIsConflatedAndRepeatedWithEverySnapshot() {
        bidAndFlush();
        assertEquals("a market that never traded sends no trade", List.of(), tradeIds(a));
        trade(1);
        trade(2);
        trade(3);
        bidAndFlush();
        PublisherRig.flush(pub);
        assertEquals("the newest, once", List.of(3L), tradeIds(a));
        audience.lead(new Lead(2, RecordingAudience.EPOCH));
        PublisherRig.flush(pub);
        assertEquals("again with the snapshot of a new leadership", List.of(3L, 3L), tradeIds(a));
    }

    @Test
    public void everyFrameCarriesTheLeadershipItWasSentUnder() {
        bidAndFlush();
        trade(1);
        bidAndFlush();
        audience.lead(new Lead(9, RecordingAudience.EPOCH));
        bidAndFlush();
        assertEquals(List.of(1L, 1L, 9L), a.books().stream().map(f -> f.term).toList());
        assertTrue("the first frame of a term is a full book", a.books().get(2).isSnapshot());
        for (final byte[] f : a.frames) {
            assertEquals(RecordingAudience.EPOCH, new UnsafeBuffer(f).getLong(16, java.nio.ByteOrder.LITTLE_ENDIAN));
        }
    }

    @Test
    public void withoutALeadershipOrAnEpochNothingIsOffered() {
        audience.lead(null);
        bidAndFlush();
        audience.lead(new Lead(3, 0));
        bidAndFlush();
        assertEquals(0, a.offers + b.offers);
        audience.lead(new Lead(3, RecordingAudience.EPOCH));
        PublisherRig.flush(pub);
        assertEquals("the epoch is bound: the book goes out without another change", engineBids(), bids(a));
        assertFalse(bids(a).isEmpty());
    }

    /** A flush that throws is counted, and nobody is left on a half-sent state. */
    @Test
    public void aFlushThatThrowsEndsInSnapshots() {
        bidAndFlush();
        final RecordingReader broken = a;
        audience.readers(broken, b, new com.match.application.publisher.MarketDataAudience.Reader() {
            private int left = 1;

            @Override
            public boolean isConnected() {
                return true;
            }

            @Override
            public boolean offer(final org.agrona.DirectBuffer buffer, final int offset, final int length) {
                if (left-- > 0) {
                    throw new IllegalStateException("injected");
                }
                return true;
            }
        });
        bidAndFlush();
        assertEquals(1, audience.counters().flushErrors.get());
        bidAndFlush();
        assertEquals("no further error", 1, audience.counters().flushErrors.get());
        assertNotEquals(0, version);
        assertEquals(engineBids(), bids(a));
        assertEquals(engineBids(), bids(b));
    }
}

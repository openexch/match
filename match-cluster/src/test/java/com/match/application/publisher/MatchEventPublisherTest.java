// SPDX-License-Identifier: Apache-2.0
package com.match.application.publisher;

import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.orderbook.TopOfBook;
import com.match.domain.FixedPoint;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** The newest trade of a market on its way from the engine's sink to the market data, and the view that carries it. */
public class MatchEventPublisherTest {

    private static final long TICK = FixedPoint.fromDouble(1.0);
    private static final int LEVELS = TopOfBook.LEVELS;

    private final MatchEventPublisher publisher = new MatchEventPublisher();
    private final ArrayMatchingEngine book = new ArrayMatchingEngine(TICK, 1_000 * TICK, TICK, 1_024);
    private final MarketView view = new MarketView(1, book);

    private boolean trade(final int market, final long id) {
        return publisher.publishTradeExecution(market, 1_000 + id, id, 0, 1, 1, 2, 2, 50 + id, 10, true, 0, 0, 0);
    }

    @Test
    public void theViewCarriesTheNewestTradeOfItsMarketOnly() {
        final MarketView other = new MarketView(2, book);
        publisher.add(view);
        publisher.add(other);
        assertTrue(trade(1, 7));
        assertTrue(trade(1, 8));
        assertTrue(trade(2, 9));
        view.ask();
        other.ask();
        assertTrue(view.fill());
        assertTrue(other.fill());
        assertEquals(8, view.tradeId());
        assertEquals(58, view.tradePrice());
        assertEquals(1_008, view.tradeTimeUs());
        assertEquals(9, other.tradeId());
    }

    /** A view belongs to the publisher until it asks again: what happens meanwhile does not show in it. */
    @Test
    public void aViewNobodyAskedForIsNotTouched() {
        publisher.add(view);
        trade(1, 1);
        assertFalse(view.fill());
        assertEquals(0, view.tradeId());
        view.ask();
        assertTrue(view.fill());
        trade(1, 2);
        assertFalse(view.fill());
        assertEquals(1, view.tradeId());
    }

    @Test
    public void aTradeOfAMarketWithoutMarketDataIsAnsweredFalse() {
        assertFalse(trade(1, 1));
    }

    @Test
    public void aSecondViewForAMarketIsRefused() {
        publisher.add(view);
        assertThrows(IllegalStateException.class, () -> publisher.add(new MarketView(1, book)));
    }

    /**
     * A writer at full speed that keeps both sides of the book and the newest trade tied to one number, and a reader
     * at full speed: every view must be of one moment. State n has the best bid's quantity n, the ask's quantity n,
     * book version n, book time 2n and trade n at price 3n.
     */
    @Test
    public void aViewIsNeverHalfWritten() throws Exception {
        publisher.add(view);
        final AtomicBoolean stop = new AtomicBoolean();
        final long[] written = new long[1];
        final Thread writer = new Thread(() -> {
            for (long n = 1; !stop.get(); n++) {
                write(n);
                view.fill();
                written[0] = n;
            }
        });
        writer.start();
        long views = 0;
        long last = 0;
        try {
            final long end = System.nanoTime() + 2_000_000_000L;
            while (System.nanoTime() < end) {
                view.ask();
                while (view.isAsked()) {
                    Thread.onSpinWait();
                }
                final long n = view.top().bookVersion;
                assertTrue("goes back from " + last + " to " + n, n >= last);
                last = n;
                if (n == 0) {
                    continue;
                }
                assertEquals("", halfWritten(n));
                views++;
            }
        } finally {
            stop.set(true);
            writer.join();
        }
        assertTrue(views + " views of " + written[0] + " states", views > 10_000 && written[0] > views);
    }

    /** The same check finds a view that is read while the service thread still has it. */
    @Test
    public void controlReadingAViewThatIsAskedForFindsHalfWrittenOnes() throws Exception {
        final AtomicBoolean stop = new AtomicBoolean();
        final Thread writer = new Thread(() -> {
            for (long n = 1; !stop.get(); n++) {
                write(n);
                view.ask();
                view.fill();
            }
        });
        publisher.add(view);
        writer.start();
        String found = "";
        try {
            final long end = System.nanoTime() + 20_000_000_000L;
            while (found.isEmpty() && System.nanoTime() < end) {
                final long n = view.top().bookVersion;
                found = n == 0 ? "" : halfWritten(n);
            }
        } finally {
            stop.set(true);
            writer.join();
        }
        assertFalse("a view read by both threads was never found half written", found.isEmpty());
    }

    private void write(final long n) {
        book.clear();
        for (int i = 0; i < LEVELS; i++) {
            book.addOrderNoMatch(2 * i + 1, 1, true, (100 - i) * TICK, n);
            book.addOrderNoMatch(2 * i + 2, 1, false, (200 + i) * TICK, n);
        }
        book.setBookVersion(n);
        book.setBookTime(2 * n);
        publisher.publishTradeExecution(1, 5 * n, n, 0, 1, 1, 2, 2, 3 * n, 1, true, 0, 0, 0);
    }

    private String halfWritten(final long n) {
        final TopOfBook top = view.top();
        for (int i = 0; i < LEVELS; i++) {
            if (top.bids.quantities[i] != n || top.asks.quantities[i] != n) {
                return "level " + i + " of state " + n + ": " + top.bids.quantities[i] + "/" + top.asks.quantities[i];
            }
        }
        return top.bids.count == LEVELS && top.asks.count == LEVELS && top.bookTime == 2 * n && view.tradeId() == n
                && view.tradePrice() == 3 * n && view.tradeTimeUs() == 5 * n ? "" : "state " + n + " is of two moments";
    }
}

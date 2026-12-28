// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.engine.Engine;
import com.match.application.engine.TestEngines;
import com.match.application.orderbook.TopOfBook;
import com.match.application.publisher.MarketDataAudience;
import com.match.application.publisher.MatchEventPublisher;
import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.LastTradeDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.journal.SettlementJournal;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The market data publisher stands still while the member applies a long log with large sweeps. The member does not
 * notice: every trade is in the journal, and when the publisher goes on its reader ends with the right book.
 */
public class HeldPublisherTest {

    private static final long ONE = FixedPoint.fromDouble(1);
    private static final int SWEEPS = 200;
    private static final int MAKERS = 400;

    /** Blocks its caller in the first offer until it is let go. */
    private static final class HoldingReader implements MarketDataAudience.Reader {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final RecordingAudience.RecordingReader frames = new RecordingAudience.RecordingReader();

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public synchronized boolean offer(final DirectBuffer buffer, final int offset, final int length) {
            held.countDown();
            try {
                go.await();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return frames.offer(buffer, offset, length);
        }

        synchronized byte[] last(final int template) {
            final var all = frames.of(template);
            return all.isEmpty() ? null : all.get(all.size() - 1);
        }
    }

    @Test
    public void theMemberGoesOnAndTheReaderEndsWithTheRightBook() throws Exception {
        final Engine engine = TestEngines.withCompiledMarkets();
        final SettlementJournal journal = new SettlementJournal(1 << 20);
        final MatchEventPublisher sink = new MatchEventPublisher();
        sink.setSettlementJournal(journal);
        engine.setEventPublisher(sink);
        final HoldingReader reader = new HoldingReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        final MarketPublisher market = new MarketPublisher(1, engine.getEngine(1), engine.versions(), audience);
        sink.add(market.view());
        final MarketDataPublisher publisher = new MarketDataPublisher(audience, com.match.infrastructure.TransportConfig.IdleMode.SLEEP);
        publisher.add(market);
        publisher.start();
        final long[] trades = new long[1];
        long id = 0;
        try {
            apply(engine, ++id, 0, 58_000, 1);
            while (reader.held.getCount() > 0) {
                publisher.fillOne();
            }
            for (int s = 0; s < SWEEPS; s++) {
                for (int m = 0; m < MAKERS; m++) {
                    apply(engine, ++id, 1, 59_000, 1);
                    publisher.fillOne();
                    drain(journal, trades);
                }
                apply(engine, ++id, 0, 59_000, MAKERS);
                publisher.fillOne();
                drain(journal, trades);
            }
            assertEquals("every trade is journaled", (long) SWEEPS * MAKERS, trades[0]);
            assertTrue("more than the former queue held", trades[0] > 65_536);
            assertEquals("the publisher sent nothing meanwhile", 0, reader.frames.offers);

            apply(engine, ++id, 0, 58_500, 3); // the last state: two bids
            reader.go.countDown();
            // Whatever it missed comes as one change: the frames of one round, not a backlog.
            final long end = System.nanoTime() + 10_000_000_000L;
            while (lastTrade(reader) != (long) SWEEPS * MAKERS) {
                assertTrue("the last trade", System.nanoTime() < end);
                publisher.fillOne();
            }
            audience.lead(new MarketDataAudience.Lead(2, RecordingAudience.EPOCH)); // a full book to compare
            while (snapshotTerm(reader) != 2) {
                assertTrue("a full book", System.nanoTime() < end);
                publisher.fillOne();
            }
        } finally {
            reader.go.countDown();
            publisher.close();
        }
        assertEquals(0, audience.counters().publisherRestarts.get());
        assertTrue("no backlog: " + reader.frames.offers + " frames", reader.frames.offers < 12);
        final BookSnapshotDecoder book = new BookSnapshotDecoder().wrapAndApplyHeader(
                new UnsafeBuffer(reader.last(BookSnapshotDecoder.TEMPLATE_ID)), 0, new MessageHeaderDecoder());
        final TopOfBook top = new TopOfBook();
        engine.getEngine(1).top(top);
        assertEquals(top.bookVersion, book.bookVersion());
        assertEquals(2, top.bids.count);
        int i = 0;
        for (final BookSnapshotDecoder.BidsDecoder bid : book.bids()) {
            assertEquals(top.bids.prices[i], bid.price());
            assertEquals(top.bids.quantities[i++], bid.quantity());
        }
        assertEquals(2, i);
        assertEquals(0, book.asks().count());
        engine.close();
    }

    private static long lastTrade(final HoldingReader reader) {
        final byte[] frame = reader.last(LastTradeDecoder.TEMPLATE_ID);
        return frame == null ? 0 : new LastTradeDecoder()
                .wrapAndApplyHeader(new UnsafeBuffer(frame), 0, new MessageHeaderDecoder()).tradeId();
    }

    private static long snapshotTerm(final HoldingReader reader) {
        final byte[] frame = reader.last(BookSnapshotDecoder.TEMPLATE_ID);
        return frame == null ? 0 : new BookSnapshotDecoder()
                .wrapAndApplyHeader(new UnsafeBuffer(frame), 0, new MessageHeaderDecoder()).leadershipTermId();
    }

    private static void apply(final Engine engine, final long id, final int side, final long price, final long quantity) {
        engine.setCurrentLogPosition(id * 128);
        final com.match.domain.commands.CreateOrderCommand cmd = new com.match.domain.commands.CreateOrderCommand();
        cmd.setUserId(500 + id);
        cmd.setOmsOrderId(id);
        cmd.setPrice(FixedPoint.fromDouble(price));
        cmd.setQuantity(quantity * ONE);
        cmd.setTotalPrice(0L);
        cmd.setOrderSide(side == 0 ? com.match.domain.enums.OrderSide.BID : com.match.domain.enums.OrderSide.ASK);
        cmd.setOrderType(com.match.domain.enums.OrderType.LIMIT);
        TestEngines.accept(engine, 1, Engine.CMD_CREATE, cmd, engine.advanceLogTime(1_000L + id));
    }

    private static void drain(final SettlementJournal journal, final long[] trades) {
        journal.ringBuffer().read((type, buffer, index, length) -> trades[0] += type == 1 ? 1 : 0, Integer.MAX_VALUE);
    }
}

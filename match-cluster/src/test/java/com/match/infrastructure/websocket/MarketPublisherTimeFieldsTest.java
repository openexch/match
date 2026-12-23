// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.websocket;

import com.match.application.engine.Engine;
import com.match.application.engine.TestEngines;
import com.match.application.publisher.MarketDataBroadcaster;
import com.match.application.publisher.OrderStatusType;
import com.match.application.publisher.PublishEvent;
import com.match.domain.FixedPoint;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.generated.OrderStatusBatchDecoder;
import com.match.infrastructure.generated.TradeExecutionBatchDecoder;
import com.match.infrastructure.generated.TradesBatchDecoder;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The two clocks of an egress frame are separate fields. Every message-level time is the publisher's wall clock
 * ({@code sentAtUs}); every cluster time ({@code clusterTimeUs}) is the engine's clamped log time and never the wall
 * clock. The book frames carry a cluster time too: the clamped log time of the last change of the book (before
 * order schema 13 they carried only the wall clock). Both clocks are epoch microseconds (one frame, one unit): the
 * wall clock is bracketed in microseconds, so a millisecond stamp in a {@code sentAtUs} field fails the bracket.
 */
public class MarketPublisherTimeFieldsTest {

    /** Far from any wall clock reading: a frame that carries the wall clock in a cluster field cannot pass. */
    private static final long T1 = 1_000_000_400L;
    private static final long T2 = 1_000_000_900L;
    private static final int MARKET = 1;

    @Test
    public void bookFramesCarryTheClusterTimeOfTheLastChange() {
        for (final String impl : new String[] {"array", "direct"}) {
            bookFramesCarryTheClusterTimeOfTheLastChange(impl);
        }
    }

    /**
     * A restored book carries the time of its last change, recorded in the image, not the snapshot's log time: a
     * member that never restarted publishes the same time for it.
     */
    @Test
    public void aRestoredBookCarriesTheTimeOfItsLastChange() {
        for (final String impl : new String[] {"array", "direct"}) {
            final Engine live = TestEngines.withCompiledMarkets(impl);
            rest(live, 64, T1, 1, 60_000);
            live.advanceLogTime(T2); // a later entry moved the log time past the book's last change
            final org.agrona.ExpandableArrayBuffer image = new org.agrona.ExpandableArrayBuffer();
            final int length = com.match.infrastructure.persistence.SnapshotCodec.serialize(live, java.util.concurrent.TimeUnit.MICROSECONDS, image);
            final Engine engine = Engine.deferredUntilConfig();
            com.match.infrastructure.persistence.SnapshotCodec.deserialize(image, 0, length, engine);
            assertEquals(impl + ": the log time rode the image", T2, engine.logTime());
            engine.republishRestoredBooks();
            final MarketPublisher pub = new MarketPublisher(MARKET, "BTC-USD", null,
                com.match.application.engine.Engine.deferredUntilConfig().versions());
            final Capture bc = new Capture();
            pub.setMatchingEngine(engine.getEngine(MARKET));
            pub.setBroadcaster(bc);
            final long wall0 = wallUs();
            pub.flushBuffers();
            final long wall1 = wallUs();
            final List<byte[]> book = bc.of(BookSnapshotDecoder.TEMPLATE_ID);
            assertEquals(impl + ": one snapshot", 1, book.size());
            assertBookTimes("BookSnapshot", book.get(0), T1, wall0, wall1);
            final BookSnapshotDecoder d = new BookSnapshotDecoder().wrapAndApplyHeader(new UnsafeBuffer(book.get(0)), 0,
                    new MessageHeaderDecoder());
            assertEquals(impl + ": and its version", 64, d.bookVersion());
        }
    }

    private static void bookFramesCarryTheClusterTimeOfTheLastChange(final String impl) {
        final Engine engine = TestEngines.withCompiledMarkets(impl);
        final MarketPublisher pub = new MarketPublisher(MARKET, "BTC-USD", null,
                com.match.application.engine.Engine.deferredUntilConfig().versions());
        final Capture bc = new Capture();
        pub.setMatchingEngine(engine.getEngine(MARKET));
        pub.setBroadcaster(bc);

        final long wall0 = wallUs();
        rest(engine, 64, T1, 1, 60_000);
        pub.flushBuffers();
        rest(engine, 192, T2, 2, 60_010);
        pub.flushBuffers();
        final long wall1 = wallUs();

        final List<byte[]> book = bc.of(BookSnapshotDecoder.TEMPLATE_ID, BookDeltaDecoder.TEMPLATE_ID);
        assertEquals(impl + ": a snapshot, then a delta", 2, book.size());
        assertBookTimes("BookSnapshot", book.get(0), T1, wall0, wall1);
        assertBookTimes("BookDelta", book.get(1), T2, wall0, wall1);
    }

    @Test
    public void tradeAndStatusEntriesCarryClusterTimeAndTheBatchCarriesTheWallClock() throws Exception {
        final MarketPublisher pub = new MarketPublisher(MARKET, "BTC-USD", null,
                com.match.application.engine.Engine.deferredUntilConfig().versions());
        final Capture bc = new Capture();
        pub.setBroadcaster(bc);

        final long wall0 = wallUs();
        final PublishEvent trade = new PublishEvent();
        trade.setTradeExecution(MARKET, T1, 100, 700, 7, 800, 8, FixedPoint.fromDouble(60_000.0),
                FixedPoint.fromDouble(1.0), true, 0, 0, 0L);
        pub.onEvent(trade, 0, false);
        final PublishEvent status = new PublishEvent();
        status.setOrderStatusUpdate(MARKET, T2, 500, 200L, OrderStatusType.NEW, FixedPoint.fromDouble(1.0), 0L,
                FixedPoint.fromDouble(60_000.0), true, 0L, 0, 0L);
        pub.onEvent(status, 1, false);
        pub.onShutdown();
        final long wall1 = wallUs();

        final MessageHeaderDecoder h = new MessageHeaderDecoder();
        final UnsafeBuffer tb = new UnsafeBuffer(bc.of(TradesBatchDecoder.TEMPLATE_ID).get(0));
        final TradesBatchDecoder trades = new TradesBatchDecoder().wrapAndApplyHeader(tb, 0, h);
        assertWall("TradesBatch.sentAtUs", trades.sentAtUs(), wall0, wall1);
        assertEquals("TradesBatch.trades.clusterTimeUs", T1, trades.trades().next().clusterTimeUs());

        final UnsafeBuffer eb = new UnsafeBuffer(bc.of(TradeExecutionBatchDecoder.TEMPLATE_ID).get(0));
        final TradeExecutionBatchDecoder exec = new TradeExecutionBatchDecoder().wrapAndApplyHeader(eb, 0, h);
        assertWall("TradeExecutionBatch.sentAtUs", exec.sentAtUs(), wall0, wall1);
        assertEquals("TradeExecutionBatch.trades.clusterTimeUs", T1, exec.trades().next().clusterTimeUs());

        final UnsafeBuffer sb = new UnsafeBuffer(bc.of(OrderStatusBatchDecoder.TEMPLATE_ID).get(0));
        final OrderStatusBatchDecoder st = new OrderStatusBatchDecoder().wrapAndApplyHeader(sb, 0, h);
        assertWall("OrderStatusBatch.sentAtUs", st.sentAtUs(), wall0, wall1);
        assertEquals("OrderStatusBatch.orders.clusterTimeUs", T2, st.orders().next().clusterTimeUs());
    }

    /**
     * Control: a publisher that stamps its wall clock into the book frames' cluster field (the BOOK_CLUSTER_TIME seam
     * off, the defect v13 removes) fails the check by name, on the snapshot and on the delta.
     */
    @Test
    public void controlAPublisherThatStampsTheWallClockIsNamed() {
        final Engine engine = TestEngines.withCompiledMarkets();
        final MarketPublisher pub = new MarketPublisher(MARKET, "BTC-USD", null,
                com.match.application.engine.Engine.deferredUntilConfig().versions());
        pub.bookClusterTime = false;
        final Capture bc = new Capture();
        pub.setMatchingEngine(engine.getEngine(MARKET));
        pub.setBroadcaster(bc);
        final long wall0 = wallUs();
        rest(engine, 64, T1, 1, 60_000);
        pub.flushBuffers();
        rest(engine, 192, T2, 2, 60_010);
        pub.flushBuffers();
        final long wall1 = wallUs();

        final List<byte[]> book = bc.of(BookSnapshotDecoder.TEMPLATE_ID, BookDeltaDecoder.TEMPLATE_ID);
        assertEquals("a snapshot, then a delta", 2, book.size());
        final AssertionError snapshot = assertThrows(AssertionError.class,
                () -> assertBookTimes("BookSnapshot", book.get(0), T1, wall0, wall1));
        assertTrue(snapshot.getMessage(), snapshot.getMessage().startsWith("BookSnapshot.clusterTimeUs is the wall clock ("));
        assertTrue(snapshot.getMessage(), snapshot.getMessage().endsWith("expected the book's cluster time " + T1));
        final AssertionError delta = assertThrows(AssertionError.class,
                () -> assertBookTimes("BookDelta", book.get(1), T2, wall0, wall1));
        assertTrue(delta.getMessage(), delta.getMessage().startsWith("BookDelta.clusterTimeUs is the wall clock ("));
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private static void rest(final Engine engine, final long position, final long clusterTime, final long omsOrderId,
                             final double price) {
        engine.setCurrentLogPosition(position);
        final CreateOrderCommand cmd = new CreateOrderCommand();
        cmd.setUserId(500 + omsOrderId);
        cmd.setOmsOrderId(omsOrderId);
        cmd.setPrice(FixedPoint.fromDouble(price));
        cmd.setQuantity(FixedPoint.fromDouble(1.0));
        cmd.setTotalPrice(0L);
        cmd.setOrderSide(OrderSide.BID);
        cmd.setOrderType(OrderType.LIMIT);
        com.match.application.engine.TestEngines.accept(engine, MARKET, Engine.CMD_CREATE, cmd, clusterTime);
    }

    private static void assertBookTimes(final String what, final byte[] frame, final long clusterTime,
                                        final long wall0, final long wall1) {
        final UnsafeBuffer b = new UnsafeBuffer(frame);
        final MessageHeaderDecoder h = new MessageHeaderDecoder();
        final long sentAt;
        final long cluster;
        if (what.equals("BookSnapshot")) {
            final BookSnapshotDecoder d = new BookSnapshotDecoder().wrapAndApplyHeader(b, 0, h);
            sentAt = d.sentAtUs();
            cluster = d.clusterTimeUs();
        } else {
            final BookDeltaDecoder d = new BookDeltaDecoder().wrapAndApplyHeader(b, 0, h);
            sentAt = d.sentAtUs();
            cluster = d.clusterTimeUs();
        }
        if (cluster >= wall0 && cluster <= wall1) {
            throw new AssertionError(what + ".clusterTimeUs is the wall clock (" + cluster
                    + "), expected the book's cluster time " + clusterTime);
        }
        assertEquals(what + ".clusterTimeUs", clusterTime, cluster);
        assertWall(what + ".sentAtUs", sentAt, wall0, wall1);
    }

    /**
     * Control: a publisher that stamps its wall clock in milliseconds (the WALL_CLOCK_MICROS seam off, the unit defect
     * v13 removes) fails the check by name on the batch frames it sends; with the seam on the same frames pass it
     * ({@link #tradeAndStatusEntriesCarryClusterTimeAndTheBatchCarriesTheWallClock}).
     */
    @Test
    public void controlAPublisherThatStampsMillisecondsIsNamed() throws Exception {
        final MarketPublisher pub = new MarketPublisher(MARKET, "BTC-USD", null,
                com.match.application.engine.Engine.deferredUntilConfig().versions());
        pub.wallClockMicros = false;
        final Capture bc = new Capture();
        pub.setBroadcaster(bc);
        final long wall0 = wallUs();
        final PublishEvent trade = new PublishEvent();
        trade.setTradeExecution(MARKET, T1, 100, 700, 7, 800, 8, FixedPoint.fromDouble(60_000.0),
                FixedPoint.fromDouble(1.0), true, 0, 0, 0L);
        pub.onEvent(trade, 0, false);
        pub.onShutdown();
        final long wall1 = wallUs();

        final UnsafeBuffer tb = new UnsafeBuffer(bc.of(TradesBatchDecoder.TEMPLATE_ID).get(0));
        final long ms = new TradesBatchDecoder().wrapAndApplyHeader(tb, 0, new MessageHeaderDecoder()).sentAtUs();
        assertTrue("the seam stamped the wall clock in milliseconds: " + ms,
                ms >= wall0 / 1_000L - 1 && ms <= wall1 / 1_000L + 1);
        final AssertionError e = assertThrows(AssertionError.class, () -> assertWall("TradesBatch.sentAtUs", ms, wall0,
                wall1));
        assertTrue(e.getMessage(), e.getMessage().startsWith("TradesBatch.sentAtUs = " + ms + " is the publisher's wall"
                + " clock in ["));
        final UnsafeBuffer eb = new UnsafeBuffer(bc.of(TradeExecutionBatchDecoder.TEMPLATE_ID).get(0));
        final long execMs = new TradeExecutionBatchDecoder().wrapAndApplyHeader(eb, 0, new MessageHeaderDecoder())
                .sentAtUs();
        assertThrows(AssertionError.class, () -> assertWall("TradeExecutionBatch.sentAtUs", execMs, wall0, wall1));
    }

    /** The wall clock in epoch microseconds, read apart from the publisher (a millisecond stamp falls far below). */
    private static long wallUs() {
        final java.time.Instant now = java.time.Instant.now();
        return Math.addExact(Math.multiplyExact(now.getEpochSecond(), 1_000_000L), now.getNano() / 1_000L);
    }

    private static void assertWall(final String what, final long value, final long wall0, final long wall1) {
        assertTrue(what + " = " + value + " is the publisher's wall clock in [" + wall0 + ", " + wall1 + "]",
                value >= wall0 && value <= wall1);
    }

    /** Every frame the publisher offers, on either lane. */
    private static final class Capture implements MarketDataBroadcaster {
        final List<byte[]> frames = new ArrayList<>();

        @Override
        public boolean hasSubscribers() {
            return true;
        }

        @Override
        public void broadcast(final DirectBuffer buffer, final int offset, final int length) {
            final byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            frames.add(copy);
        }

        @Override
        public void broadcastReliable(final DirectBuffer buffer, final int offset, final int length) {
            broadcast(buffer, offset, length);
        }

        List<byte[]> of(final int... templates) {
            final List<byte[]> out = new ArrayList<>();
            final MessageHeaderDecoder h = new MessageHeaderDecoder();
            for (final byte[] f : frames) {
                final int t = h.wrap(new UnsafeBuffer(f), 0).templateId();
                for (final int want : templates) {
                    if (t == want) {
                        out.add(f);
                    }
                }
            }
            return out;
        }
    }
}

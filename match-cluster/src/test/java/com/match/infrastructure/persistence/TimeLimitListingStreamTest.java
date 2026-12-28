// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.orderbook.OrderBookProbe;
import com.match.application.orderbook.OrderRejectReason;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.infrastructure.generated.BookDeltaEncoder;
import com.match.infrastructure.generated.BookSnapshotEncoder;
import com.match.infrastructure.generated.LastTradeDecoder;
import com.match.infrastructure.marketdata.MarketPublisher;
import com.match.infrastructure.marketdata.MarketPublisherAccess;
import com.match.infrastructure.marketdata.RecordingAudience;
import com.match.infrastructure.marketdata.RecordingAudience.RecordingReader;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static com.match.infrastructure.persistence.TifFrames.*;
import static org.junit.Assert.*;

/**
 * The time limit of an immediate order, a market listed while running and the market data stream in one engine: every
 * command a frame through the real {@link SbeDemuxer}, every market with a real {@link MarketPublisher} whose reader
 * keeps the frames.
 */
public class TimeLimitListingStreamTest {

    private static final long T0 = 1_700_000_000_000_000L;
    private static final long AT = T0 + 10_000_000L;
    private static final int LISTED = 2;

    /** A member with the journal armed; its market data starts at {@link #flush}, one publisher for every market. */
    private static final class Member implements AutoCloseable {
        final Replica r;
        final RecordingReader reader = new RecordingReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        final Map<Integer, MarketPublisher> publishers = new LinkedHashMap<>();
        long position = 64;

        Member(final Replica r) {
            this.r = r;
        }

        static Member virgin() {
            return new Member(new Replica(Engine.deferredUntilConfig(), BehaviourTwoHarness.Shape.VIEWLESS));
        }

        static Member restoredFrom(final byte[] image) {
            final Member m = virgin();
            SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, m.r.h.engine);
            return m;
        }

        Engine engine() {
            return r.h.engine;
        }

        List<byte[]> apply(final long time, final byte[] frame) {
            final List<byte[]> out = r.apply(new Entry(frame, position, time));
            position += 160;
            return out;
        }

        /** One round of every market's publisher; the frames it sent. */
        List<byte[]> flush() {
            engine().getEngines().forEach((id, book) -> {
                if (!publishers.containsKey((int) id)) {
                    final MarketPublisher p = new MarketPublisher(id, book, engine().versions(), audience);
                    r.h.publisher.add(p.view());
                    publishers.put(id, p);
                }
            });
            final int from = reader.frames.size();
            publishers.values().forEach(MarketPublisherAccess::flush);
            return new ArrayList<>(reader.frames.subList(from, reader.frames.size()));
        }

        /** What a reader that arrives now is told, on every market. */
        List<byte[]> newReader() {
            final RecordingReader late = new RecordingReader();
            audience.readers(reader, late);
            flush();
            audience.readers(reader);
            return replicated(late.frames);
        }

        @Override
        public void close() {
            r.close();
        }
    }

    private static int template(final byte[] frame) {
        return BehaviourTwoHarness.templateId(frame);
    }

    /**
     * The frames without the one field that no log decides: sentAtUs is the sender's own clock.
     */
    private static List<byte[]> replicated(final List<byte[]> frames) {
        final List<byte[]> out = new ArrayList<>();
        for (final byte[] f : frames) {
            final byte[] copy = f.clone();
            if (template(f) == BookSnapshotEncoder.TEMPLATE_ID) {
                new UnsafeBuffer(copy).setMemory(8 + BookSnapshotEncoder.sentAtUsEncodingOffset(), 8, (byte) 0);
            } else if (template(f) == BookDeltaEncoder.TEMPLATE_ID) {
                new UnsafeBuffer(copy).setMemory(8 + BookDeltaEncoder.sentAtUsEncodingOffset(), 8, (byte) 0);
            }
            out.add(copy);
        }
        return out;
    }

    private byte[] genesis() {
        return genesis(1_000);
    }

    private byte[] genesis(final int commandLedgerCapacity) {
        return engineConfigWith(1, 2, G, 15, commandLedgerCapacity, false, 4_096, 100, 0, 1);
    }

    private static byte[] listing() {
        return addMarket(G, 1, LISTED, "NEW", fp(58_000), fp(61_000), fp(1));
    }

    private static byte[] order(final int market, final long h, final long user, final int side, final double price,
                                final double qty, final int type, final int tif, final long executeBeforeUs) {
        final long budget = type == MARKET && side == BID ? fp(1_000_000) : 0L;
        return durableRaw(h, coreIdLow(0, CREATE), CREATE, user, h, 0L, side, fp(price), fp(qty), budget, type, tif, 0L,
                market, executeBeforeUs);
    }

    /** MARKET, IOC and FOK: a buy of 1 that fills against an ask of 60000. */
    private static byte[] immediate(final int kind, final int market, final long h, final long executeBeforeUs) {
        return order(market, h, 200, BID, 60_000, 1, kind == 0 ? MARKET : LIMIT, new int[]{GTC, IOC, FOK}[kind],
                executeBeforeUs);
    }

    /** A member with both markets, an ask of 9 at 60000 and a bid of 5 at 59000 on each, its reader in step. */
    private Member seeded() {
        final Member m = Member.virgin();
        m.apply(T0, genesis());
        m.apply(T0, listing());
        for (final int market : new int[]{1, LISTED}) {
            appliedOrderId(m.apply(T0, order(market, 10L * market, 100, ASK, 60_000, 9, LIMIT, GTC, 0)));
            appliedOrderId(m.apply(T0, order(market, 10L * market + 1, 101, BID, 59_000, 5, LIMIT, GTC, 0)));
        }
        assertFalse(m.flush().isEmpty());
        assertTrue("the reader is in step", m.flush().isEmpty());
        return m;
    }

    // ==================== replay and restore ====================

    private record Step(long time, byte[] frame) {
    }

    /** Listing, limits in time and late on both markets, repeats, amends, cancels, releases, a clock that falls. */
    private List<Step> stream() {
        final List<Step> s = new ArrayList<>();
        s.add(new Step(T0, genesis()));
        s.add(new Step(T0 + 1, order(1, 1, 100, ASK, 60_000, 9, LIMIT, GTC, 0)));
        s.add(new Step(T0 + 2, order(1, 2, 101, BID, 59_000, 5, LIMIT, GTC, 0)));
        s.add(new Step(T0 + 3, immediate(1, LISTED, 3, T0 + 2))); // not listed yet
        s.add(new Step(T0 + 4, prepareMarket(listing())));
        s.add(new Step(T0 + 5, listing()));
        s.add(new Step(T0 + 6, listing())); // a duplicate
        s.add(new Step(T0 + 7, order(LISTED, 4, 100, ASK, 60_000, 9, LIMIT, GTC, 0)));
        s.add(new Step(T0 + 8, order(LISTED, 5, 101, BID, 59_000, 5, LIMIT, GTC, 0)));
        long h = 100;
        for (final int market : new int[]{1, LISTED}) {
            for (int kind = 0; kind < 3; kind++) {
                final long limit = AT + h; // above every time before it
                s.add(new Step(limit, immediate(kind, market, h++, limit)));
                s.add(new Step(limit + 1, immediate(kind, market, h++, limit))); // late
                s.add(new Step(limit - 5, immediate(kind, market, h++, limit))); // late by the log time
                s.add(new Step(limit + 2, immediate(kind, market, h - 1, 0)));   // its repeat
                s.add(new Step(limit + 2, immediate(kind, market, h++, 0)));     // a fired stop
            }
        }
        final long end = AT + 1_000;
        s.add(new Step(end + 3, order(LISTED, 200, 102, BID, 59_500, 2, LIMIT, GTC, 0)));
        s.add(new Step(end + 4, order(LISTED, 201, 102, BID, 59_400, 2, LIMIT, GTC, end + 9))); // INVALID
        s.add(new Step(end + 5, releaseFrame(1, upTo(101, 0), upTo(116, 0))));
        s.add(new Step(end + 6, immediate(1, 1, 101, 0))); // RELEASED
        s.add(new Step(end + 7, immediate(2, LISTED, 300, end + 6))); // late
        s.add(new Step(end + 8, order(LISTED, 301, 103, ASK, 59_500, 1, LIMIT, IOC, end + 8)));
        return s;
    }

    /**
     * At every cut: a member that applied the whole log and one restored from an image of that cut write the same
     * journal, the same snapshot and, started as senders at the cut, the same market data, frame by frame. (A sender that
     * ran before the cut also knows the last trade from then; a restarted one does not until the next trade.)
     */
    @Test
    public void aRestoredMemberAndOneThatNeverRestartedGiveTheSameJournalSnapshotAndStream() {
        final List<Step> log = stream();
        long late = 0;
        for (int cut = 1; cut < log.size(); cut++) {
            try (Member whole = Member.virgin()) {
                for (int i = 0; i < cut; i++) {
                    whole.apply(log.get(i).time(), log.get(i).frame());
                }
                final byte[] image = whole.r.snapshot();
                try (Member restored = Member.restoredFrom(image)) {
                    restored.position = whole.position;
                    assertArrayEquals("cut " + cut + ": the image again", image, restored.r.snapshot());
                    assertFramesEqual("cut " + cut + ": the first books", replicated(whole.flush()),
                            replicated(restored.flush()));
                    int books = 0;
                    for (int i = cut; i < log.size(); i++) {
                        final String what = "cut " + cut + ", entry " + i;
                        final Step step = log.get(i);
                        assertFramesEqual(what + ": journal", whole.apply(step.time(), step.frame()),
                                restored.apply(step.time(), step.frame()));
                        final List<byte[]> sent = replicated(whole.flush());
                        books += sent.size();
                        assertFramesEqual(what + ": stream", sent, replicated(restored.flush()));
                    }
                    assertArrayEquals("cut " + cut + ": snapshot", whole.r.snapshot(), restored.r.snapshot());
                    assertTrue("cut " + cut + ": the stream said something", books > 0);
                    assertEquals("cut " + cut + ": nothing failed", 0, whole.audience.counters().flushErrors.get());
                }
                assertEquals(0, whole.r.demuxer.decodeRejectCount());
                assertEquals(2, whole.engine().getEngines().size());
                late = OrderBookProbe.tooLate(whole.engine());
            }
        }
        assertEquals("three kinds, late and late by the log time, on two markets, and the last one", 13, late);
    }

    // ==================== no trace ====================

    @Test
    public void aLateCreateLeavesNothingInTheStreamAndOneEntryInTheLedger() {
        for (final int market : new int[]{1, LISTED}) {
            for (int kind = 0; kind < 3; kind++) {
                final String what = "market " + market + ", kind " + kind;
                try (Member m = seeded()) {
                    final List<byte[]> told = m.newReader();
                    final int ledger = DurableLedgerProbe.ledgerSize(m.engine());
                    final long orderId = m.engine().getOrderIdGenerator();
                    final long tradeId = m.engine().getTradeIdGenerator();
                    final var book = m.engine().getEngines().get(market);
                    final long version = book.getBookVersion();
                    final long time = book.getBookTime();

                    final List<byte[]> f = m.apply(AT + 1, immediate(kind, market, 500, AT));
                    assertEquals(what + ": the terminal and the outcome", List.of(2, 3), templates(f));
                    assertEquals(what, TOO_LATE, outcome(f).reason());
                    assertEquals(what, market, outcome(f).marketId());
                    assertTrue(what + ": nothing to send", m.flush().isEmpty());
                    assertFramesEqual(what + ": a new reader is told the same", told, m.newReader());
                    assertEquals(what + ": the version of the book", version, book.getBookVersion());
                    assertEquals(what + ": the time of the book", time, book.getBookTime());
                    assertEquals(what, tradeId, m.engine().getTradeIdGenerator());
                    assertEquals(what, orderId + 1, m.engine().getOrderIdGenerator());
                    assertEquals(what + ": the refusal is recorded", ledger + 1,
                            DurableLedgerProbe.ledgerSize(m.engine()));

                    assertTrue(what + ": a repeat is silent", m.apply(AT + 2, immediate(kind, market, 500, 0)).isEmpty());
                    assertTrue(what, m.flush().isEmpty());
                    m.apply(AT + 3, releaseFrame(1, upTo(500, 0)));
                    assertEquals(what + ": and leaves with its release", ledger, DurableLedgerProbe.ledgerSize(m.engine()));

                    // the control: the same order without a limit is seen
                    assertEquals(FILLED, outcome(m.apply(AT + 4, immediate(kind, market, 501, 0))).status());
                    final List<byte[]> seen = m.flush();
                    assertEquals(what, List.of(LastTradeDecoder.TEMPLATE_ID, BookDeltaEncoder.TEMPLATE_ID),
                            templates(seen));
                }
            }
        }
    }

    // ==================== a market listed while running ====================

    @Test
    public void aListedMarketFollowsTheLimitFromItsFirstOrder() {
        for (int kind = 0; kind < 3; kind++) {
            try (Member m = Member.virgin()) {
                m.apply(T0, genesis());
                final byte[] early = immediate(kind, LISTED, 600, T0 - 1);
                assertEquals("before the listing the market is unknown, not the order late",
                        DurableCommandOutcome.UNKNOWN_MARKET, outcome(m.apply(T0, early)).result());
                m.apply(T0, listing());
                assertTrue("and its repeat gets that answer after the listing", m.apply(T0, early).isEmpty());

                assertEquals("late on the empty book of the new market", TOO_LATE,
                        outcome(m.apply(AT + 1, immediate(kind, LISTED, 601, AT))).reason());
                appliedOrderId(m.apply(AT + 1, order(LISTED, 602, 100, ASK, 60_000, 9, LIMIT, GTC, 0)));
                assertEquals("at the limit", FILLED,
                        outcome(m.apply(AT + 7, immediate(kind, LISTED, 603, AT + 7))).status());
                assertEquals("one microsecond above", TOO_LATE,
                        outcome(m.apply(AT + 8, immediate(kind, LISTED, 604, AT + 7))).reason());
                assertEquals("a limit on a resting order", INVALID,
                        outcome(m.apply(AT + 8, order(LISTED, 605, 100, ASK, 60_500, 1, LIMIT, GTC, AT + 99)))
                                .result());
                assertEquals(2, OrderBookProbe.tooLate(m.engine()));
            }
        }
    }

    // ==================== the limit of resting orders ====================

    /**
     * At the limit of resting orders, counted over the genesis market and the listed one: a late order leaves no place,
     * the same order in time does, and a member restored in between decides alike.
     */
    @Test
    public void aLateCreateLeavesNoPlaceAtTheLimitOfRestingOrders() {
        for (int kind = 0; kind < 3; kind++) {
            try (Member m = Member.virgin()) {
                m.apply(T0, genesis(4));
                m.apply(T0, listing());
                for (final int market : new int[]{1, LISTED}) {
                    restAndRelease(m, order(market, 10L * market, 100, ASK, 60_000, 1, LIMIT, GTC, 0), 10L * market);
                    restAndRelease(m, order(market, 10L * market + 1, 101, BID, 59_000, 5, LIMIT, GTC, 0),
                            10L * market + 1);
                }
                assertEquals(TOO_LATE, outcome(m.apply(AT + 1, immediate(kind, LISTED, 500, AT))).reason());
                m.apply(AT + 1, releaseFrame(1, upTo(500, 0)));
                try (Member restored = Member.restoredFrom(m.r.snapshot())) {
                    restored.position = m.position;
                    final byte[][] frames = {
                            order(1, 501, 102, BID, 58_500, 1, LIMIT, GTC, 0), releaseFrame(1, upTo(501, 0)),
                            immediate(kind, LISTED, 502, AT + 2), releaseFrame(1, upTo(502, 0)),
                            order(1, 503, 102, BID, 58_500, 1, LIMIT, GTC, 0)};
                    final int[] reasons = {OrderRejectReason.BOOK_FULL, -1, 0, -1, 0};
                    for (int i = 0; i < frames.length; i++) {
                        final List<byte[]> f = m.apply(AT + 2, frames[i]);
                        assertFramesEqual("kind " + kind + ", frame " + i, f, restored.apply(AT + 2, frames[i]));
                        if (reasons[i] >= 0) {
                            assertEquals("kind " + kind + ", frame " + i, reasons[i], outcome(f).reason());
                        }
                    }
                    assertArrayEquals(m.r.snapshot(), restored.r.snapshot());
                }
                assertEquals(4, m.engine().restingOrdersGauge());
                assertEquals(1, m.engine().restingLimitCount());
            }
        }
    }

    private static void restAndRelease(final Member m, final byte[] order, final long h) {
        appliedOrderId(m.apply(T0, order));
        m.apply(T0, releaseFrame(1, upTo(h, 0)));
    }

    // ==================== allocation ====================

    /** Late creates, creates in time and the publisher's view of them, on a listed market. */
    @Test
    public void theOrderPathOfAListedMarketAllocatesNothing() {
        final com.sun.management.ThreadMXBean mx =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        mx.setThreadAllocatedMemoryEnabled(true);
        final int cycles = 1_000;
        final int warmUp = 20;
        final long[] allocated = {-1, -1, -1};
        try (Member m = Member.virgin()) {
            m.apply(T0, genesis());
            m.apply(T0, listing());
            m.flush();
            long h = 1_000;
            long position = m.position;
            for (int round = 0; round < warmUp + allocated.length; round++) {
                final UnsafeBuffer[] frames = new UnsafeBuffer[cycles * 7];
                for (int i = 0; i < frames.length; h += 5) {
                    frames[i++] = new UnsafeBuffer(order(LISTED, h, 100, ASK, 60_000, 3, LIMIT, GTC, 0));
                    for (int kind = 0; kind < 3; kind++) {
                        frames[i++] = new UnsafeBuffer(immediate(kind, LISTED, h + 1 + kind, AT));
                    }
                    frames[i++] = new UnsafeBuffer(immediate(1, LISTED, h + 4, T0)); // late
                    frames[i++] = new UnsafeBuffer(immediate(1, LISTED, h + 4, T0)); // its repeat
                    frames[i++] = new UnsafeBuffer(releaseFrame(h, DurableLedgerV2Test.order(h),
                            DurableLedgerV2Test.order(h + 1), DurableLedgerV2Test.order(h + 2),
                            DurableLedgerV2Test.order(h + 3), DurableLedgerV2Test.order(h + 4)));
                }
                final var view = m.publishers.get(LISTED).view();
                final var engine = m.engine();
                final var demuxer = m.r.demuxer;
                final var ring = m.r.h.journal.ringBuffer();
                final org.agrona.concurrent.MessageHandler skip = (type, buffer, index, length) -> { };
                final long before = mx.getCurrentThreadAllocatedBytes();
                final long calibration = mx.getCurrentThreadAllocatedBytes() - before;
                final long start = mx.getCurrentThreadAllocatedBytes();
                for (final UnsafeBuffer frame : frames) {
                    engine.setCurrentLogPosition(position += 160);
                    demuxer.dispatchTrusted(frame, 0, frame.capacity(), engine.advanceLogTime(T0 + 1));
                    view.ask();
                    view.fill();
                    ring.read(skip);
                }
                final long used = mx.getCurrentThreadAllocatedBytes() - start - calibration;
                if (round >= warmUp) {
                    allocated[round - warmUp] = used;
                }
            }
            assertEquals(0, m.r.demuxer.decodeRejectCount());
            assertEquals("three trades a cycle", 1 + 3L * cycles * (warmUp + allocated.length),
                    m.engine().getTradeIdGenerator());
            assertEquals("one late order a cycle", (long) cycles * (warmUp + allocated.length),
                    OrderBookProbe.tooLate(m.engine()));
            assertEquals(0, DurableLedgerProbe.ledgerSize(m.engine()));
        }
        System.out.println("[LISTED] allocated per window " + Arrays.toString(allocated));
        assertTrue("one clean window of " + Arrays.toString(allocated), Arrays.stream(allocated).anyMatch(a -> a == 0));
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.OrderBookProbe;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import com.openexchange.cluster.auth.ClusterSessionClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static com.match.infrastructure.persistence.TifFrames.*;
import static org.junit.Assert.*;

/**
 * The time limit of an immediate order ({@code executeBeforeUs}): a MARKET, IOC or FOK create applied at a log time
 * above it is REJECTED TOO_LATE and touches no book. On the array and the direct book, every command a frame through
 * the real {@link SbeDemuxer}; assertions read the journal, the books and the replicated state. The clock tests run
 * the production service.
 */
@RunWith(Parameterized.class)
public class ImmediateOrderTimeLimitTest {

    /** Independent of the generated codec: the 8-byte header, then the field at offset 80 of the root block. */
    private static final int LIMIT_AT = 8 + 80;
    private static final long T0 = 1_700_000_000_000_000L;

    @Parameters(name = "{0}")
    public static Collection<Object[]> impls() {
        return Arrays.asList(new Object[]{"array"}, new Object[]{"direct"});
    }

    private final boolean direct;

    public ImmediateOrderTimeLimitTest(String impl) {
        this.direct = "direct".equals(impl);
    }

    /** {@code frame} with the time limit {@code executeBeforeUs}. */
    private static byte[] before(final byte[] frame, final long executeBeforeUs) {
        final byte[] copy = frame.clone();
        ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putLong(LIMIT_AT, executeBeforeUs);
        return copy;
    }

    /** The four immediate creates (h, user 200, quantity 1) that fill in full against the {@link #seeded} book. */
    private static Map<String, byte[]> immediate(final long h, final int side) {
        final double px = side == BID ? 60_000 : 59_000;
        final double budget = side == BID ? 100_000 : 0;
        final Map<String, byte[]> out = new LinkedHashMap<>();
        out.put("MARKET", market(h, 0, 200, side, 1, budget, GTC));
        out.put("MARKET IOC", market(h, 0, 200, side, 1, budget, IOC));
        out.put("IOC", limit(h, 0, 200, side, px, 1, IOC));
        out.put("FOK", limit(h, 0, 200, side, px, 1, FOK));
        return out;
    }

    private Run empty() {
        final Run r = freshWith(config(direct, 100, 16));
        r.timestamp = T0;
        return r;
    }

    /** An ask of 5 at 60000 and a bid of 5 at 59000 (users 100 and 101, h 1 and 2). */
    private Run seeded() {
        final Run r = empty();
        appliedOrderId(r.send(limit(1, 0, 100, ASK, 60_000, 5, GTC)));
        appliedOrderId(r.send(limit(2, 0, 101, BID, 59_000, 5, GTC)));
        return r;
    }

    private static List<byte[]> sendAt(final Run r, final long time, final byte[] frame) {
        r.timestamp = time;
        return r.send(frame);
    }

    /** Everything a book is: its orders, its version and its time. */
    private static String bookState(final Run r) {
        final MatchingEngine me = book(r);
        return Arrays.toString(me.getBidOrders()) + Arrays.toString(me.getAskOrders()) + me.getBookVersion() + "@"
                + me.getBookTime();
    }

    private static void assertTooLate(final String what, final Run r, final List<byte[]> f, final long orderId,
                                      final long price, final int side) {
        assertEquals(what + ": one terminal, then the outcome, no trade", List.of(2, 3), templates(f));
        final CommandOutcomeDecoder o = outcome(f);
        assertEquals(what, DurableCommandOutcome.REJECTED, o.result());
        assertEquals(what, REJECTED, o.status());
        assertEquals(what, TOO_LATE, o.reason());
        assertEquals(what, orderId, o.orderId());
        assertEquals(what, 0, o.oldCancelled());
        final TerminalDecoder t = terminalOf(f, orderId);
        assertEquals(what, REJECTED, t.statusRaw());
        assertEquals(what, TOO_LATE, t.rejectReason());
        assertEquals(what + ": the order id is used up", orderId + 1, r.engine().getOrderIdGenerator());
        assertEquals(what + ": no leg is kept", 0, r.engine().legIndex().get(orderId) > 0 ? 1 : 0);
        assertEquals(what + ": price echo", price, o.price());
        assertEquals(what, side, o.orderSide());
    }

    // ==================== the limit ====================

    @Test
    public void atTheLimitItTradesOneMicrosecondAboveItDoesNot() {
        final long limit = T0 + 10_000_000L;
        for (final int side : new int[]{BID, ASK}) {
            for (final String kind : immediate(9, side).keySet()) {
                final byte[] frame = before(immediate(9, side).get(kind), limit);
                final String what = kind + (side == BID ? " buy" : " sell");
                try (Run r = seeded()) {
                    final List<byte[]> f = sendAt(r, limit, frame);
                    assertEquals(what + " at the limit", FILLED, outcome(f).status());
                    assertEquals(what, fp(1), tradedQuantity(f));
                    assertEquals("the time compared is the journaled one", limit, outcome(f).clusterTimeUs());
                    assertEquals(0, OrderBookProbe.tooLate(r.engine()));
                }
                try (Run r = seeded()) {
                    final String book = bookState(r);
                    final long next = r.engine().getOrderIdGenerator();
                    final int ledger = DurableLedgerProbe.ledgerSize(r.engine());
                    final List<byte[]> f = sendAt(r, limit + 1, frame);
                    assertTooLate(what, r, f, next, outcome(f).price(), side);
                    assertEquals("the time compared is the journaled one", limit + 1, outcome(f).clusterTimeUs());
                    assertEquals(what + ": the book is as it was, version and time included", book, bookState(r));
                    assertEquals("recorded", ledger + 1, DurableLedgerProbe.ledgerSize(r.engine()));
                    assertEquals(1, OrderBookProbe.tooLate(r.engine()));
                    assertEquals("not an applied IOC", 0, OrderBookProbe.ioc(r.engine()));
                    assertEquals("not an applied FOK", 0, OrderBookProbe.fok(r.engine()));
                    // and the engine goes on: the next order trades with the untouched book
                    assertEquals(FILLED, outcome(r.send(limit(10, 0, 201, side, side == BID ? 60_000 : 59_000, 5, FOK)))
                            .status());
                }
            }
        }
    }

    /** 0 is no limit: a fired stop runs however late it is, and the kinds that carry no limit are as before. */
    @Test
    public void withoutALimitNothingIsLate() {
        final long late = T0 + 86_400_000_000L;
        for (final String kind : immediate(9, BID).keySet()) {
            try (Run r = seeded()) {
                assertEquals(kind, FILLED, outcome(sendAt(r, late, immediate(9, BID).get(kind))).status());
            }
        }
        try (Run r = seeded()) {
            assertEquals("GTC", NEW, outcome(sendAt(r, late, limit(9, 0, 200, BID, 58_000, 1, GTC))).status());
            assertEquals("post-only", NEW, outcome(r.send(limitMaker(10, 0, 200, BID, 58_000, 1, GTC))).status());
            final long leg = remainingLeg(r, 58_000);
            assertEquals("amend", DurableCommandOutcome.APPLIED,
                    outcome(r.send(amendRaw(9, 1, 200, leg, BID, 57_000, 1, LIMIT, GTC, fp(1)))).result());
            assertEquals("cancel", CANCELLED,
                    outcome(r.send(cancelTif(9, 2, 200, r.engine().getOrderIdGenerator() - 1, GTC))).status());
            assertEquals(0, OrderBookProbe.tooLate(r.engine()));
            assertEquals(0, OrderBookProbe.invalidExecuteBefore(r.engine()));
        }
    }

    /** Every immediate order admitted without a limit counts once; nothing else counts. */
    @Test
    public void anImmediateOrderWithoutALimitIsCountedOnce() {
        for (final String kind : immediate(9, BID).keySet()) {
            final byte[] frame = immediate(9, BID).get(kind);
            try (Run r = seeded()) {
                assertEquals("the resting GTC orders count nothing", 0, withoutLimit(r));
                r.send(before(frame, -1));
                assertEquals(kind + " INVALID", 0, withoutLimit(r));
                r.send(frame);
                assertEquals(kind, 1, withoutLimit(r));
                assertTrue(r.send(frame).isEmpty());
                assertEquals(kind + " repeated", 1, withoutLimit(r));
                r.send(before(immediate(10, BID).get(kind), T0 + 1_000_000));
                r.send(before(immediate(11, BID).get(kind), T0 - 1));
                assertEquals(kind + " with a limit, in time and late", 1, withoutLimit(r));
            }
        }
        try (Run r = freshWith(engineConfigWith(1, 2, G, 14, 3, direct, direct ? 0 : 4_096, 100, direct ? 16 : 0, 1))) {
            assertEquals(DurableCommandOutcome.UNKNOWN_MARKET, outcome(r.send(durableRaw(11, 0, CREATE, 200, 11, 0, BID,
                    fp(60_000), fp(1), 0, LIMIT, IOC, 0, 77))).result());
            r.send(limit(1, 0, 100, ASK, 60_000, 5, GTC));
            r.send(limitMaker(2, 0, 100, ASK, 60_001, 5, GTC));
            assertEquals(DurableCommandOutcome.CAPACITY, outcome(r.send(limit(9, 0, 200, BID, 60_000, 1, IOC))).result());
            assertEquals("unknown market, GTC, post-only, CAPACITY", 0, withoutLimit(r));
        }
    }

    private static long withoutLimit(final Run r) {
        return OrderBookProbe.immediateWithoutLimit(r.engine());
    }

    /** The first order resting at {@code px} on the bid side. */
    private static long remainingLeg(final Run r, final double px) {
        final long[] bids = book(r).getBidOrders();
        for (int i = 0; i < bids.length; i += 4) {
            if (bids[i + 2] == fp(px)) {
                return bids[i];
            }
        }
        throw new AssertionError("nothing rests at " + px + ": " + Arrays.toString(bids));
    }

    // ==================== the answer ====================

    /** The same MARKET order on an empty book, late and in time: the same records, byte for byte but the reason. */
    @Test
    public void theAnswerIsTheOneOfAMarketOrderWithoutLiquidity() {
        for (final int side : new int[]{BID, ASK}) {
            final byte[] frame = market(9, 0, 200, side, 1, side == BID ? 100_000 : 0, GTC);
            try (Run late = empty(); Run dry = empty()) {
                final List<byte[]> a = late.send(before(frame, T0 - 1));
                final List<byte[]> b = dry.send(frame);
                assertEquals(TOO_LATE, outcome(a).reason());
                assertEquals(NO_LIQUIDITY, outcome(b).reason());
                assertEquals(b.size(), a.size());
                for (int i = 0; i < a.size(); i++) {
                    assertEquals("record " + i + " length", b.get(i).length, a.get(i).length);
                    final List<String> diffs = new ArrayList<>();
                    for (int k = 0; k < a.get(i).length; k++) {
                        if (a.get(i)[k] != b.get(i)[k]) {
                            diffs.add(b.get(i)[k] + ">" + a.get(i)[k]);
                        }
                    }
                    assertEquals("record " + i + " differs in its reason only", List.of(NO_LIQUIDITY + ">" + TOO_LATE),
                            diffs);
                }
                assertEquals(dry.engine().getOrderIdGenerator(), late.engine().getOrderIdGenerator());
            }
        }
    }

    // ==================== the order of the checks ====================

    @Test
    public void aRepeatGetsTheFirstAnswerWheneverItComesAndWhateverLimitItCarries() {
        final long limit = T0 + 1_000;
        for (final String kind : immediate(9, BID).keySet()) {
            final byte[] frame = immediate(9, BID).get(kind);
            try (Run r = seeded()) {
                // filled in time: the late repeats change nothing
                assertEquals(FILLED, outcome(sendAt(r, limit, before(frame, limit))).status());
                assertRepeatsAreSilent(kind + " filled", r, frame, limit);
                assertEquals(0, OrderBookProbe.tooLate(r.engine()));
            }
            try (Run r = seeded()) {
                // refused late: a repeat with a limit that is not reached, or without one, does not trade either
                assertEquals(TOO_LATE, outcome(sendAt(r, limit + 1, before(frame, limit))).reason());
                assertRepeatsAreSilent(kind + " refused", r, frame, limit);
                assertEquals("counted once", 1, OrderBookProbe.tooLate(r.engine()));
                // the same after a restart from a snapshot
                try (Replica restored = Replica.restoredFrom(r.r.snapshot())) {
                    final long next = restored.h.engine.getOrderIdGenerator();
                    assertTrue(restored.apply(new Entry(before(frame, 0), r.position, limit + 9)).isEmpty());
                    assertEquals(next, restored.h.engine.getOrderIdGenerator());
                }
            }
        }
    }

    private static void assertRepeatsAreSilent(final String what, final Run r, final byte[] frame, final long limit) {
        final String book = bookState(r);
        final long next = r.engine().getOrderIdGenerator();
        for (final long repeat : new long[]{limit, 0, limit + 1_000_000, 1}) {
            final List<byte[]> f = sendAt(r, limit + 5, before(frame, repeat));
            assertTrue(what + ": a repeat with the limit " + repeat + " journals nothing", f.isEmpty());
        }
        assertEquals(what, book, bookState(r));
        assertEquals(what, next, r.engine().getOrderIdGenerator());
    }

    @Test
    public void everyOtherRefusalComesBeforeLate() {
        final long past = T0 - 1;
        try (Run r = seeded()) {
            final byte[] ioc = limit(9, 0, 200, BID, 60_000, 1, IOC);
            // invalid: another malformed field keeps its own cause
            assertEquals(INVALID, outcome(r.send(before(marketAt(9, 0, 200, BID, 0, 1, 100_000, GTC), past))).result());
            assertEquals(1, OrderBookProbe.invalidMarketPrice(r.engine()));
            // unknown market
            assertEquals(DurableCommandOutcome.UNKNOWN_MARKET, outcome(r.send(durableRaw(11, 0, CREATE, 200, 11, 0, BID,
                    fp(60_000), fp(1), 0, LIMIT, IOC, 0, 77, past))).result());
            // conflict: the id is stored with another payload
            r.send(ioc);
            assertEquals(DurableCommandOutcome.CONFLICT,
                    outcome(r.send(before(limit(9, 0, 200, BID, 60_001, 1, IOC), past))).result());
            // released
            r.send(releaseFrame(1, upTo(9, 0)));
            assertEquals(RELEASED, outcome(r.send(before(ioc, past))).result());
            assertEquals("none of them was late", 0, OrderBookProbe.tooLate(r.engine()));
        }
    }

    /** CAPACITY is not recorded: the create is judged again, by the time of the attempt that gets a slot. */
    @Test
    public void aCreateThatWaitedForCapacityIsJudgedWhenItIsAdmitted() {
        final long limit = T0 + 1_000;
        for (final boolean inTime : new boolean[]{true, false}) {
            try (Run r = freshWith(engineConfigWith(1, 2, G, 14, 2, direct, direct ? 0 : 4_096, 100, direct ? 16 : 0, 1))) {
                r.timestamp = T0;
                appliedOrderId(r.send(limit(1, 0, 100, ASK, 60_000, 5, GTC)));
                appliedOrderId(r.send(limit(2, 0, 101, BID, 59_000, 5, GTC)));
                final byte[] frame = before(limit(9, 0, 200, BID, 60_000, 1, IOC), limit);
                assertEquals(DurableCommandOutcome.CAPACITY, outcome(r.send(frame)).result());
                assertEquals("late, and still CAPACITY first", DurableCommandOutcome.CAPACITY,
                        outcome(r.r.apply(new Entry(frame, r.position, inTime ? limit : limit + 1))).result());
                r.position += 128;
                assertEquals(0, OrderBookProbe.tooLate(r.engine()));
                r.send(releaseFrame(1, upTo(2, 0)));
                final CommandOutcomeDecoder o = outcome(sendAt(r, inTime ? limit : limit + 1, frame));
                assertEquals(inTime ? FILLED : REJECTED, o.status());
                assertEquals(inTime ? NONE : TOO_LATE, o.reason());
            }
        }
    }

    // ==================== malformed ====================

    @Test
    public void aNegativeLimitOrOneOnAnotherCommandIsInvalid() {
        final long future = T0 + 1_000_000_000L;
        try (Run r = seeded()) {
            final long leg = r.engine().getOrderIdGenerator() - 1; // the bid of h 2
            final Map<String, byte[]> bad = new LinkedHashMap<>();
            for (final Map.Entry<String, byte[]> e : immediate(9, BID).entrySet()) {
                bad.put(e.getKey() + " -1", before(e.getValue(), -1));
                bad.put(e.getKey() + " min", before(e.getValue(), Long.MIN_VALUE));
            }
            for (final long v : new long[]{future, 1, -1}) {
                bad.put("GTC " + v, before(limit(9, 0, 200, BID, 58_000, 1, GTC), v));
                bad.put("post-only " + v, before(limitMaker(9, 0, 200, BID, 58_000, 1, GTC), v));
                bad.put("cancel " + v, before(cancelTif(2, 1, 101, leg, GTC), v));
                bad.put("amend " + v, before(amendRaw(2, 1, 101, leg, BID, 58_500, 5, LIMIT, GTC, fp(5)), v));
            }
            final String book = bookState(r);
            final long next = r.engine().getOrderIdGenerator();
            final int ledger = DurableLedgerProbe.ledgerSize(r.engine());
            long counted = 0;
            for (final Map.Entry<String, byte[]> e : bad.entrySet()) {
                final List<byte[]> f = r.send(e.getValue());
                assertEquals(e.getKey() + ": only the outcome", List.of(3), templates(f));
                assertEquals(e.getKey(), INVALID, outcome(f).result());
                assertEquals(e.getKey(), ++counted, OrderBookProbe.invalidExecuteBefore(r.engine()));
            }
            assertEquals(book, bookState(r));
            assertEquals(next, r.engine().getOrderIdGenerator());
            assertEquals("nothing recorded", ledger, DurableLedgerProbe.ledgerSize(r.engine()));
            assertEquals("a malformed frame is journaled, not dropped", 0, r.r.demuxer.decodeRejectCount());
            assertEquals("the same ids are free: the well-formed command applies", FILLED,
                    outcome(r.send(immediate(9, BID).get("IOC"))).status());
        }
    }

    // ==================== not in the replicated state ====================

    /** Two members' logs that differ in the limits only (same decisions) leave the same journal and snapshot bytes. */
    @Test
    public void theLimitReachesNeitherTheJournalNorTheSnapshot() {
        try (Run a = seeded(); Run b = seeded()) {
            final long[][] limits = {{T0 + 1_000, T0 + 2_000}, {T0 + 1_000, 0}, {T0 - 1, T0 - 77}};
            long h = 9;
            for (final long[] pair : limits) {
                for (final String kind : immediate(h, BID).keySet()) {
                    final byte[] frame = immediate(h++, BID).get(kind);
                    assertFramesEqual(kind + " " + Arrays.toString(pair), sendAt(a, T0 + 10, before(frame, pair[0])),
                            sendAt(b, T0 + 10, before(frame, pair[1])));
                }
            }
            assertEquals("the last four were late", 4, OrderBookProbe.tooLate(a.engine()));
            assertArrayEquals("snapshot bytes", a.r.snapshot(), b.r.snapshot());
        }
    }

    // ==================== the wire ====================

    @Test
    public void aFrameThatCannotCarryTheFieldIsRefusedWhole() {
        final byte[] frame = before(limit(9, 0, 200, BID, 60_000, 1, IOC), T0 - 1);
        final byte[] shorter = Arrays.copyOf(frame, LIMIT_AT); // the block without the field
        ByteBuffer.wrap(shorter).order(ByteOrder.LITTLE_ENDIAN).putShort(0, (short) 80);
        try (Run r = seeded()) {
            assertTrue(r.send(shorter).isEmpty());
            assertEquals("a block without the field at version 14", 1, r.r.demuxer.frameShapeRejectCount());
            assertTrue(r.send(withHeaderVersion(shorter, 13)).isEmpty());
            assertTrue(r.send(withHeaderVersion(frame, 13)).isEmpty());
            assertEquals("an older header version", 2, r.r.demuxer.schemaRejectCount());
            assertEquals(0, OrderBookProbe.tooLate(r.engine()));
            assertEquals(0, OrderBookProbe.invalidExecuteBefore(r.engine()));
            assertEquals("above the ceiling: INVALID, the limit is not judged", INVALID,
                    outcome(r.send(withHeaderVersion(frame, 15))).result());
            assertEquals(0, OrderBookProbe.tooLate(r.engine()));
        }
    }

    // ==================== the clock (production service) ====================

    /** A leader whose clock is behind the log: the monotone log time decides, the one in the journal record. */
    @Test
    public void theLogTimeDecidesNotTheEntryTimestamp() throws Exception {
        final int port = com.match.TestPorts.port();
        try (MatchLogTimeMonotoneTest.Member m = new MatchLogTimeMonotoneTest.Member(true)) {
            m.svc.service.nodeEndpointPort(port);
            m.start();
            m.term(1, T0);
            m.apply(ClusterSessionClass.ADMIN, T0 + 100, config(direct, 100, 16));
            m.apply(ClusterSessionClass.FORWARDER, T0 + 500, limit(1, 0, 100, ASK, 60_000, 5, GTC));
            m.term(2, T0 + 300); // the new leader is 200 us behind
            m.frames.clear();
            m.apply(ClusterSessionClass.FORWARDER, T0 + 400, before(limit(9, 0, 200, BID, 60_000, 1, IOC), T0 + 499));
            assertEquals("stamped in time, applied late", TOO_LATE, outcome(m.frames).reason());
            assertEquals(T0 + 500, outcome(m.frames).clusterTimeUs());
            assertEquals(T0 + 500, terminal(of(m.frames, 2).get(0)).clusterTimeUs());
            m.frames.clear();
            m.apply(ClusterSessionClass.FORWARDER, T0 + 400, before(limit(10, 0, 200, BID, 60_000, 1, IOC), T0 + 500));
            assertEquals(FILLED, outcome(m.frames).status());
            assertEquals(T0 + 500, outcome(m.frames).clusterTimeUs());
            m.apply(ClusterSessionClass.FORWARDER, T0 + 600, limit(12, 0, 200, BID, 60_000, 1, IOC)); // no limit
            m.apply(ClusterSessionClass.FORWARDER, T0 + 600, before(limit(11, 0, 200, BID, 60_000, 1, GTC), T0 + 900));

            final String metrics;
            try (java.io.InputStream in = java.net.URI.create("http://127.0.0.1:" + port + "/metrics").toURL()
                    .openStream()) {
                metrics = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            assertTrue(metrics, metrics.contains("\nmatch_too_late_total 1\n"));
            assertTrue(metrics, metrics.contains("\nmatch_immediate_without_limit_total 1\n"));
            assertTrue(metrics, metrics.contains("\nmatch_durable_invalid_execute_before_total 1\n"));
        }
    }
}

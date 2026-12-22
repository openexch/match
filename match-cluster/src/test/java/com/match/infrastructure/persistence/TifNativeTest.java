// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.OrderBookProbe;
import com.match.domain.FixedPoint;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.domain.commands.DurableOrderIntent;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static com.match.infrastructure.persistence.TifFrames.*;
import static org.junit.Assert.*;

/**
 * Native IOC and FOK on behaviour-2 LIMIT creates and
 * the bounded market buy, on the array and the direct book. Every command is a v12 frame through
 * the real {@link SbeDemuxer}; assertions read the journal, the books and the engine state.
 */
@RunWith(Parameterized.class)
public class TifNativeTest {

    @Parameters(name = "{0}")
    public static Collection<Object[]> impls() {
        return Arrays.asList(new Object[]{"array"}, new Object[]{"direct"});
    }

    private final boolean direct;

    public TifNativeTest(String impl) {
        this.direct = "direct".equals(impl);
    }

    private Run fresh(int cap) {
        return freshWith(TifFrames.config(direct, cap, 8));
    }

    private static long rest(Run r, long h, long user, int side, double price, double qty) {
        return appliedOrderId(r.send(limit(h, 0, user, side, price, qty, GTC)));
    }

    // ==================== IOC ====================

    @Test
    public void iocPartialCancelsRemainderWithoutResting() {
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            rest(r, 2, 101, ASK, 60_001, 1);
            final MatchingEngine me = book(r);
            final long bidVersion = me.getBidVersion();
            final List<byte[]> f = r.send(limit(3, 0, 200, BID, 60_001, 3, IOC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals("outcome status CANCELLED", CANCELLED, o.status());
            assertEquals("outcome reason IOC_REMAINDER", IOC_REMAINDER, o.reason());
            assertEquals(DurableCommandOutcome.APPLIED, o.result());
            final long taker = o.orderId();
            assertEquals("two trades", 2, of(f, 1).size());
            assertEquals("filled 2", fp(2), tradedQuantity(f));
            final TerminalDecoder t = terminalOf(f, taker);
            assertEquals(CANCELLED, t.statusRaw());
            assertEquals(IOC_REMAINDER, t.rejectReason());
            assertEquals("no resting bid", 0, me.getBidOrders().length);
            assertEquals("the taker side was never touched", bidVersion, me.getBidVersion());
            assertFalse("no omsMap key for the taker", r.engine().getOrderIdToOmsOrderId().containsKey(taker));
            assertEquals(1L, OrderBookProbe.ioc(r.engine()));
            assertEquals(1L, OrderBookProbe.iocRemainder(r.engine()));
        }
    }

    @Test
    public void iocNoMatchIsCancelledNotRejected() {
        try (Run r = fresh(100)) {
            final List<byte[]> f = r.send(limit(3, 0, 200, BID, 60_001, 3, IOC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(DurableCommandOutcome.APPLIED, o.result());
            assertEquals("CANCELLED, never REJECTED", CANCELLED, o.status());
            assertEquals(IOC_REMAINDER, o.reason());
            assertEquals("no trade", 0, of(f, 1).size());
            final TerminalDecoder t = terminalOf(f, o.orderId());
            assertEquals(CANCELLED, t.statusRaw());
            assertEquals(IOC_REMAINDER, t.rejectReason());
            assertEquals("nothing rests", 0, book(r).getBidOrders().length);
        }
    }

    @Test
    public void iocFullFillIsFilled() {
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 2);
            final List<byte[]> f = r.send(limit(3, 0, 200, BID, 60_000, 2, IOC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(FILLED, o.status());
            assertEquals(NONE, o.reason());
            assertEquals(FILLED, terminalOf(f, o.orderId()).statusRaw());
            assertEquals(0, book(r).getBidOrders().length);
            assertEquals(0, book(r).getAskOrders().length);
        }
    }

    // ==================== FOK ====================

    @Test
    public void fokInfeasibleByQuantityLeavesBookUntouched() {
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            rest(r, 2, 101, ASK, 60_001, 1);
            final MatchingEngine me = book(r);
            final long[] bids = me.getBidOrders(), asks = me.getAskOrders();
            final long bv = me.getBidVersion(), av = me.getAskVersion();
            final List<byte[]> f = r.send(limit(3, 0, 200, BID, 60_001, 3, FOK));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals("no trade", 0, of(f, 1).size());
            assertEquals(CANCELLED, o.status());
            assertEquals(FOK_UNFILLABLE, o.reason());
            assertEquals(List.of(2, 3), templates(f));
            assertEquals(FOK_UNFILLABLE, terminalOf(f, o.orderId()).rejectReason());
            assertArrayEquals("bid book unchanged", bids, me.getBidOrders());
            assertArrayEquals("ask book unchanged", asks, me.getAskOrders());
            assertEquals("bid version unchanged", bv, me.getBidVersion());
            assertEquals("ask version unchanged", av, me.getAskVersion());
            assertFalse(r.engine().getOrderIdToOmsOrderId().containsKey(o.orderId()));
            assertEquals(1L, OrderBookProbe.fokUnfillable(r.engine()));
        }
    }

    @Test
    public void fokInfeasibleByMatchCapLeavesNoPartial() {
        try (Run r = fresh(3)) {
            for (int j = 0; j < 4; j++) {
                rest(r, 1 + j, 100 + j, ASK, 60_000, 1);
            }
            final long[] asks = book(r).getAskOrders();
            final List<byte[]> f = r.send(limit(9, 0, 200, BID, 60_000, 4, FOK));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals("no partial: no trade", 0, of(f, 1).size());
            assertEquals(CANCELLED, o.status());
            assertEquals("infeasible within the cap", FOK_UNFILLABLE, o.reason());
            assertArrayEquals(asks, book(r).getAskOrders());
        }
    }

    @Test
    public void fokFeasibleFillsExactly() {
        // Exactly cap makers, depth beyond the limit price.
        try (Run r = fresh(3)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            rest(r, 2, 101, ASK, 60_001, 1);
            rest(r, 3, 102, ASK, 60_002, 1);
            rest(r, 4, 103, ASK, 60_005, 5);
            final List<byte[]> f = r.send(limit(9, 0, 200, BID, 60_002, 3, FOK));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(FILLED, o.status());
            assertEquals(3, of(f, 1).size());
            assertEquals(fp(3), tradedQuantity(f));
            assertEquals(FILLED, terminalOf(f, o.orderId()).statusRaw());
            assertEquals("only the out-of-limit level remains", 4, book(r).getAskOrders().length);
        }
        // Liquidity beyond the limit price does not count (RED: the base trades what crosses and rests).
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            rest(r, 2, 101, ASK, 60_010, 5);
            final long[] asks = book(r).getAskOrders();
            final List<byte[]> f = r.send(limit(9, 0, 200, BID, 60_005, 2, FOK));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(CANCELLED, o.status());
            assertEquals(FOK_UNFILLABLE, o.reason());
            assertEquals(0, of(f, 1).size());
            assertArrayEquals(asks, book(r).getAskOrders());
            assertEquals(0, book(r).getBidOrders().length);
        }
    }

    /** A full direct level is walked to its last order; the array book gives the same journal. */
    @Test
    public void fokNeedsLastOrderOfFullDirectLevel() {
        final List<byte[]> fok;
        final List<byte[]> arrayFok;
        try (Run d = freshWith(TifFrames.config(true, 10, 4));
             Run a = freshWith(TifFrames.config(false, 10, 0))) {
            for (int j = 0; j < 4; j++) {
                rest(d, 1 + j, 100 + j, ASK, 60_000, 1);
                rest(a, 1 + j, 100 + j, ASK, 60_000, 1);
            }
            assertEquals("the direct level is full: no slot left", 0,
                    OrderBookProbe.TIF_APIS ? OrderBookProbe.directFreeSlots(book(d), true, fp(60_000)) : 0);
            assertTrue("pre-walk: the 4th order of a full level counts",
                    OrderBookProbe.canFillCompletely(book(d), true, fp(60_000), fp(4)));
            assertFalse("pre-walk: 5 is not there", OrderBookProbe.canFillCompletely(book(d), true, fp(60_000), fp(5)));
            fok = d.send(limit(9, 0, 200, BID, 60_000, 4, FOK));
            arrayFok = a.send(limit(9, 0, 200, BID, 60_000, 4, FOK));
        }
        final CommandOutcomeDecoder o = outcome(fok);
        assertEquals(FILLED, o.status());
        assertEquals("four trades", 4, of(fok, 1).size());
        assertFramesEqual("direct full level == array", arrayFok, fok);
    }

    /** Head tombstones on direct; the pre-walk frees nothing and moves no head. */
    @Test
    public void fokPreWalkIsReadOnlyOnDirectTombstones() {
        if (!direct) {
            return;
        }
        final List<byte[]> followA = new java.util.ArrayList<>();
        final List<byte[]> followB = new java.util.ArrayList<>();
        try (Run a = freshWith(TifFrames.config(true, 100, 8));
             Run b = freshWith(TifFrames.config(true, 100, 8))) {
            for (Run r : new Run[]{a, b}) {
                final long o1 = rest(r, 1, 100, ASK, 60_000, 1);
                final long o2 = rest(r, 2, 101, ASK, 60_000, 1);
                rest(r, 3, 102, ASK, 60_000, 1);
                rest(r, 4, 103, ASK, 60_000, 1);
                appliedOrderId(r.send(cancel(1, 1, 100, o1)));
                appliedOrderId(r.send(cancel(2, 1, 101, o2)));
            }
            final MatchingEngine me = book(a);
            final int free = OrderBookProbe.directFreeSlots(me, true, fp(60_000));
            final int head = OrderBookProbe.directHeadSlot(me, true, fp(60_000));
            if (OrderBookProbe.TIF_APIS) { // the precondition reads TIF test access (the base copy returns sentinels)
                assertArrayEquals("two head tombstones", new int[]{2, 0}, OrderBookProbe.directTombstones(me, true, fp(60_000)));
            }
            final long[] asks = me.getAskOrders();
            final long av = me.getAskVersion();
            // A: the infeasible FOK. B (the twin that never saw it): an IOC at a non-crossing price,
            // the same journal shape (one orderId, terminal CANCELLED + record 3).
            final List<byte[]> fa = a.send(limit(9, 0, 200, BID, 60_000, 5, FOK));
            b.send(limit(9, 0, 200, BID, 59_000, 5, IOC));
            final CommandOutcomeDecoder o = outcome(fa);
            assertEquals(0, of(fa, 1).size());
            assertEquals(CANCELLED, o.status());
            assertEquals(FOK_UNFILLABLE, o.reason());
            assertEquals("free-slot stack unchanged", free, OrderBookProbe.directFreeSlots(me, true, fp(60_000)));
            assertEquals("head slot unchanged", head, OrderBookProbe.directHeadSlot(me, true, fp(60_000)));
            assertArrayEquals("head tombstones still there", new int[]{2, 0},
                    OrderBookProbe.directTombstones(me, true, fp(60_000)));
            assertArrayEquals(asks, me.getAskOrders());
            assertEquals(av, me.getAskVersion());
            // Follow-ups: refill the level to full (compaction), then sweep it.
            for (Run r : new Run[]{a, b}) {
                final List<byte[]> out = r == a ? followA : followB;
                for (int j = 0; j < 6; j++) {
                    out.addAll(r.send(limit(20 + j, 0, 300 + j, ASK, 60_000, 1, GTC)));
                }
                out.addAll(r.send(limit(30, 0, 400, BID, 60_000, 9, GTC)));
                out.addAll(r.send(limit(31, 0, 401, BID, 60_000, 1, FOK)));
            }
        }
        assertFramesEqual("follow-ups after the FOK == the twin", followB, followA);
    }

    // ==================== market buy bound ====================

    @Test
    public void marketBuyBoundedByQuantity() {
        try (Run r = fresh(100)) {
            for (int j = 0; j < 4; j++) {
                rest(r, 1 + j, 100 + j, ASK, 60_000 + j, 1);
            }
            // budget twice what 2 cost, ask depth 4 >= 2 x 2
            final List<byte[]> f = r.send(market(9, 0, 200, BID, 2, 2 * (60_000 + 60_001), GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals("bought exactly the quantity", fp(2), tradedQuantity(f));
            assertEquals(FILLED, o.status());
            assertEquals(FILLED, terminalOf(f, o.orderId()).statusRaw());
            assertEquals(2, book(r).getAskOrders().length / 4);
        }
    }

    @Test
    public void marketBuyBoundFilledAtExactlyCapIsFilled() {
        try (Run r = fresh(3)) {
            for (int j = 0; j < 5; j++) {
                rest(r, 1 + j, 100 + j, ASK, 60_000 + j, 1);
            }
            final List<byte[]> f = r.send(market(9, 0, 200, BID, 3, 1_000_000, GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals("three trades", 3, of(f, 1).size());
            assertEquals(FILLED, o.status());
            assertEquals("cap flag clear: reason NONE", NONE, o.reason());
            assertEquals(NONE, terminalOf(f, o.orderId()).rejectReason());
        }
    }

    @Test
    public void marketBuyBudgetFirstIsCancelled() {
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 2);
            final List<byte[]> f = r.send(market(9, 0, 200, BID, 2, 60_000, GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals("budget for half", fp(1), tradedQuantity(f));
            assertEquals(CANCELLED, o.status());
            assertEquals(BUDGET_EXHAUSTED, o.reason());
            assertEquals(BUDGET_EXHAUSTED, terminalOf(f, o.orderId()).rejectReason());
            assertEquals(1L, OrderBookProbe.marketBudgetExhausted(r.engine()));
        }
    }

    @Test
    public void marketBookExhaustedIsCancelled() {
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            final List<byte[]> f = r.send(market(9, 0, 200, BID, 3, 1_000_000, GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(fp(1), tradedQuantity(f));
            assertEquals("thin book buy: CANCELLED", CANCELLED, o.status());
            assertEquals(IOC_REMAINDER, o.reason());
        }
        try (Run r = fresh(100)) {
            rest(r, 1, 100, BID, 60_000, 1);
            final List<byte[]> f = r.send(market(9, 0, 200, ASK, 3, 0, GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(fp(1), tradedQuantity(f));
            assertEquals("thin book sell: CANCELLED", CANCELLED, o.status());
            assertEquals(IOC_REMAINDER, o.reason());
        }
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            // 0.0001 cannot pay one unit (1e-8) at 60000.
            final List<byte[]> f = r.send(market(9, 0, 200, BID, 1, 0.0001, GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(0, of(f, 1).size());
            assertEquals(DurableCommandOutcome.REJECTED, o.result());
            assertEquals(REJECTED, o.status());
            assertEquals("asks exist: the budget, not the book", BUDGET_EXHAUSTED, o.reason());
            assertEquals(BUDGET_EXHAUSTED, terminalOf(f, o.orderId()).rejectReason());
        }
    }

    // ==================== market worst price ====================

    /** The makers of the bound tests: asks 60000..60003 or bids 60003..60000, 1 each (best first). */
    private static Run ladder(boolean direct, int cap, int takerSide) {
        final Run r = freshWith(TifFrames.config(direct, cap, 16));
        for (int j = 0; j < 4; j++) {
            rest(r, 1 + j, 100 + j, 1 - takerSide, takerSide == BID ? 60_000 + j : 60_003 - j, 1);
        }
        return r;
    }

    /** Send a market order of 10 with a large budget; expect the first {@code levels} levels and the given end. */
    private static void bounded(Run r, int side, long worst, int levels, int status, int reason) {
        final List<byte[]> f = r.send(marketAt(9, 0, 200, side, worst, 10, side == BID ? 10_000_000 : 0, GTC));
        final CommandOutcomeDecoder o = outcome(f);
        final List<byte[]> trades = of(f, 1);
        assertEquals("trades", levels, trades.size());
        for (int i = 0; i < levels; i++) {
            assertEquals("level " + i, fp(side == BID ? 60_000 + i : 60_003 - i), trade(trades.get(i)).price());
        }
        assertEquals("status", status, o.status());
        assertEquals("reason", reason, o.reason());
        assertEquals("result", status == REJECTED ? DurableCommandOutcome.REJECTED : DurableCommandOutcome.APPLIED,
                o.result());
        assertEquals("terminal status", status, terminalOf(f, o.orderId()).statusRaw());
        assertEquals("terminal reason", reason, terminalOf(f, o.orderId()).rejectReason());
        assertEquals("the makers beyond the bound still rest", 4 - levels,
                (side == BID ? book(r).getAskOrders() : book(r).getBidOrders()).length / 4);
        assertEquals("nothing of the taker rests", 0,
                (side == BID ? book(r).getBidOrders() : book(r).getAskOrders()).length);
    }

    @Test
    public void marketOrderTakesNoLevelBeyondItsWorstPrice() {
        for (boolean direct : new boolean[]{false, true}) {
            for (int side : new int[]{BID, ASK}) {
                final int dir = side == BID ? 1 : -1;
                final long best = fp(side == BID ? 60_000 : 60_003);
                final long tick = fp(1);
                try (Run r = ladder(direct, 100, side)) {       // one raw unit better than the first level
                    bounded(r, side, best - dir, 0, REJECTED, PROTECTION_PRICE);
                }
                try (Run r = ladder(direct, 100, side)) {       // at the first level
                    bounded(r, side, best, 1, CANCELLED, PROTECTION_PRICE);
                }
                try (Run r = ladder(direct, 100, side)) {       // between the second and the third
                    bounded(r, side, best + dir * (tick + tick / 2), 2, CANCELLED, PROTECTION_PRICE);
                }
                try (Run r = ladder(direct, 100, side)) {       // at the last: the book ends, not the bound
                    bounded(r, side, best + dir * 3 * tick, 4, CANCELLED, IOC_REMAINDER);
                }
                try (Run r = ladder(direct, 2, side)) {         // the match cap fires inside the bound
                    bounded(r, side, best + dir * 2 * tick, 2, CANCELLED, MATCH_LIMIT);
                }
            }
        }
    }

    @Test
    public void marketQuantityFilledAtTheWorstPriceIsFilled() {
        for (boolean direct : new boolean[]{false, true}) {
            for (int side : new int[]{BID, ASK}) {
                try (Run r = ladder(direct, 100, side)) {
                    final CommandOutcomeDecoder o = outcome(r.send(marketAt(9, 0, 200, side,
                            fp(side == BID ? 60_001 : 60_002), 2, side == BID ? 10_000_000 : 0, GTC)));
                    assertEquals(FILLED, o.status());
                    assertEquals(NONE, o.reason());
                }
            }
        }
    }

    /** The bound is the reason only when it ended the sweep; a budget that ends inside it keeps its own. */
    @Test
    public void marketBuyBudgetAndWorstPrice() {
        for (boolean direct : new boolean[]{false, true}) {
            try (Run r = ladder(direct, 100, BID)) {            // both: the budget pays level 1 exactly, level 2 is beyond
                final CommandOutcomeDecoder o = outcome(r.send(marketAt(9, 0, 200, BID, fp(60_000), 10, 60_000, GTC)));
                assertEquals(CANCELLED, o.status());
                assertEquals("the bound wins", PROTECTION_PRICE, o.reason());
            }
            try (Run r = ladder(direct, 100, BID)) {            // the budget ends inside level 1
                final List<byte[]> f = r.send(marketAt(9, 0, 200, BID, fp(60_000), 10, 30_000, GTC));
                assertEquals(fp(0.5), tradedQuantity(f));
                assertEquals(BUDGET_EXHAUSTED, outcome(f).reason());
            }
            try (Run r = ladder(direct, 100, BID)) {            // the budget pays nothing and nothing is inside
                final CommandOutcomeDecoder o = outcome(r.send(marketAt(9, 0, 200, BID, fp(59_999), 10, 0.0001, GTC)));
                assertEquals(REJECTED, o.status());
                assertEquals(PROTECTION_PRICE, o.reason());
            }
        }
    }

    /** There is no "any price" market order: a create without a worst price is journaled INVALID and applies nothing. */
    @Test
    public void marketWithoutAWorstPriceIsInvalid() {
        try (Run r = ladder(false, 100, BID)) {
            final int ledger = DurableLedgerProbe.ledgerSize(r.engine());
            final long next = r.engine().getOrderIdGenerator();
            long h = 9;
            for (long worst : new long[]{0, -1, Long.MIN_VALUE}) {
                for (int side : new int[]{BID, ASK}) {
                    final long before = OrderBookProbe.invalidMarketPrice(r.engine());
                    final List<byte[]> f = r.send(marketAt(h++, 0, 200, side, worst, 1, side == BID ? 100_000 : 0, GTC));
                    final CommandOutcomeDecoder o = outcome(f);
                    assertEquals("only the outcome", 1, f.size());
                    assertEquals(DurableCommandOutcome.INVALID, o.result());
                    assertEquals(worst, o.price());
                    assertEquals(ledger, DurableLedgerProbe.ledgerSize(r.engine()));
                    assertEquals(next, r.engine().getOrderIdGenerator());
                    assertEquals(before + 1, OrderBookProbe.invalidMarketPrice(r.engine()));
                }
            }
            assertEquals(4, book(r).getAskOrders().length / 4);
        }
    }

    @Test
    public void marketZeroQuantityRejected() {
        try (Run r = fresh(100)) {
            rest(r, 1, 100, ASK, 60_000, 1);
            final List<byte[]> f = r.send(market(9, 0, 200, BID, 0, 1_000_000, GTC));
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(0, of(f, 1).size());
            assertEquals(REJECTED, o.status());
            assertEquals(INVALID_QUANTITY, o.reason());
            assertEquals(4, book(r).getAskOrders().length);
        }
    }

    // ==================== admission ====================

    @Test
    public void unsupportedTifCombinationsAreInvalid() {
        try (Run r = fresh(100)) {
            final long leg = rest(r, 1, 100, BID, 59_000, 1);
            final long[] bids = book(r).getBidOrders();
            final byte[][] frames = {
                    limitMaker(2, 0, 100, BID, 58_000, 1, IOC),
                    limitMaker(3, 0, 100, BID, 58_000, 1, FOK),
                    market(4, 0, 100, BID, 1, 1_000_000, FOK),
                    cancelTif(1, 1, 100, leg, IOC),
                    amendRaw(1, 2, 100, leg, BID, 58_500, 1, LIMIT, FOK, fp(1)),
            };
            for (int i = 0; i < frames.length; i++) {
                final int ledger = DurableLedgerProbe.ledgerSize(r.engine());
                final long before = OrderBookProbe.invalidTif(r.engine());
                final CommandOutcomeDecoder o = outcome(r.send(frames[i]));
                assertEquals("frame " + i + ": INVALID", DurableCommandOutcome.INVALID, o.result());
                assertEquals("frame " + i + ": reason 0", 0, o.reason());
                assertEquals("frame " + i + ": not recorded", ledger, o.ledgerSize());
                assertEquals("frame " + i + ": ledger unchanged", ledger, DurableLedgerProbe.ledgerSize(r.engine()));
                assertEquals("frame " + i + ": counter", before + 1, OrderBookProbe.invalidTif(r.engine()));
            }
            assertArrayEquals("the leg is intact", bids, book(r).getBidOrders());
            // IOC on MARKET is a market order.
            rest(r, 5, 300, ASK, 60_000, 1);
            final CommandOutcomeDecoder m = outcome(r.send(market(6, 0, 200, BID, 1, 1_000_000, IOC)));
            assertEquals(DurableCommandOutcome.APPLIED, m.result());
            assertEquals(FILLED, m.status());
        }
    }

    private static long fp(double v) {
        return FixedPoint.fromDouble(v);
    }
}

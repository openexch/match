// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import com.match.domain.FixedPoint;
import org.junit.Test;

import java.util.List;

import static com.match.application.orderbook.OrderRejectReason.NONE;
import static com.match.application.orderbook.OrderRejectReason.ZERO_QUOTE;
import static org.junit.Assert.*;

public class QuoteFloorTest {
    // A price of 0.01 needs 100 base atoms to transfer one quote atom.
    private static final long P = 1_000_000L;

    private static List<MatchingEngine> engines() {
        return List.of(new ArrayMatchingEngine(P, 4 * P, P, 64, 10),
                new DirectMatchingEngine(P, 4 * P, P, 10, 8));
    }

    @Test
    public void exactBoundaryAndOverflowSafeComparison() {
        assertFalse(QuoteFloor.hasQuote(1, FixedPoint.SCALE_FACTOR - 1));
        assertTrue(QuoteFloor.hasQuote(1, FixedPoint.SCALE_FACTOR));
        assertFalse(QuoteFloor.hasQuote(3, 33_333_333));
        assertTrue(QuoteFloor.hasQuote(3, 33_333_334));
        assertTrue(QuoteFloor.hasQuote(Long.MAX_VALUE, 10));
        assertTrue(QuoteFloor.hasQuote(10, Long.MAX_VALUE));
        assertFalse(QuoteFloor.hasQuote(Long.MAX_VALUE, 0));
    }

    @Test
    public void noUntradeableRestIncludingDisplayedLegsAndSnapshotOrders() {
        for (MatchingEngine me : engines()) {
            assertEquals(ZERO_QUOTE, me.addOrderNoMatch(1, 1, false, P, 99));
            assertEquals(0, me.processLimitOrder(2, 2, true, P, 99));
            assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
            assertEquals(2, me.restoreFromSnapshot(new long[]{3, 3, P, 99}, new long[]{4, 4, P, 1}));
            assertTrue(me.isAskEmpty());
            assertTrue(me.isBidEmpty());

            // A sell can execute at a better bid than its own floor.
            assertEquals(NONE, me.addOrderNoMatch(5, 5, true, 2 * P, 50));
            assertEquals(1, me.processLimitOrder(6, 6, false, P, 50));
            assertEquals(1, FixedPoint.multiply(me.getMatchPrice(0), me.getMatchQuantity(0)));
        }
    }

    @Test
    public void firstBlockedMakerStopsEverySweepAndRemainsFillable() {
        for (MatchingEngine me : engines()) {
            for (boolean buy : new boolean[]{true, false}) {
                me.clear();
                long best = buy ? P : 2 * P;
                long limit = buy ? 2 * P : P;
                assertEquals(NONE, me.addOrderNoMatch(1, 1, !buy, best, 101));
                assertEquals(NONE, me.addOrderNoMatch(2, 1, !buy, best, 100));
                assertEquals(NONE, me.addOrderNoMatch(3, 1, !buy, limit, 100));
                // 49 would itself be free. 100 is payable but would strand one atom at the head.
                for (long qty : new long[]{49, 100}) {
                    assertFalse(me.canFillCompletely(buy, limit, qty));
                    assertEquals(0, me.processLimitOrderNoRest(4, 2, buy, limit, qty));
                    assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
                    assertEquals(0, me.processLimitOrder(5, 2, buy, limit, qty));
                    assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
                    assertEquals(0, me.processMarketOrder(6, 2, buy, buy ? Long.MAX_VALUE : 1L, qty, 100));
                    assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
                    assertEquals(qty, me.getTakerRemainingQuantity());
                    assertEquals(-1, me.restingRemaining(5, buy));
                    assertEquals(101, me.restingRemaining(1, !buy));
                }
                assertTrue(me.canFillCompletely(buy, limit, 101));
                assertEquals(1, me.processLimitOrderNoRest(7, 2, buy, limit, 101));
                assertEquals(NONE, me.getLastRestRejectReason());
                assertEquals(1, me.getMatchMakerOrderId(0));
                assertEquals(100, me.restingRemaining(2, !buy));
            }
        }
    }

    @Test
    public void partialSweepDoesNotSkipToAHigherPriceOrRestCrossed() {
        for (MatchingEngine me : engines()) {
            assertEquals(NONE, me.addOrderNoMatch(1, 1, false, P, 100));
            assertEquals(NONE, me.addOrderNoMatch(2, 1, false, P, 200));
            assertEquals(NONE, me.addOrderNoMatch(3, 1, false, 2 * P, 50));
            assertFalse(me.canFillCompletely(true, 2 * P, 150));
            assertEquals(1, me.processLimitOrder(4, 2, true, 2 * P, 150));
            assertEquals(100, me.getMatchQuantity(0));
            assertEquals(50, me.getTakerRemainingQuantity());
            assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
            assertTrue(me.isBidEmpty());
            assertEquals(200, me.restingRemaining(2, false));
            assertEquals(50, me.restingRemaining(3, false));

            // With no further crossing price the taker's own remainder must also be worth one atom.
            assertEquals(1, me.processLimitOrder(5, 2, true, P, 299));
            assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
            assertTrue(me.isBidEmpty());
        }
    }

    @Test
    public void budgetIsNeitherRoundedUpNorSpentOnABlockedPair() {
        for (MatchingEngine me : engines()) {
            assertEquals(NONE, me.addOrderNoMatch(1, 1, false, 3 * P, 200));
            // floor(1 / 0.03) = 33 base atoms. 33 * 0.03 = 0.99 quote atoms.
            assertEquals(0, me.processMarketOrder(2, 2, true, Long.MAX_VALUE, 200, 1));
            assertEquals(ZERO_QUOTE, me.getLastRestRejectReason());
            assertEquals(1, me.getTakerRemainingBudget());
            assertEquals(200, me.restingRemaining(1, false));
            assertEquals(1, me.processMarketOrder(3, 2, true, Long.MAX_VALUE, 200, 3));
            assertEquals(NONE, me.getLastRestRejectReason());
            assertEquals(100, me.getMatchQuantity(0));
            assertEquals(100, me.restingRemaining(1, false));
            assertEquals(0, me.getTakerRemainingBudget());
        }
    }
}

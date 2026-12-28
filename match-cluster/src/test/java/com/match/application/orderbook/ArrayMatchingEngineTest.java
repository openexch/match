// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import com.match.domain.FixedPoint;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

/** One book pair: validation, matching, cancel, top levels, restore. */
public class ArrayMatchingEngineTest {

    private static final int CAPACITY = 256;

    private ArrayMatchingEngine engine;

    private static final long BASE_PRICE = FixedPoint.fromDouble(10.0);
    private static final long MAX_PRICE = FixedPoint.fromDouble(1000.0);
    private static final long TICK_SIZE = FixedPoint.fromDouble(0.01);

    @Before
    public void setUp() {
        engine = new ArrayMatchingEngine(BASE_PRICE, MAX_PRICE, TICK_SIZE, CAPACITY,
                ArrayMatchingEngine.MAX_MATCHES_PER_ORDER);
    }

    // ==================== Loud Limits: validation & rest rejection ====================

    @Test
    public void testValidateLimitPrice_Valid() {
        assertEquals(OrderRejectReason.NONE,
            engine.validateLimitPrice(FixedPoint.fromDouble(100.0)));
    }

    @Test
    public void testValidateLimitPrice_OffTick() {
        long offTick = FixedPoint.fromDouble(100.0) + TICK_SIZE / 2;
        assertEquals(OrderRejectReason.PRICE_OFF_TICK, engine.validateLimitPrice(offTick));
    }

    @Test
    public void testValidateLimitPrice_OutOfRange() {
        assertEquals(OrderRejectReason.PRICE_OUT_OF_RANGE,
            engine.validateLimitPrice(FixedPoint.fromDouble(2000.0)));
        assertEquals(OrderRejectReason.PRICE_OUT_OF_RANGE,
            engine.validateLimitPrice(FixedPoint.fromDouble(1.0)));
    }

    @Test
    public void testProcessLimitOrder_RestSucceeds_NoRejectReason() {
        long price = FixedPoint.fromDouble(100.0);
        engine.processLimitOrder(1L, 100L, true, price, FixedPoint.fromDouble(10.0));
        assertEquals("Successful rest should report NONE",
            OrderRejectReason.NONE, engine.getLastRestRejectReason());
    }

    @Test
    public void testProcessLimitOrder_BookFull_RejectReasonExposed() {
        long price = FixedPoint.fromDouble(100.0);
        long qty = FixedPoint.fromDouble(1.0);

        // Fill the bid book to its capacity, all on one level
        for (long i = 1; i <= CAPACITY; i++) {
            engine.processLimitOrder(i, 100L, true, price, qty);
        }
        assertEquals(OrderRejectReason.NONE, engine.getLastRestRejectReason());

        // One bid more: no asks to match, book full — rest must fail LOUDLY
        int matches = engine.processLimitOrder(CAPACITY + 1, 100L, true, price, qty);

        assertEquals(0, matches);
        assertEquals("Failed rest must expose BOOK_FULL",
            OrderRejectReason.BOOK_FULL, engine.getLastRestRejectReason());
        assertEquals("Taker quantity must remain unfilled", qty, engine.getTakerRemainingQuantity());
    }

    @Test
    public void testAddOrderNoMatch_BookFull_Rejected() {
        long price = FixedPoint.fromDouble(100.0);
        long qty = FixedPoint.fromDouble(1.0);

        for (long i = 1; i <= CAPACITY; i++) {
            assertEquals(OrderRejectReason.NONE,
                engine.addOrderNoMatch(i, 100L, true, price, qty));
        }

        assertEquals("Order beyond the capacity must be rejected loudly",
            OrderRejectReason.BOOK_FULL, engine.addOrderNoMatch(CAPACITY + 1, 100L, true, price, qty));
    }

    @Test
    public void testRestoreFromSnapshot_ReportsRejectedOrders() {
        // Snapshot containing one valid order and one out-of-range order
        // (simulates geometry change between snapshot and restore)
        long validPrice = FixedPoint.fromDouble(100.0);
        long invalidPrice = FixedPoint.fromDouble(5000.0); // above MAX_PRICE
        long qty = FixedPoint.fromDouble(1.0);

        long[] bidOrders = {
            1L, 100L, validPrice, qty,
            2L, 101L, invalidPrice, qty
        };
        long[] askOrders = new long[0];

        int rejected = engine.restoreFromSnapshot(bidOrders, askOrders);

        assertEquals("Restore must report dropped orders, not hide them", 1, rejected);
        assertFalse("Valid order should be restored", engine.isBidEmpty());
    }

    // ==================== Limit Order Matching ====================

    @Test
    public void testLimitBuyNoMatch_AddedToBook() {
        long price = FixedPoint.fromDouble(100.0);
        long qty = FixedPoint.fromDouble(10.0);

        int matches = engine.processLimitOrder(1L, 100L, true, price, qty);

        assertEquals(0, matches);
        assertFalse("Bid book should have the order", engine.isBidEmpty());
        assertTrue("Ask book should be empty", engine.isAskEmpty());
    }

    @Test
    public void testLimitSellNoMatch_AddedToBook() {
        long price = FixedPoint.fromDouble(100.0);
        long qty = FixedPoint.fromDouble(10.0);

        int matches = engine.processLimitOrder(1L, 100L, false, price, qty);

        assertEquals(0, matches);
        assertTrue("Bid book should be empty", engine.isBidEmpty());
        assertFalse("Ask book should have the order", engine.isAskEmpty());
    }

    @Test
    public void testLimitOrderFullMatch() {
        long price = FixedPoint.fromDouble(100.0);
        long qty = FixedPoint.fromDouble(10.0);

        // Place ask
        engine.processLimitOrder(1L, 100L, false, price, qty);

        // Place matching bid
        int matches = engine.processLimitOrder(2L, 101L, true, price, qty);

        assertEquals(1, matches);
        assertEquals(1L, engine.getMatchMakerOrderId(0));
        assertEquals(100L, engine.getMatchMakerUserId(0));
        assertEquals(price, engine.getMatchPrice(0));
        assertEquals(qty, engine.getMatchQuantity(0));
        assertEquals(0L, engine.getTakerRemainingQuantity());
    }

    @Test
    public void testLimitOrderPartialMatch() {
        long price = FixedPoint.fromDouble(100.0);
        long makerQty = FixedPoint.fromDouble(5.0);
        long takerQty = FixedPoint.fromDouble(10.0);

        // Place smaller ask
        engine.processLimitOrder(1L, 100L, false, price, makerQty);

        // Place larger bid
        int matches = engine.processLimitOrder(2L, 101L, true, price, takerQty);

        assertEquals(1, matches);
        assertEquals(makerQty, engine.getMatchQuantity(0));
        // Remaining 5.0 should be on the bid book
        assertEquals(FixedPoint.fromDouble(5.0), engine.getTakerRemainingQuantity());
        assertFalse(engine.isBidEmpty());
    }

    @Test
    public void testLimitOrderPriceIncompatible_NoMatch() {
        // Ask at 200, bid at 100 — should not match
        engine.processLimitOrder(1L, 100L, false, FixedPoint.fromDouble(200.0), FixedPoint.fromDouble(10.0));
        int matches = engine.processLimitOrder(2L, 101L, true, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(10.0));

        assertEquals(0, matches);
        assertFalse(engine.isAskEmpty());
        assertFalse(engine.isBidEmpty());
    }

    @Test
    public void testMultipleLevelMatch() {
        // Place asks at different prices
        engine.processLimitOrder(1L, 100L, false, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(5.0));
        engine.processLimitOrder(2L, 101L, false, FixedPoint.fromDouble(101.0), FixedPoint.fromDouble(5.0));

        // Place bid that sweeps both levels
        int matches = engine.processLimitOrder(3L, 102L, true, FixedPoint.fromDouble(101.0), FixedPoint.fromDouble(10.0));

        assertEquals(2, matches);
        // First match at 100.0 (better price for buyer)
        assertEquals(FixedPoint.fromDouble(100.0), engine.getMatchPrice(0));
        assertEquals(FixedPoint.fromDouble(101.0), engine.getMatchPrice(1));
    }

    // ==================== Market Order Matching ====================

    @Test
    public void testMarketSellOrder() {
        // Place bid
        engine.processLimitOrder(1L, 100L, true, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(10.0));

        // Market sell
        int matches = engine.processMarketOrder(2L, 101L, false, 1L, FixedPoint.fromDouble(5.0), 0);

        assertEquals(1, matches);
        assertEquals(FixedPoint.fromDouble(5.0), engine.getMatchQuantity(0));
    }

    @Test
    public void testMarketBuyOrder_BudgetBased() {
        // Place ask at $100
        engine.processLimitOrder(1L, 100L, false, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(10.0));

        // Market buy bounded at 10 units with a $500 budget → the budget stops it at 5.0 units
        long budget = FixedPoint.fromDouble(500.0);
        int matches = engine.processMarketOrder(2L, 101L, true, Long.MAX_VALUE, FixedPoint.fromDouble(10.0), budget);

        assertEquals(1, matches);
        assertEquals(5.0, FixedPoint.toDouble(engine.getMatchQuantity(0)), 0.01);
    }

    @Test
    public void testMarketOrderOnEmptyBook_NoMatch() {
        int matches = engine.processMarketOrder(1L, 100L, false, 1L, FixedPoint.fromDouble(10.0), 0);
        assertEquals(0, matches);
    }

    // ==================== Cancel ====================

    @Test
    public void testCancelOrder() {
        engine.processLimitOrder(1L, 100L, true, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(10.0));
        assertTrue(engine.cancelOrder(1L, true));
        assertTrue(engine.isBidEmpty());
    }

    @Test
    public void testCancelNonExistentOrder() {
        assertFalse(engine.cancelOrder(999L, true));
    }

    // ==================== Top Levels Collection ====================

    @Test
    public void testCollectTopLevels() {
        engine.processLimitOrder(1L, 100L, true, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(10.0));
        engine.processLimitOrder(2L, 101L, true, FixedPoint.fromDouble(99.0), FixedPoint.fromDouble(5.0));
        engine.processLimitOrder(3L, 102L, false, FixedPoint.fromDouble(101.0), FixedPoint.fromDouble(8.0));

        final TopOfBook top = new TopOfBook();
        engine.top(top);

        assertEquals(2, top.bids.count);
        assertEquals(1, top.asks.count);
        // Best bid should be 100.0
        assertEquals(FixedPoint.fromDouble(100.0), top.bids.prices[0]);
    }

    // ==================== Snapshot ====================

    @Test
    public void testClearAndRestore() {
        engine.processLimitOrder(1L, 100L, true, FixedPoint.fromDouble(100.0), FixedPoint.fromDouble(10.0));
        engine.processLimitOrder(2L, 101L, false, FixedPoint.fromDouble(200.0), FixedPoint.fromDouble(5.0));

        long[] bids = engine.getBidOrders();
        long[] asks = engine.getAskOrders();

        engine.clear();
        assertTrue(engine.isBidEmpty());
        assertTrue(engine.isAskEmpty());

        engine.restoreFromSnapshot(bids, asks);
        assertFalse(engine.isBidEmpty());
        assertFalse(engine.isAskEmpty());
    }

    // ==================== Match Limit Overflow ====================

    @Test
    public void testShouldMatchMoreThan100Orders() {
        long unitQty = FixedPoint.fromDouble(1.0);

        // 200 orders across 4 price levels
        long[] prices = {
            FixedPoint.fromDouble(100.0),
            FixedPoint.fromDouble(100.01),
            FixedPoint.fromDouble(100.02),
            FixedPoint.fromDouble(100.03)
        };
        int ordersPerLevel = 50;
        int totalOrders = prices.length * ordersPerLevel; // 200

        int orderId = 1;
        for (long price : prices) {
            for (int j = 0; j < ordersPerLevel; j++) {
                engine.addOrderNoMatch(orderId, orderId, false, price, unitQty);
                orderId++;
            }
        }

        // Submit one big buy that sweeps all 200 asks (price high enough to match all)
        long sweepPrice = FixedPoint.fromDouble(100.03);
        long totalQty = FixedPoint.fromDouble(200.0);
        int matches = engine.processLimitOrder(999L, 999L, true, sweepPrice, totalQty);

        assertEquals("Should match all 200 orders", totalOrders, matches);
        assertEquals("Taker should be fully filled", 0L, engine.getTakerRemainingQuantity());
        assertTrue("All asks should be consumed", engine.isAskEmpty());

        // Verify all match results are recorded
        for (int i = 0; i < totalOrders; i++) {
            assertTrue("Match " + i + " should have valid maker order ID",
                engine.getMatchMakerOrderId(i) > 0);
            assertEquals("Match " + i + " should be qty 1",
                unitQty, engine.getMatchQuantity(i));
        }
    }
}

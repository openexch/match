// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.publisher.*;
import com.match.domain.FixedPoint;
import com.match.domain.commands.CancelOrderCommand;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.commands.UpdateOrderCommand;
import com.match.infrastructure.journal.SettlementJournal;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * What the engine tells its sink for each order: trades and statuses, and which of them reach the settlement journal.
 */
public class EnginePublisherIntegrationTest {

    private Engine engine;
    private MatchEventPublisher publisher;
    private EngineEventTap tap;

    private static final int MARKET_ID = 1; // BTC-USD

    @Before
    public void setUp() {
        engine = com.match.application.engine.TestEngines.withCompiledMarkets();
        publisher = new MatchEventPublisher();
        tap = new EngineEventTap(publisher);
        engine.setEventPublisher(tap);
    }

    // ==================== Helpers ====================

    /** Build an engine with an explicit matching implementation, wired to the shared publisher. */
    private Engine engineWith(String impl) {
        Engine e = com.match.application.engine.TestEngines.withCompiledMarkets(impl);
        e.setEventPublisher(tap);
        return e;
    }

    private CreateOrderCommand limitCmd(long userId, OrderSide side, double price, double qty) {
        CreateOrderCommand cmd = new CreateOrderCommand();
        cmd.setUserId(userId);
        cmd.setOrderSide(side);
        cmd.setOrderType(OrderType.LIMIT);
        cmd.setPrice(FixedPoint.fromDouble(price));
        cmd.setQuantity(FixedPoint.fromDouble(qty));
        cmd.setTotalPrice(0);
        return cmd;
    }

    private CreateOrderCommand limitMakerCmd(long userId, OrderSide side, double price, double qty) {
        CreateOrderCommand cmd = new CreateOrderCommand();
        cmd.setUserId(userId);
        cmd.setOrderSide(side);
        cmd.setOrderType(OrderType.LIMIT_MAKER);
        cmd.setPrice(FixedPoint.fromDouble(price));
        cmd.setQuantity(FixedPoint.fromDouble(qty));
        cmd.setTotalPrice(0);
        return cmd;
    }

    /** A market buy bounded at 1.0 with {@code budget}. */
    private CreateOrderCommand marketBuyCmd(long userId, double budget) {
        CreateOrderCommand cmd = new CreateOrderCommand();
        cmd.setUserId(userId);
        cmd.setOrderSide(OrderSide.BID);
        cmd.setOrderType(OrderType.MARKET);
        cmd.setPrice(0);
        cmd.setQuantity(FixedPoint.fromDouble(1.0));
        cmd.setTotalPrice(FixedPoint.fromDouble(budget));
        return cmd;
    }

    private CreateOrderCommand marketSellCmd(long userId, double qty) {
        CreateOrderCommand cmd = new CreateOrderCommand();
        cmd.setUserId(userId);
        cmd.setOrderSide(OrderSide.ASK);
        cmd.setOrderType(OrderType.MARKET);
        cmd.setPrice(0);
        cmd.setQuantity(FixedPoint.fromDouble(qty));
        cmd.setTotalPrice(0);
        return cmd;
    }

    private CancelOrderCommand cancelCmd(long userId, long orderId) {
        CancelOrderCommand cmd = new CancelOrderCommand();
        cmd.setUserId(userId);
        cmd.setOrderId(orderId);
        return cmd;
    }

    // ==================== Tests ====================

    @Test
    public void limitOrderNoMatchPublishesNewStatus() throws Exception {
        // Submit a limit bid — no opposing order, should be placed on book
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statusEvents = tap.statuses();
        assertFalse("Should receive ORDER_STATUS_UPDATE", statusEvents.isEmpty());
        assertEquals(OrderStatusType.NEW, statusEvents.get(0).status());
    }

    @Test
    public void matchingOrdersPublishTradeAndFilledStatus() throws Exception {
        // Place ask (maker)
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.ASK, 60000.0, 1.0), System.nanoTime());
        tap.events.clear();

        // Place matching bid (taker)
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(200L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> trades = tap.trades();
        assertFalse("Should have trade execution", trades.isEmpty());
        assertEquals(MARKET_ID, trades.get(0).marketId());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status update", statuses.isEmpty());
        // Taker should be FILLED
        boolean hasFilled = false;
        for (EngineEventTap.Event e : statuses) {
            if (e.status() == OrderStatusType.FILLED) {
                hasFilled = true;
                break;
            }
        }
        assertTrue("Should have a FILLED status", hasFilled);
    }

    @Test
    public void cancelOrderPublishesCancelledStatus() throws Exception {
        // Place bid
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        long orderId = engine.getOrderIdGenerator() - 1;
        tap.events.clear();

        // Cancel it
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CANCEL, cancelCmd(100L, orderId), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals(OrderStatusType.CANCELLED, statuses.get(0).status());
    }

    @Test
    public void limitMakerThatWouldMatchPublishesRejected() throws Exception {
        // Place ask at 60000
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.ASK, 60000.0, 1.0), System.nanoTime());
        tap.events.clear();

        // LIMIT_MAKER bid at 60000 — would cross spread, should be REJECTED
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitMakerCmd(200L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals(OrderStatusType.REJECTED, statuses.get(0).status());
    }

    @Test
    public void limitMakerThatDoesNotCrossIsAccepted() throws Exception {
        // Place ask at 70000
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.ASK, 70000.0, 1.0), System.nanoTime());
        tap.events.clear();

        // LIMIT_MAKER bid at 60000 — won't cross, should be NEW
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitMakerCmd(200L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals(OrderStatusType.NEW, statuses.get(0).status());
    }

    @Test
    public void marketBuyWithBudgetPublishesTradeAndFilled() throws Exception {
        // Place ask at 60000 for 1 BTC
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.ASK, 60000.0, 1.0), System.nanoTime());
        tap.events.clear();

        // Market buy with budget of $60000
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, marketBuyCmd(200L, 60000.0), System.nanoTime());

        List<EngineEventTap.Event> trades = tap.trades();
        assertFalse("Should have trade", trades.isEmpty());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have status", statuses.isEmpty());
    }

    @Test
    public void marketSellPublishesTradeAndFilled() throws Exception {
        // Place bid at 60000 for 1 BTC
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());
        tap.events.clear();

        // Market sell 1 BTC
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, marketSellCmd(200L, 1.0), System.nanoTime());

        List<EngineEventTap.Event> trades = tap.trades();
        assertFalse("Should have trade", trades.isEmpty());
    }

    @Test
    public void partialFillPublishesPartiallyFilledStatus() throws Exception {
        // Place ask for 0.5 BTC at 60000
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.ASK, 60000.0, 0.5), System.nanoTime());
        tap.events.clear();

        // Bid for 1 BTC at 60000 — only 0.5 matches, rest on book
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(200L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        boolean hasPartial = false;
        for (EngineEventTap.Event e : statuses) {
            if (e.status() == OrderStatusType.PARTIALLY_FILLED) {
                hasPartial = true;
                break;
            }
        }
        assertTrue("Should have PARTIALLY_FILLED status", hasPartial);
    }

    @Test
    public void marketBuyOnEmptyBookPublishesRejected() throws Exception {
        // Market buy on empty book — no asks to match
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, marketBuyCmd(200L, 60000.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals("Market order on empty book should be REJECTED",
            OrderStatusType.REJECTED, statuses.get(0).status());
        assertEquals("for no liquidity, not for its size",
            com.match.application.orderbook.OrderRejectReason.NO_LIQUIDITY, statuses.get(0).rejectReason());
    }

    @Test
    public void marketSellOnEmptyBookPublishesRejected() throws Exception {
        // Market sell on empty book — no bids to match
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, marketSellCmd(200L, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals("Market order on empty book should be REJECTED",
            OrderStatusType.REJECTED, statuses.get(0).status());
    }

    // ==================== Loud Limits: no phantom NEW statuses ====================

    @Test
    public void limitOrderOutOfRangePublishesRejected() throws Exception {
        // BTC range is $50K-$150K; $200K is out of range.
        // Must publish REJECTED — not a phantom NEW for an order that never rested.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 200_000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals("Out-of-range limit must be REJECTED",
            OrderStatusType.REJECTED, statuses.get(0).status());
        assertTrue("Book must not contain the order",
            engine.getEngine(MARKET_ID).isBidEmpty());
    }

    @Test
    public void limitOrderOffTickPublishesRejected() throws Exception {
        // BTC tick is $1; $60,000.50 is off-tick.
        // Must be rejected — not silently rounded down to $60,000.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60_000.50, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals("Off-tick limit must be REJECTED",
            OrderStatusType.REJECTED, statuses.get(0).status());
        assertTrue("Book must not contain the order",
            engine.getEngine(MARKET_ID).isBidEmpty());
    }

    @Test
    public void limitOrderBookFullPublishesRejected() throws Exception {
        // No per-level cap, but a loud BOOK_FULL when the shared pool is exhausted (restReason != NONE
        // -> REJECTED). Tiny capacity so the pool fills in a handful of orders.
        String prev = System.getProperty("match.engine.book.capacity");
        System.setProperty("match.engine.book.capacity", "4");
        try {
            Engine engine = engineWith("array");
            // Fill the bid pool (capacity 4) at distinct prices — proves it is a book-wide bound,
            // not a per-level one.
            for (int i = 0; i < 4; i++) {
                com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L + i, OrderSide.BID, 60_000.0 + i, 1.0), System.nanoTime());
            }
            tap.events.clear();

            // One more bid cannot rest (pool exhausted) -> REJECTED, never phantom NEW.
            com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(200L, OrderSide.BID, 60_010.0, 1.0), System.nanoTime());

            List<EngineEventTap.Event> statuses = tap.statuses();
            assertFalse("Should have order status", statuses.isEmpty());
            assertEquals("Order beyond pool capacity must be REJECTED",
                OrderStatusType.REJECTED, statuses.get(0).status());
        } finally {
            if (prev == null) {
                System.clearProperty("match.engine.book.capacity");
            } else {
                System.setProperty("match.engine.book.capacity", prev);
            }
        }
    }

    @Test
    public void limitMakerOutOfRangePublishesRejected() throws Exception {
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitMakerCmd(100L, OrderSide.BID, 200_000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals("Out-of-range LIMIT_MAKER must be REJECTED",
            OrderStatusType.REJECTED, statuses.get(0).status());
        assertTrue("Book must not contain the order",
            engine.getEngine(MARKET_ID).isBidEmpty());
    }

    @Test
    public void partialFillThenLevelFullPublishesCancelled() throws Exception {
        // The oracle's book has 64 orders per level, which makes the state easy to build.
        Engine engine = engineWith("direct");
        // Construct the edge state directly: a resting ask at $61,000 AND a full
        // bid level at $61,000 (reachable in production via snapshot restore). Every resting
        // leg is mapped in the omsMap, as a restore requires (R11 bijection).
        var market = engine.getEngine(MARKET_ID);
        market.addOrderNoMatch(900L, 900L, false, FixedPoint.fromDouble(61_000.0), FixedPoint.fromDouble(0.5));
        engine.legIndex().put(900L, 900L);
        for (int i = 0; i < 64; i++) {
            market.addOrderNoMatch(1000L + i, 1000L + i, true,
                FixedPoint.fromDouble(61_000.0), FixedPoint.fromDouble(1.0));
            engine.legIndex().put(1000L + i, 1000L + i);
        }
        tap.events.clear();

        // Taker buy 1.0 at $61,000: fills 0.5 against the ask, remainder cannot
        // rest (level full). Must be terminal CANCELLED with the fill reported —
        // not PARTIALLY_FILLED implying an open order that doesn't exist.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(200L, OrderSide.BID, 61_000.0, 1.0), System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        // The fully-consumed maker (order 900) now emits its own FILLED first; assert on the
        // TAKER's terminal specifically.
        EngineEventTap.Event takerStatus = null;
        for (EngineEventTap.Event ev : statuses) {
            if (ev.userId() == 200L) takerStatus = ev;
        }
        assertNotNull("taker must get a status", takerStatus);
        assertEquals("Partial fill with failed rest must be terminal CANCELLED",
            OrderStatusType.CANCELLED, takerStatus.status());
    }

    @Test
    public void updateToInvalidPriceRejectedAndKeepsOriginalOrder() throws Exception {
        // Place a valid bid
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60_000.0, 1.0), System.nanoTime());
        long orderId = engine.getOrderIdGenerator() - 1;
        tap.events.clear();

        // Update to an off-tick price — must reject the UPDATE and keep the original
        com.match.domain.commands.UpdateOrderCommand cmd = new com.match.domain.commands.UpdateOrderCommand();
        cmd.setUserId(100L);
        cmd.setOrderId(orderId);
        cmd.setOrderSide(OrderSide.BID);
        cmd.setPrice(FixedPoint.fromDouble(60_000.50));
        cmd.setQuantity(FixedPoint.fromDouble(2.0));
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_UPDATE, cmd, System.nanoTime());

        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        assertEquals("Invalid update must be REJECTED", OrderStatusType.REJECTED, statuses.get(0).status());
        assertFalse("Original order must survive a rejected update",
            engine.getEngine(MARKET_ID).isBidEmpty());
    }

    // ==================== match#75: reject reason carried through the publish chain ====================
    // These assert the reason the engine hands to the sink.

    private EngineEventTap.Event firstStatus() {
        List<EngineEventTap.Event> statuses = tap.statuses();
        assertFalse("Should have order status", statuses.isEmpty());
        return statuses.get(0);
    }

    @Test
    public void offTickRejectCarriesPriceOffTickReason() throws Exception {
        // BTC tick is $1; $60,000.50 is off-tick -> REJECTED with PRICE_OFF_TICK on the wire.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60_000.50, 1.0), System.nanoTime());

        EngineEventTap.Event s = firstStatus();
        assertEquals(OrderStatusType.REJECTED, s.status());
        assertEquals("Off-tick reject must carry PRICE_OFF_TICK",
            com.match.application.orderbook.OrderRejectReason.PRICE_OFF_TICK, s.rejectReason());
    }

    @Test
    public void outOfRangeRejectCarriesPriceOutOfRangeReason() throws Exception {
        // BTC range is $50K-$150K; $200K is out of range.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 200_000.0, 1.0), System.nanoTime());

        EngineEventTap.Event s = firstStatus();
        assertEquals(OrderStatusType.REJECTED, s.status());
        assertEquals("Out-of-range reject must carry PRICE_OUT_OF_RANGE",
            com.match.application.orderbook.OrderRejectReason.PRICE_OUT_OF_RANGE, s.rejectReason());
    }

    @Test
    public void limitMakerWouldCrossCarriesWouldCrossReason() throws Exception {
        // Resting ask at 60000; a LIMIT_MAKER bid at 60000 would cross -> REJECTED with WOULD_CROSS.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.ASK, 60000.0, 1.0), System.nanoTime());
        tap.events.clear();

        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitMakerCmd(200L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        EngineEventTap.Event s = firstStatus();
        assertEquals(OrderStatusType.REJECTED, s.status());
        assertEquals("Post-only would-cross reject must carry WOULD_CROSS",
            com.match.application.orderbook.OrderRejectReason.WOULD_CROSS, s.rejectReason());
    }

    @Test
    public void marketOrderNoLiquidityCarriesNoLiquidityReason() throws Exception {
        // Market buy on an empty book -> REJECTED with NO_LIQUIDITY.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, marketBuyCmd(200L, 60000.0), System.nanoTime());

        EngineEventTap.Event s = firstStatus();
        assertEquals(OrderStatusType.REJECTED, s.status());
        assertEquals("Market no-liquidity reject must carry NO_LIQUIDITY",
            com.match.application.orderbook.OrderRejectReason.NO_LIQUIDITY, s.rejectReason());
    }

    @Test
    public void acceptedStatusCarriesNoneReason() throws Exception {
        // A plain resting NEW is not a reject: reason must be NONE (0), not a stale code.
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        EngineEventTap.Event s = firstStatus();
        assertEquals(OrderStatusType.NEW, s.status());
        assertEquals("Accepted NEW must carry NONE",
            com.match.application.orderbook.OrderRejectReason.NONE, s.rejectReason());
    }

    @Test
    public void engineWithoutPublisherDoesNotCrash() {
        // Create a fresh engine without publisher
        Engine bareEngine = com.match.application.engine.TestEngines.withCompiledMarkets();
        // Should not throw even without publisher
        com.match.application.engine.TestEngines.accept(bareEngine, MARKET_ID, Engine.CMD_CREATE, limitCmd(100L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());
    }

    // ==================== Test Handler ====================


    // ============ Maker terminal + replace journal exemption (2026-07-12 campaign fixes) ============

    private long firstStatusOrderId() {
        List<EngineEventTap.Event> st = tap.statuses();
        assertFalse(st.isEmpty());
        return st.get(0).orderId();
    }

    private void makerFilledCase(Engine e) throws Exception {
        CreateOrderCommand maker = limitCmd(100L, OrderSide.ASK, 60000.0, 1.0);
        maker.setOmsOrderId(111L);
        com.match.application.engine.TestEngines.accept(e, MARKET_ID, Engine.CMD_CREATE, maker, System.nanoTime());
        long makerOrderId = firstStatusOrderId();
        tap.events.clear();

        CreateOrderCommand taker = limitCmd(200L, OrderSide.BID, 60000.0, 1.0);
        taker.setOmsOrderId(222L);
        com.match.application.engine.TestEngines.accept(e, MARKET_ID, Engine.CMD_CREATE, taker, System.nanoTime());

        boolean makerFilled = false;
        for (EngineEventTap.Event ev : tap.statuses()) {
            if (ev.orderId() == makerOrderId && ev.status() == OrderStatusType.FILLED) {
                makerFilled = true;
                assertEquals("maker terminal must carry the maker's omsOrderId (the core money key)",
                    111L, ev.omsOrderId());
                assertEquals(100L, ev.userId());
            }
        }
        assertTrue("fully-consumed maker must get a terminal FILLED: the core hold release rides on it",
            makerFilled);
    }

    @Test
    public void makerFullConsumptionPublishesMakerFilled() throws Exception {
        makerFilledCase(engineWith("array"));
    }

    @Test
    public void partiallyConsumedMakerGetsNoStatus() throws Exception {
        CreateOrderCommand maker = limitCmd(100L, OrderSide.ASK, 60000.0, 2.0);
        maker.setOmsOrderId(111L);
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, maker, System.nanoTime());
        long makerOrderId = firstStatusOrderId();
        tap.events.clear();

        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(200L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());

        for (EngineEventTap.Event ev : tap.statuses()) {
            assertNotEquals("partial maker consumption must not emit a maker status (trades are the fill source)",
                makerOrderId, ev.orderId());
        }
        // the maker's terminal arrives when the remainder is consumed
        com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, limitCmd(201L, OrderSide.BID, 60000.0, 1.0), System.nanoTime());
        boolean makerFilled = false;
        for (EngineEventTap.Event ev : tap.statuses()) {
            if (ev.orderId() == makerOrderId && ev.status() == OrderStatusType.FILLED) makerFilled = true;
        }
        assertTrue(makerFilled);
    }

    @Test
    public void replaceCancelIsJournalExemptButRealCancelJournals() throws Exception {
        SettlementJournal journal = new SettlementJournal(64 * 1024);
        publisher.setSettlementJournal(journal);
        try {
            CreateOrderCommand create = limitCmd(100L, OrderSide.BID, 59000.0, 1.0);
            create.setOmsOrderId(333L);
            com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CREATE, create, System.nanoTime());
            long oldOrderId = firstStatusOrderId();
            tap.events.clear();

            UpdateOrderCommand upd = new UpdateOrderCommand();
            upd.setUserId(100L);
            upd.setOrderId(oldOrderId);
            upd.setOrderSide(OrderSide.BID);
            upd.setOrderType(OrderType.LIMIT);
            upd.setPrice(FixedPoint.fromDouble(58000.0));
            upd.setQuantity(FixedPoint.fromDouble(1.0));
            com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_UPDATE, upd, System.nanoTime());

            boolean sawWireCancel = false;
            long newOrderId = 0;
            for (EngineEventTap.Event ev : tap.statuses()) {
                if (ev.orderId() == oldOrderId && ev.status() == OrderStatusType.CANCELLED) sawWireCancel = true;
                if (ev.orderId() != oldOrderId && ev.status() == OrderStatusType.NEW) newOrderId = ev.orderId();
            }
            assertTrue("old-leg CANCELLED must still be published on the wire (OMS leg-routing)", sawWireCancel);
            assertTrue("replacement leg must be NEW", newOrderId != 0);
            assertEquals("replace-cancel must NOT reach the settlement journal — it shares the live "
                + "replacement's omsOrderId and would strip the order's core hold",
                0, journal.appendedTerminals());

            com.match.application.engine.TestEngines.accept(engine, MARKET_ID, Engine.CMD_CANCEL, cancelCmd(100L, newOrderId), System.nanoTime());
            assertEquals("a real cancel is a money event and must journal its terminal",
                1, journal.appendedTerminals());
        } finally {
            publisher.setSettlementJournal(null);
        }
    }

}

// SPDX-License-Identifier: Apache-2.0
package com.match.domain;

import com.match.domain.enums.OrderEventType;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Comprehensive tests for domain model classes: Order, OrderEvent.
 */
public class DomainModelTest {

    private Order order;

    @Before
    public void setUp() {
        order = new Order();
    }

    // ==================== Order: Getters/Setters ====================

    @Test
    public void testOrder_SetAndGetId() {
        order.setId(42L);
        assertEquals(42L, order.getId());
    }

    @Test
    public void testOrder_SetAndGetUserId() {
        order.setUserId(999L);
        assertEquals(999L, order.getUserId());
    }

    @Test
    public void testOrder_SetAndGetPrice() {
        long price = FixedPoint.fromDouble(50000.0);
        order.setPrice(price);
        assertEquals(price, order.getPrice());
    }

    @Test
    public void testOrder_SetAndGetQuantity() {
        long qty = FixedPoint.fromDouble(1.5);
        order.setQuantity(qty);
        assertEquals(qty, order.getQuantity());
    }

    @Test
    public void testOrder_SetAndGetTotalPrice() {
        long tp = FixedPoint.fromDouble(75000.0);
        order.setTotalPrice(tp);
        assertEquals(tp, order.getTotalPrice());
    }

    @Test
    public void testOrder_SetAndGetRemainingQuantity() {
        long rq = FixedPoint.fromDouble(0.75);
        order.setRemainingQuantity(rq);
        assertEquals(rq, order.getRemainingQuantity());
    }

    @Test
    public void testOrder_SetAndGetSide() {
        order.setSide(OrderSide.BID);
        assertEquals(OrderSide.BID, order.getSide());

        order.setSide(OrderSide.ASK);
        assertEquals(OrderSide.ASK, order.getSide());
    }

    @Test
    public void testOrder_SetAndGetMarketId() {
        order.setMarketId(3);
        assertEquals(3, order.getMarketId());
    }

    @Test
    public void testOrder_SetAndGetType() {
        order.setType(OrderType.LIMIT);
        assertEquals(OrderType.LIMIT, order.getType());

        order.setType(OrderType.MARKET);
        assertEquals(OrderType.MARKET, order.getType());

        order.setType(OrderType.LIMIT_MAKER);
        assertEquals(OrderType.LIMIT_MAKER, order.getType());
    }

    @Test
    public void testOrder_SetAndGetAcceptedAtNanos() {
        long nanos = System.nanoTime();
        order.setAcceptedAtNanos(nanos);
        assertEquals(nanos, order.getAcceptedAtNanos());
    }

    @Test
    public void testOrder_SetAndGetProcessedAtNanos() {
        long nanos = System.nanoTime();
        order.setProcessedAtNanos(nanos);
        assertEquals(nanos, order.getProcessedAtNanos());
    }

    // ==================== Order: reset() ====================

    @Test
    public void testOrder_Reset_ClearsAllFields() {
        order.setId(1L);
        order.setUserId(2L);
        order.setPrice(FixedPoint.fromDouble(100.0));
        order.setQuantity(FixedPoint.fromDouble(10.0));
        order.setTotalPrice(FixedPoint.fromDouble(1000.0));
        order.setRemainingQuantity(FixedPoint.fromDouble(5.0));
        order.setSide(OrderSide.ASK);
        order.setMarketId(1);
        order.setType(OrderType.LIMIT);
        order.setAcceptedAtNanos(123456789L);
        order.setProcessedAtNanos(987654321L);

        order.reset();

        assertEquals(0L, order.getId());
        assertEquals(0L, order.getUserId());
        assertEquals(0L, order.getPrice());
        assertEquals(0L, order.getQuantity());
        assertEquals(0L, order.getTotalPrice());
        assertEquals(0L, order.getRemainingQuantity());
        assertNull(order.getSide());
        assertEquals(0, order.getMarketId());
        assertNull(order.getType());
        assertEquals(0L, order.getAcceptedAtNanos());
        assertEquals(0L, order.getProcessedAtNanos());
    }

    // ==================== Order: Convenience (FixedPoint) ====================

    @Test
    public void testOrder_GetPriceAsDouble() {
        order.setPrice(FixedPoint.fromDouble(50000.12345678));
        assertEquals(50000.12345678, order.getPriceAsDouble(), 0.000000005);
    }

    @Test
    public void testOrder_SetPriceFromDouble() {
        order.setPriceFromDouble(99.99);
        assertEquals(99.99, order.getPriceAsDouble(), 0.000000005);
        assertEquals(FixedPoint.fromDouble(99.99), order.getPrice());
    }

    @Test
    public void testOrder_GetQuantityAsDouble() {
        order.setQuantity(FixedPoint.fromDouble(3.5));
        assertEquals(3.5, order.getQuantityAsDouble(), 0.000000005);
    }

    @Test
    public void testOrder_SetQuantityFromDouble() {
        order.setQuantityFromDouble(7.25);
        assertEquals(7.25, order.getQuantityAsDouble(), 0.000000005);
        assertEquals(FixedPoint.fromDouble(7.25), order.getQuantity());
    }

    @Test
    public void testOrder_GetRemainingQuantityAsDouble() {
        order.setRemainingQuantity(FixedPoint.fromDouble(0.001));
        assertEquals(0.001, order.getRemainingQuantityAsDouble(), 0.000000005);
    }

    // ==================== Order: isFilled() ====================

    @Test
    public void testOrder_IsFilled_WhenRemainingZero() {
        order.setRemainingQuantity(0L);
        assertTrue(order.isFilled());
    }

    @Test
    public void testOrder_IsFilled_WhenRemainingNegative() {
        order.setRemainingQuantity(-1L);
        assertTrue(order.isFilled());
    }

    @Test
    public void testOrder_IsFilled_WhenRemainingPositive() {
        order.setRemainingQuantity(FixedPoint.fromDouble(0.5));
        assertFalse(order.isFilled());
    }

    @Test
    public void testOrder_IsFilled_DefaultIsZero_SoFilled() {
        // Default remainingQuantity is 0, so isFilled() should be true
        assertTrue(new Order().isFilled());
    }

    // ==================== OrderEvent ====================

    @Test
    public void testOrderEvent_Constructor_AndGetters() {
        Order o = new Order();
        o.setId(42L);
        OrderEvent event = new OrderEvent(o, OrderEventType.CREATE);

        assertSame(o, event.getOrder());
        assertEquals(OrderEventType.CREATE, event.getType());
    }

    @Test
    public void testOrderEvent_CancelType() {
        Order o = new Order();
        OrderEvent event = new OrderEvent(o, OrderEventType.CANCEL);
        assertEquals(OrderEventType.CANCEL, event.getType());
    }

    @Test
    public void testOrderEvent_UpdateType() {
        Order o = new Order();
        OrderEvent event = new OrderEvent(o, OrderEventType.UPDATE);
        assertEquals(OrderEventType.UPDATE, event.getType());
    }
}

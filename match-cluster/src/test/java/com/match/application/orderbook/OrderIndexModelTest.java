// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import org.agrona.collections.Long2LongHashMap;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The order-id index of both books against the map it replaced: which orders rest, whose they are, what is left of them. */
public class OrderIndexModelTest {

    private static final int LEVELS = 64;
    private static final int PER_LEVEL = 32;

    /** What the test needs of a book. */
    private interface Book {
        int add(long id, long user, long price, long quantity);

        boolean cancel(long id);

        /** Take {@code quantity} from the first order of the best level, or less when it has less; returns its id. */
        long takeBest(long quantity);

        long user(long id);

        long remaining(long id);

        void clear();
    }

    private static Book array(final int capacity) {
        final ArrayOrderBook b = new ArrayOrderBook(true, capacity);
        return new Book() {
            @Override public int add(long id, long user, long price, long q) { return b.addOrder(id, user, price, q); }
            @Override public boolean cancel(long id) { return b.cancelOrder(id); }
            @Override public long takeBest(long quantity) {
                final int level = b.getBestLevel();
                final long id = b.headOrderId(level);
                b.reduceHead(level, Math.min(quantity, b.headOrderQuantity(level)));
                return id;
            }
            @Override public long user(long id) { return b.restingUserId(id); }
            @Override public long remaining(long id) { return b.restingRemaining(id); }
            @Override public void clear() { b.clear(); }
        };
    }

    private static Book direct() {
        final DirectIndexOrderBook b = new DirectIndexOrderBook(1, LEVELS, 1, true, PER_LEVEL);
        return new Book() {
            @Override public int add(long id, long user, long price, long q) { return b.addOrder(id, user, price, q); }
            @Override public boolean cancel(long id) { return b.cancelOrder(id); }
            @Override public long takeBest(long quantity) {
                final long id = b.getHeadOrderId(b.getBestPriceIndex());
                b.reduceOrderQuantity(id, quantity);
                return id;
            }
            @Override public long user(long id) { return b.restingUserId(id); }
            @Override public long remaining(long id) { return b.restingRemaining(id); }
            @Override public void clear() { b.clear(); }
        };
    }

    private static void check(final Book book, final int seed) {
        final Random random = new Random(seed);
        final Long2LongHashMap left = new Long2LongHashMap(-1L); // the old map: order id -> remaining quantity
        final long[] ids = new long[200_000];
        int n = 0;
        int full = 0;
        for (int i = 0; i < 300_000; i++) {
            final int op = random.nextInt(10);
            // More adds than removals for a while, so that the book fills up; then the other way round.
            if (op < (i / 40_000 % 2 == 0 ? 7 : 3) && n < ids.length) {
                final long id = 1_000 + n;
                final long quantity = 1 + random.nextInt(5);
                if (book.add(id, id * 3, 1 + random.nextInt(LEVELS), quantity) == OrderRejectReason.NONE) {
                    left.put(id, quantity);
                } else {
                    full++;
                }
                ids[n++] = id;
            } else if (op < 8 && n > 0) {
                final long id = ids[random.nextInt(n)];
                assertEquals(left.remove(id) != -1L, book.cancel(id));
            } else if (!left.isEmpty()) {
                final long id = book.takeBest(2);
                final long remaining = left.get(id) - 2;
                if (remaining > 0) {
                    left.put(id, remaining);
                } else {
                    left.remove(id);
                }
            }
            if (i == 200_000) {
                book.clear();
                left.clear();
            }
            if (n > 0) {
                final long id = ids[Math.max(0, n - 1 - random.nextInt(3_000))];
                assertEquals(left.get(id), book.remaining(id));
                assertEquals(left.containsKey(id) ? id * 3 : -1L, book.user(id));
            }
        }
        for (int i = 0; i < n; i++) {
            assertEquals(left.get(ids[i]), book.remaining(ids[i]));
        }
        assertTrue("it was full at times", full > 0);
    }

    @Test
    public void anArrayBookKnowsItsOrders() {
        for (int seed = 1; seed <= 3; seed++) {
            check(array(1_000 * seed), seed);
        }
    }

    @Test
    public void aDirectBookKnowsItsOrders() {
        for (int seed = 1; seed <= 3; seed++) {
            check(direct(), seed);
        }
    }

    /** Everything an array book ever needs is allocated by its constructor, the first order as well as the last. */
    @Test
    public void anArrayBookAllocatesNothingForItsOrders() {
        final int capacity = 100_000;
        final var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        new ArrayOrderBook(true, 1).addOrder(1, 1, 1, 1); // the classes
        final ArrayOrderBook book = new ArrayOrderBook(true, capacity);
        final long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < capacity; i++) {
            if (book.addOrder(i, 1, 1 + i % LEVELS, 1) != OrderRejectReason.NONE) {
                throw new AssertionError("full at " + i);
            }
        }
        final long bytes = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(bytes + " bytes", bytes < 1_024);
        assertEquals(OrderRejectReason.BOOK_FULL, book.addOrder(capacity, 1, 1, 1));
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import org.junit.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The total quantity of a price level: exact while it fits a long, {@code Long.MAX_VALUE} while the resting orders
 * hold more, exact again when enough of them leave. It depends only on the resting orders, so a book rebuilt from
 * its orders reports what the original reports.
 */
public class LevelTotalQuantityTest {

    private static final long P = 1_000_000L;
    private static final long BIG = Long.MAX_VALUE - 10;
    private static final BigInteger CEILING = BigInteger.valueOf(Long.MAX_VALUE);

    /** The two books behind one shape: totals are read by price. */
    private interface Book {
        void add(long id, long price, long quantity);

        void cancel(long id);

        void reduceHead(long price, long quantity);

        long total(long price);

        long[] orders();
    }

    private static Book array() {
        final ArrayOrderBook b = new ArrayOrderBook(true, 256);
        return new Book() {
            private int node(final long price) {
                int n = b.getBestLevel();
                while (n != 0 && b.getLevelPrice(n) != price) {
                    n = b.nextLevel(b.getLevelPrice(n));
                }
                return n;
            }

            @Override public void add(final long id, final long price, final long q) {
                assertEquals(OrderRejectReason.NONE, b.addOrder(id, 1, price, q));
            }

            @Override public void cancel(final long id) { assertTrue(b.cancelOrder(id)); }

            @Override public void reduceHead(final long price, final long q) { b.reduceHead(node(price), q); }

            @Override public long total(final long price) { return b.getTotalQuantity(node(price)); }

            @Override public long[] orders() { return b.getActiveOrders(); }
        };
    }

    private static Book direct() {
        final DirectIndexOrderBook b = new DirectIndexOrderBook(P, 20 * P, P, true, 64);
        return new Book() {
            @Override public void add(final long id, final long price, final long q) {
                assertEquals(OrderRejectReason.NONE, b.addOrder(id, 1, price, q));
            }

            @Override public void cancel(final long id) { assertTrue(b.cancelOrder(id)); }

            @Override public void reduceHead(final long price, final long q) {
                b.reduceOrderQuantity(b.getHeadOrderId(b.priceIndexOf(price)), q);
            }

            @Override public long total(final long price) { return b.getTotalQuantity(b.priceIndexOf(price)); }

            @Override public long[] orders() { return b.getActiveOrders(); }
        };
    }

    @Test
    public void aLevelAboveTheLargestLongReportsTheLargestLongAndComesBackExact() {
        for (final Book b : List.of(array(), direct())) {
            b.add(1, P, BIG);
            assertEquals(BIG, b.total(P));
            b.add(2, P, 10);
            assertEquals("exactly the largest long", Long.MAX_VALUE, b.total(P));
            b.add(3, P, BIG);
            assertEquals(Long.MAX_VALUE, b.total(P));
            b.add(4, P, BIG);
            assertEquals("three times the largest long", Long.MAX_VALUE, b.total(P));
            b.cancel(4);
            assertEquals(Long.MAX_VALUE, b.total(P));
            b.reduceHead(P, BIG);
            assertEquals("order 1 filled", Long.MAX_VALUE, b.total(P));
            b.reduceHead(P, 4);
            assertEquals("6 + BIG", BIG + 6, b.total(P));
            b.cancel(3);
            assertEquals(6, b.total(P));
        }
    }

    @Test
    public void totalsFollowTheRestingOrdersOverRandomChangesAndARebuild() {
        for (long seed = 1; seed <= 40; seed++) {
            for (final boolean useArray : new boolean[] {true, false}) {
                final Book b = useArray ? array() : direct();
                final Random random = new Random(seed);
                final List<long[]> live = new ArrayList<>(); // id, price, quantity in arrival order
                for (int step = 0; step < 300; step++) {
                    final int op = random.nextInt(10);
                    if (live.isEmpty() || (op < 6 && live.size() < 60)) {
                        final long quantity = random.nextBoolean() ? BIG - random.nextInt(1_000) : 1 + random.nextInt(1_000);
                        final long[] o = {step + 1, P * (1 + random.nextInt(12)), quantity};
                        b.add(o[0], o[1], o[2]);
                        live.add(o);
                    } else if (op < 8) {
                        b.cancel(live.remove(random.nextInt(live.size()))[0]);
                    } else {
                        final long price = live.get(random.nextInt(live.size()))[1];
                        final long[] head = live.stream().filter(o -> o[1] == price).findFirst().orElseThrow();
                        final long q = random.nextBoolean() ? head[2] : 1 + (long) (random.nextDouble() * (head[2] - 1));
                        b.reduceHead(price, q);
                        head[2] -= q;
                        if (head[2] == 0) {
                            live.remove(head);
                        }
                    }
                    assertTotals("seed " + seed + " array " + useArray + " step " + step, b, live);
                }
                final Book rebuilt = useArray ? array() : direct();
                final long[] orders = b.orders();
                for (int i = 0; i < orders.length; i += 4) {
                    rebuilt.add(orders[i], orders[i + 2], orders[i + 3]);
                }
                assertTotals("seed " + seed + " array " + useArray + " rebuilt", rebuilt, live);
            }
        }
    }

    private static void assertTotals(final String what, final Book b, final List<long[]> live) {
        for (int level = 1; level <= 12; level++) {
            final long price = P * level;
            BigInteger sum = BigInteger.ZERO;
            for (final long[] o : live) {
                if (o[1] == price) {
                    sum = sum.add(BigInteger.valueOf(o[2]));
                }
            }
            assertEquals(what + " level " + level, sum.min(CEILING).longValueExact(), b.total(price));
        }
    }

    @Test
    public void thePublishedTopKeepsALevelAboveTheLargestLong() {
        for (final MatchingEngine me : List.of(new ArrayMatchingEngine(P, 4 * P, P, 64, 10),
                new DirectMatchingEngine(P, 4 * P, P, 10, 8))) {
            assertEquals(OrderRejectReason.NONE, me.addOrderNoMatch(1, 1, true, P, BIG));
            assertEquals(OrderRejectReason.NONE, me.addOrderNoMatch(2, 1, true, P, BIG));
            me.publishTopOfBook();
            me.collectTopLevels(5);
            assertEquals(1, me.getTopBidCount());
            assertEquals(Long.MAX_VALUE, me.getTopBidQuantities()[0]);
            assertEquals(2, me.getTopBidOrderCounts()[0]);
        }
    }
}

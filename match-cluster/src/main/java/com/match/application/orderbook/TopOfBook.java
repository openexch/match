// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

/** The visible part of one book: its best levels on both sides, with the versions and the time they belong to. */
public final class TopOfBook {

    /** Levels of one side. */
    public static final int LEVELS = 20;

    /** One side, the best level first. */
    public static final class Side {
        public final long[] prices = new long[LEVELS];
        public final long[] quantities = new long[LEVELS];
        public final int[] orders = new int[LEVELS];
        public int count;
        /** Raised by every change of this side of the book, visible or not. This process's own count, never sent. */
        public long version;

        void clear(final long version) {
            this.count = 0;
            this.version = version;
        }

        boolean isFull() {
            return count == LEVELS;
        }

        void add(final long price, final long quantity, final int orders) {
            this.prices[count] = price;
            this.quantities[count] = quantity;
            this.orders[count] = orders;
            count++;
        }

        private void copyOf(final Side other) {
            System.arraycopy(other.prices, 0, prices, 0, other.count);
            System.arraycopy(other.quantities, 0, quantities, 0, other.count);
            System.arraycopy(other.orders, 0, orders, 0, other.count);
            count = other.count;
            version = other.version;
        }
    }

    public final Side bids = new Side();
    public final Side asks = new Side();
    /** {@link MatchingEngine#getBookVersion} and {@link MatchingEngine#getBookTime} at the same moment. */
    public long bookVersion;
    public long bookTime;

    public void copyOf(final TopOfBook other) {
        bids.copyOf(other.bids);
        asks.copyOf(other.asks);
        bookVersion = other.bookVersion;
        bookTime = other.bookTime;
    }
}

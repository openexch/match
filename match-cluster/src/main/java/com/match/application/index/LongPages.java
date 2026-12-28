// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import java.util.Arrays;

/**
 * A {@code long[]} that grows by pages of 32 KB: its longs are never copied, only the directory (8 bytes for each page)
 * is, when it doubles. A page exists once an index of it was set.
 *
 * <p>A page is far below the 256 KB up to which ZGC calls an object small, so a collection that moves one under the service
 * thread costs that thread a copy of 32 KB, not of megabytes.</p>
 */
final class LongPages {

    static final int PAGE = 1 << 12;
    private static final int PAGE_BITS = 12;
    private static final int PAGE_MASK = PAGE - 1;

    private long[][] pages = new long[64][];

    long get(final long i) {
        return pages[(int) (i >>> PAGE_BITS)][(int) i & PAGE_MASK];
    }

    void set(final long i, final long v) {
        final int p = (int) (i >>> PAGE_BITS);
        if (p >= pages.length || pages[p] == null) {
            add(p);
        }
        pages[p][(int) i & PAGE_MASK] = v;
    }

    /** The page of index {@code i}, which must exist. */
    long[] page(final long i) {
        return pages[(int) (i >>> PAGE_BITS)];
    }

    private void add(final int p) {
        if (p >= pages.length) {
            pages = Arrays.copyOf(pages, Math.max(p + 1, 2 * pages.length));
        }
        pages[p] = new long[PAGE];
    }

    /** Allocate the pages of the indexes below {@code n}; Java zeroes them, which touches their memory. */
    void allocate(final long n) {
        for (long i = 0; i < n; i += PAGE) {
            set(i, 0);
        }
    }
}

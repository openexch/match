// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import java.util.Arrays;

/** {@link LongPages} of ints. */
final class IntPages {

    static final int PAGE = 1 << 13;
    private static final int PAGE_BITS = 13;
    private static final int PAGE_MASK = PAGE - 1;

    private int[][] pages = new int[64][];

    int get(final int i) {
        return pages[i >>> PAGE_BITS][i & PAGE_MASK];
    }

    void set(final int i, final int v) {
        final int p = i >>> PAGE_BITS;
        if (p >= pages.length || pages[p] == null) {
            add(p);
        }
        pages[p][i & PAGE_MASK] = v;
    }

    private void add(final int p) {
        if (p >= pages.length) {
            pages = Arrays.copyOf(pages, Math.max(p + 1, 2 * pages.length));
        }
        pages[p] = new int[PAGE];
    }

    /** Allocate the pages of the indexes below {@code n}; Java zeroes them, which touches their memory. */
    void allocate(final int n) {
        for (long i = 0; i < n; i += PAGE) {
            set((int) i, 0);
        }
    }
}

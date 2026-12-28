// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import org.agrona.MutableDirectBuffer;

/**
 * A set of longs as sorted, disjoint ranges that do not touch: a B+ tree. Adding a value or asking for one reads one
 * path from the root, and adding writes at most two nodes and a parent on each level, whatever the number of ranges. So
 * no caller pays for the ranges behind the one it changes, and none for growth: nodes of 1 KB come in pages of 32 KB
 * that are never copied ({@link LongPages}).
 *
 * <p>Every node but the root keeps at least {@link #LEAST} entries, which bounds the memory: {@link #heapBytes}. It does
 * not shrink. Single-threaded (service thread).</p>
 */
public final class SteadyRanges {

    /** Longs of a node: count, keys, the leaf behind it, values. In a leaf a key is where a range starts and its value where
     *  it ends; above, a value is a child and its key is the first key of that child, always. */
    private static final int NODE_BITS = 7;
    private static final int NODE = 1 << NODE_BITS;
    static final int MOST = NODE / 2 - 1;
    static final int LEAST = 24;
    private static final int KEYS = 1;
    private static final int NEXT = NODE / 2;
    private static final int VALUES = NODE / 2 + 1;
    private static final int NODES_PER_PAGE = LongPages.PAGE / NODE;
    /** 2^31 ranges need seven levels. */
    private static final int MOST_LEVELS = 8;

    private final LongPages pages = new LongPages();
    private int nodes;
    /** Unused nodes, linked through their first long; -1 ends the list. */
    private int free = -1;
    private int root;
    private int height = 1;
    private int size;
    /** The largest value in the set. */
    private long top = Long.MIN_VALUE;

    /** The way {@link #seek} went: a node and the place in it for every level, the root first. */
    private final int[] path = new int[MOST_LEVELS];
    private final int[] at = new int[MOST_LEVELS];

    /** @param ranges the ranges it holds without allocating; their memory is allocated and touched here */
    public SteadyRanges(final int ranges) {
        pages.allocate(nodesFor(ranges) << NODE_BITS);
        root = allocate();
    }

    /** The most nodes that {@code ranges} ranges take. */
    private static long nodesFor(final long ranges) {
        long level = ranges / LEAST + 1;
        long sum = level;
        while (level > 1) {
            level = level / LEAST + 1;
            sum += level;
        }
        return sum;
    }

    /** Heap bytes of its pages at {@code ranges} ranges in the worst order: about 45 for each. */
    public static long heapBytes(final long ranges) {
        return (nodesFor(ranges) + NODES_PER_PAGE - 1) / NODES_PER_PAGE * LongPages.PAGE * Long.BYTES;
    }

    /** The number of ranges. */
    public int size() {
        return size;
    }

    /** Nodes in use. */
    int nodes() {
        int unused = 0;
        for (int n = free; n >= 0; n = (int) page(n)[base(n)]) {
            unused++;
        }
        return nodes - unused;
    }

    public boolean contains(final long v) {
        if (v > top) {
            return false;
        }
        int n = root;
        for (int level = height - 1; level > 0; level--) {
            final long[] p = page(n);
            final int b = base(n);
            final int i = lastNotAbove(p, b, v);
            if (i < 0) {
                return false;
            }
            n = (int) p[b + VALUES + i];
        }
        final long[] p = page(n);
        final int b = base(n);
        final int i = lastNotAbove(p, b, v);
        return i >= 0 && p[b + VALUES + i] >= v;
    }

    /** Add a value that is not in the set. It joins the range below it, the range above it, or both. */
    public void add(final long v) {
        seek(v);
        final int leaf = height - 1;
        final long[] below = page(path[leaf]);
        final int belowEnd = base(path[leaf]) + VALUES + at[leaf];
        final boolean hasBelow = at[leaf] >= 0;
        if (hasBelow && below[belowEnd] >= v) {
            throw new IllegalStateException(v + " is in the set already");
        }
        final boolean joinsBelow = hasBelow && below[belowEnd] == v - 1;
        final boolean hasAbove = step();
        final long[] above = page(path[leaf]);
        final int aboveStart = base(path[leaf]) + KEYS + at[leaf];
        if (hasAbove && above[aboveStart] == v + 1) {
            if (joinsBelow) {
                below[belowEnd] = above[aboveStart + VALUES - KEYS];
                removeHere();
                size--;
            } else {
                above[aboveStart] = v;
                firstKeyIs(leaf, v);
            }
        } else if (joinsBelow) {
            below[belowEnd] = v;
        } else {
            insertHere(v, v);
            size++;
        }
        top = Math.max(top, v);
    }

    /** Add a range that starts above every value in the set and does not touch it: a restore. */
    public void append(final long from, final long to) {
        if (from > to || size > 0 && from <= top) {
            throw new IllegalArgumentException("[" + from + ", " + to + "] does not follow " + top);
        }
        seek(from);
        at[height - 1]++;
        insertHere(from, to);
        size++;
        top = to;
    }

    /** Write every range as two longs, ascending; returns the end. */
    public int write(final MutableDirectBuffer buffer, final int offset) {
        int n = root;
        for (int level = height - 1; level > 0; level--) {
            n = (int) page(n)[base(n) + VALUES];
        }
        int o = offset;
        while (n >= 0) {
            final long[] p = page(n);
            final int b = base(n);
            for (int i = 0; i < p[b]; i++) {
                buffer.putLong(o, p[b + KEYS + i]);
                buffer.putLong(o + Long.BYTES, p[b + VALUES + i]);
                o += 2 * Long.BYTES;
            }
            n = (int) p[b + NEXT];
        }
        return o;
    }

    // ==================== nodes ====================

    private long[] page(final int node) {
        return pages.page((long) node << NODE_BITS);
    }

    private static int base(final int node) {
        return (node & (NODES_PER_PAGE - 1)) << NODE_BITS;
    }

    /** An empty node without a leaf behind it. */
    private int allocate() {
        final int n;
        if (free >= 0) {
            n = free;
            free = (int) page(n)[base(n)];
        } else {
            n = nodes++;
        }
        pages.set((long) n << NODE_BITS, 0);
        pages.set(((long) n << NODE_BITS) + NEXT, -1);
        return n;
    }

    private void free(final int node) {
        page(node)[base(node)] = free;
        free = node;
    }

    /** The last place whose key is not above {@code v}, or -1. */
    private static int lastNotAbove(final long[] p, final int base, final long v) {
        int low = 0;
        int high = (int) p[base] - 1;
        while (low <= high) {
            final int mid = (low + high) >>> 1;
            if (p[base + KEYS + mid] <= v) {
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return high;
    }

    /** Go to the last range that starts at or below {@code v}; the place in the leaf is -1 when there is none. */
    private void seek(final long v) {
        path[0] = root;
        for (int level = 0; level < height; level++) {
            final long[] p = page(path[level]);
            final int b = base(path[level]);
            int i = lastNotAbove(p, b, v);
            if (level < height - 1) {
                i = Math.max(0, i);
                path[level + 1] = (int) p[b + VALUES + i];
            }
            at[level] = i;
        }
    }

    /** Go to the range behind; false at the end, where the place is the one behind the last. */
    private boolean step() {
        final int leaf = height - 1;
        if (++at[leaf] < count(path[leaf])) {
            return true;
        }
        int level = leaf - 1;
        while (level >= 0 && at[level] + 1 >= count(path[level])) {
            level--;
        }
        if (level < 0) {
            return false;
        }
        at[level]++;
        for (; level < leaf; level++) {
            path[level + 1] = (int) page(path[level])[base(path[level]) + VALUES + at[level]];
            at[level + 1] = 0;
        }
        return true;
    }

    private int count(final int node) {
        return (int) page(node)[base(node)];
    }

    /** The first key of the path's node on {@code level} may be another one: say so above. */
    private void firstKeyIs(final int level, final long key) {
        for (int l = level; l > 0 && at[l] == 0; l--) {
            page(path[l - 1])[base(path[l - 1]) + KEYS + at[l - 1]] = key;
        }
    }

    private static void insert(final long[] p, final int b, final int i, final long key, final long value) {
        final int behind = (int) p[b] - i;
        System.arraycopy(p, b + KEYS + i, p, b + KEYS + i + 1, behind);
        System.arraycopy(p, b + VALUES + i, p, b + VALUES + i + 1, behind);
        p[b + KEYS + i] = key;
        p[b + VALUES + i] = value;
        p[b]++;
    }

    /** Take {@code n} entries out from place {@code i}. */
    private static void remove(final long[] p, final int b, final int i, final int n) {
        final int behind = (int) p[b] - i - n;
        System.arraycopy(p, b + KEYS + i + n, p, b + KEYS + i, behind);
        System.arraycopy(p, b + VALUES + i + n, p, b + VALUES + i, behind);
        p[b] -= n;
    }

    private static void copy(final long[] from, final int fromBase, final int i, final long[] to, final int toBase,
                             final int k, final int n) {
        System.arraycopy(from, fromBase + KEYS + i, to, toBase + KEYS + k, n);
        System.arraycopy(from, fromBase + VALUES + i, to, toBase + VALUES + k, n);
    }

    /** Insert before the range the path is at. A full node gives its upper half to a new one, which its parent takes in. */
    private void insertHere(final long firstKey, final long firstValue) {
        long key = firstKey;
        long value = firstValue;
        int level = height - 1;
        int i = at[level];
        if (i == 0) {
            firstKeyIs(level, key);
        }
        while (true) {
            final int n = path[level];
            final long[] p = page(n);
            final int b = base(n);
            if (p[b] < MOST) {
                insert(p, b, i, key, value);
                return;
            }
            final int half = (MOST + 1) / 2;
            final int m = allocate();
            final long[] q = page(m);
            final int c = base(m);
            copy(p, b, half, q, c, 0, MOST - half);
            q[c] = MOST - half;
            p[b] = half;
            q[c + NEXT] = p[b + NEXT];
            p[b + NEXT] = m;
            if (i <= half) {
                insert(p, b, i, key, value);
            } else {
                insert(q, c, i - half, key, value);
            }
            key = q[c + KEYS];
            value = m;
            if (level == 0) {
                root = allocate();
                height++;
                insert(page(root), base(root), 0, p[b + KEYS], n);
                insert(page(root), base(root), 1, key, value);
                return;
            }
            level--;
            i = at[level] + 1;
        }
    }

    /** Remove the range the path is at. A node left with too few entries joins its neighbour or takes some of it. */
    private void removeHere() {
        for (int level = height - 1; ; level--) {
            final int n = path[level];
            final long[] p = page(n);
            final int b = base(n);
            remove(p, b, at[level], 1);
            if (p[b] > 0) {
                firstKeyIs(level, p[b + KEYS]);
            }
            if (level == 0) {
                while (height > 1 && count(root) == 1) {
                    final int child = (int) page(root)[base(root) + VALUES];
                    free(root);
                    root = child;
                    height--;
                }
                return;
            }
            if (p[b] >= LEAST) {
                return;
            }
            final long[] parent = page(path[level - 1]);
            final int parentBase = base(path[level - 1]);
            final int second = Math.max(1, at[level - 1]);
            final int left = (int) parent[parentBase + VALUES + second - 1];
            final int right = (int) parent[parentBase + VALUES + second];
            final long[] l = page(left);
            final int lb = base(left);
            final long[] r = page(right);
            final int rb = base(right);
            final int inLeft = (int) l[lb];
            final int inRight = (int) r[rb];
            if (inLeft + inRight > MOST) {
                final int half = (inLeft + inRight) / 2;
                if (inLeft < half) {
                    copy(r, rb, 0, l, lb, inLeft, half - inLeft);
                    remove(r, rb, 0, half - inLeft);
                } else {
                    final int moved = inLeft - half;
                    copy(r, rb, 0, r, rb, moved, inRight);
                    copy(l, lb, half, r, rb, 0, moved);
                    r[rb] += moved;
                }
                l[lb] = half;
                parent[parentBase + KEYS + second] = r[rb + KEYS];
                return;
            }
            copy(r, rb, 0, l, lb, inLeft, inRight);
            l[lb] += inRight;
            l[lb + NEXT] = r[rb + NEXT];
            free(right);
            at[level - 1] = second;
        }
    }
}

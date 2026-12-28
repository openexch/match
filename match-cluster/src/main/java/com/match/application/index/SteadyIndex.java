// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

/**
 * A hash index over the rows of a table that never rehashes as a whole. Rows are positive ints the owner hands out; the
 * owner keeps the keys and compares them. Buckets are chains through one link per row, {@code (hash, next)}.
 *
 * <p>It grows by linear hashing: it keeps two buckets per row, and an insert that leaves fewer splits one or two buckets in
 * two and so moves the rows of one or two chains, about one row, whatever the size. An index created for as many rows as
 * it will ever hold never splits and never allocates. It does not shrink.</p>
 *
 * <p>A row may carry longs of its owner beside its link, so that a lookup that compares them reads one cache line.</p>
 *
 * <p>A lookup, a removal and a split each walk one chain. That chains stay short is the work of {@link KeyHash}.
 * Single-threaded (service thread).</p>
 */
public final class SteadyIndex {

    private static final int FIRST_BUCKETS = 16;
    private static final int BUCKETS_PER_ROW = 2;
    private static final int MAX_BUCKETS = 1 << 30;

    private final IntPages heads = new IntPages();
    /** At {@code row << rowBits} its link: hash (high 32 bits), next row of the chain (low 32 bits, 0 ends it). */
    private final LongPages links = new LongPages();
    private final int rowBits;
    /** Buckets are {@code base + split}: those below {@code split} and their twins use one more hash bit than the rest. */
    private int base;
    private int split;
    private int size;

    /** @param rows the rows it holds without growing; their memory is allocated and touched here */
    public SteadyIndex(final int rows) {
        this(rows, 0);
    }

    /** @param rowBits a row is {@code 1 << rowBits} longs: its link and the owner's {@link #cell}s */
    SteadyIndex(final int rows, final int rowBits) {
        this.rowBits = rowBits;
        base = buckets(rows);
        heads.allocate(base);
        links.allocate(rows + 1L << rowBits);
    }

    private static int buckets(final int rows) {
        return rows <= FIRST_BUCKETS / BUCKETS_PER_ROW ? FIRST_BUCKETS
                : rows > MAX_BUCKETS / (2 * BUCKETS_PER_ROW) ? MAX_BUCKETS
                : (Integer.highestOneBit(rows - 1) << 1) * BUCKETS_PER_ROW;
    }

    /** Heap bytes of the pages {@code new SteadyIndex(rows)} allocates; their directories (0.02 %) are not in it. */
    public static long heapBytes(final int rows) {
        return heapBytes(rows, rows);
    }

    /** The same once {@code new SteadyIndex(ready)} has grown to {@code rows}. Growth never holds a page twice. */
    public static long heapBytes(final int ready, final long rows) {
        final long buckets = Math.max(buckets(ready), Math.min(MAX_BUCKETS, BUCKETS_PER_ROW * rows));
        return (buckets + IntPages.PAGE - 1) / IntPages.PAGE * IntPages.PAGE * Integer.BYTES
                + (rows / LongPages.PAGE + 1) * LongPages.PAGE * Long.BYTES;
    }

    /** Long {@code i} (from 1) of the owner in {@code row}. */
    long cell(final int row, final int i) {
        return links.get(((long) row << rowBits) + i);
    }

    void setCell(final int row, final int i, final long v) {
        links.set(((long) row << rowBits) + i, v);
    }

    private long link(final int row) {
        return links.get((long) row << rowBits);
    }

    private void setLink(final int row, final long link) {
        links.set((long) row << rowBits, link);
    }

    public int size() {
        return size;
    }

    /** The first row with this hash, or 0. The owner compares the key and goes on with {@link #next}. */
    public int first(final int hash) {
        return withHash(heads.get(bucket(hash)), hash);
    }

    /** The next row after {@code row} with the same hash, or 0. */
    public int next(final int row, final int hash) {
        return withHash((int) link(row), hash);
    }

    private int withHash(final int from, final int hash) {
        int row = from;
        while (row != 0) {
            final long link = link(row);
            if ((int) (link >>> 32) == hash) {
                return row;
            }
            row = (int) link;
        }
        return 0;
    }

    /** Add a row that is not in the index. */
    public void insert(final int row, final int hash) {
        push(bucket(hash), row, hash);
        size++;
        while ((long) BUCKETS_PER_ROW * size > base + split && base < MAX_BUCKETS) {
            splitOne();
        }
    }

    /** Take out {@code row}; it must be in the index. */
    public void remove(final int row) {
        final long link = link(row);
        final int b = bucket((int) (link >>> 32));
        int at = heads.get(b);
        if (at == row) {
            heads.set(b, (int) link);
        } else {
            long atLink;
            while ((int) (atLink = link(at)) != row) {
                at = (int) atLink;
                if (at == 0) {
                    throw new IllegalStateException("row " + row + " is not in its index");
                }
            }
            setLink(at, (atLink & 0xFFFF_FFFF_0000_0000L) | (link & 0xFFFF_FFFFL));
        }
        size--;
    }

    /** Forget every row; the memory stays. */
    public void clear() {
        for (int b = 0; b < base + split; b++) {
            heads.set(b, 0);
        }
        size = 0;
    }

    /** The number of buckets: growth moves it by {@link #BUCKETS_PER_ROW} an insert. */
    int buckets() {
        return base + split;
    }

    private int bucket(final int hash) {
        final int b = hash & (base - 1);
        return b < split ? hash & (2 * base - 1) : b;
    }

    private void push(final int bucket, final int row, final int hash) {
        setLink(row, ((long) hash << 32) | heads.get(bucket));
        heads.set(bucket, row);
    }

    private void splitOne() {
        final int from = split;
        final int twin = base + split;
        int row = heads.get(from);
        heads.set(from, 0);
        heads.set(twin, 0);
        while (row != 0) {
            final long link = link(row);
            final int hash = (int) (link >>> 32);
            push((hash & base) == 0 ? from : twin, row, hash);
            row = (int) link;
        }
        if (++split == base) {
            base <<= 1;
            split = 0;
        }
    }
}

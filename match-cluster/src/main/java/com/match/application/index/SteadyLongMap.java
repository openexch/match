// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import java.util.Arrays;

/**
 * A long to long map that grows in small steps ({@link SteadyIndex}): the insert that finds no free row allocates at most
 * a few pages of 32 KB and moves the rows of one or two buckets. No allocation below the largest size it had.
 * Single-threaded.
 */
public final class SteadyLongMap {

    /** A link, a key, a value (a row of four longs) and two buckets. */
    public static final int HEAP_BYTES_PER_ENTRY = 4 * Long.BYTES + 2 * Integer.BYTES;

    private static final int ROW_BITS = 2;
    /** The key; of a free row the next free row. */
    private static final int KEY = 1;
    /** The value; of a free row the missing value. */
    private static final int VALUE = 2;

    private final long missing;
    private final SteadyIndex index = new SteadyIndex(0, ROW_BITS);
    private int rows;
    private int free;

    /** @param missing what {@link #get} returns for a key without a value; it can not be stored */
    public SteadyLongMap(final long missing) {
        this.missing = missing;
    }

    public int size() {
        return index.size();
    }

    public long get(final long key) {
        final int row = find(key);
        return row == 0 ? missing : index.cell(row, VALUE);
    }

    public boolean containsKey(final long key) {
        return find(key) != 0;
    }

    private int find(final long key) {
        return index.size() == 0 ? 0 : find(key, KeyHash.hash(key));
    }

    private int find(final long key, final int hash) {
        int row = index.first(hash);
        while (row != 0 && index.cell(row, KEY) != key) {
            row = index.next(row, hash);
        }
        return row;
    }

    /** Returns the value it replaces, or the missing value. */
    public long put(final long key, final long value) {
        if (value == missing) {
            throw new IllegalArgumentException("the missing value " + missing + " can not be stored");
        }
        final int hash = KeyHash.hash(key);
        final int row = find(key, hash);
        if (row == 0) {
            insert(key, value, hash);
            return missing;
        }
        final long previous = index.cell(row, VALUE);
        index.setCell(row, VALUE, value);
        return previous;
    }

    /** One more: a key without a value gets {@code first}, another one its value plus 1. */
    public void increment(final long key, final long first) {
        final int hash = KeyHash.hash(key);
        final int row = find(key, hash);
        if (row == 0) {
            insert(key, first, hash);
        } else {
            index.setCell(row, VALUE, index.cell(row, VALUE) + 1);
        }
    }

    /** One less: a value of {@code last} or below is removed with its key. A key without a value stays without one. */
    public void decrement(final long key, final long last) {
        final int row = find(key);
        if (row == 0) {
            return;
        }
        final long value = index.cell(row, VALUE);
        if (value <= last) {
            remove(row);
        } else {
            index.setCell(row, VALUE, value - 1);
        }
    }

    private void insert(final long key, final long value, final int hash) {
        final int row;
        if (free != 0) {
            row = free;
            free = (int) index.cell(row, KEY);
        } else {
            row = ++rows;
        }
        index.setCell(row, KEY, key);
        index.setCell(row, VALUE, value);
        index.insert(row, hash);
    }

    /** Returns the value it had, or the missing value. */
    public long remove(final long key) {
        final int row = find(key);
        return row == 0 ? missing : remove(row);
    }

    private long remove(final int row) {
        final long previous = index.cell(row, VALUE);
        index.remove(row);
        index.setCell(row, KEY, free);
        index.setCell(row, VALUE, missing);
        free = row;
        return previous;
    }

    /** Forget every key; the memory stays. */
    public void clear() {
        index.clear();
        rows = 0;
        free = 0;
    }

    /** The keys, ascending (allocates: snapshots and tests). */
    public long[] sortedKeys() {
        final long[] keys = new long[size()];
        int n = 0;
        for (int row = 1; row <= rows; row++) {
            if (index.cell(row, VALUE) != missing) {
                keys[n++] = index.cell(row, KEY);
            }
        }
        Arrays.sort(keys);
        return keys;
    }
}

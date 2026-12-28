// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import org.agrona.collections.Long2LongHashMap;
import org.junit.Test;

import java.util.Arrays;
import java.util.Random;
import java.util.function.IntToLongFunction;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class SteadyLongMapTest {

    private static final long MISSING = -1L;
    /** The most buckets one insert may add; a map that rehashes as a whole doubles them. */
    private static final int MOST_NEW_BUCKETS = 2;

    /** Every answer is the one of the map it replaces, through growth, removals, reuse of rows and clear. */
    @Test
    public void itAnswersAsTheMapItReplaces() {
        for (int seed = 1; seed <= 6; seed++) {
            final Random random = new Random(seed);
            final int range = seed % 2 == 0 ? 500 : 60_000;
            final long stride = seed < 3 ? 1 : seed < 5 ? 1L << 32 : 1L << 20; // equal low bits, too
            final Long2LongHashMap old = new Long2LongHashMap(MISSING);
            final SteadyLongMap map = new SteadyLongMap(MISSING);
            for (int i = 0; i < 400_000; i++) {
                final long key = (random.nextInt(range) - range / 8) * stride;
                final int op = random.nextInt(10);
                // seven puts in ten while it fills, three in ten while it empties
                if (op < (i / 100_000 % 2 == 0 ? 7 : 3)) {
                    final long value = random.nextInt(1_000);
                    assertEquals(old.put(key, value), map.put(key, value));
                } else if (op < 9) {
                    assertEquals(old.remove(key), map.remove(key));
                } else {
                    assertEquals(old.get(key), map.get(key));
                    assertEquals(old.containsKey(key), map.containsKey(key));
                }
                assertEquals(old.size(), map.size());
                if (i % 50_000 == 49_999) {
                    assertArrayEquals(old.keySet().stream().mapToLong(Long::longValue).sorted().toArray(),
                            map.sortedKeys());
                    for (final long k : map.sortedKeys()) {
                        assertEquals(old.get(k), map.get(k));
                    }
                }
                if (i == 250_000) {
                    old.clear();
                    map.clear();
                    assertEquals(0, map.sortedKeys().length);
                }
            }
            assertTrue(map.size() > 0);
        }
    }

    /** The two steps of a count, against a get and a put or remove on the old map. */
    @Test
    public void itCounts() {
        final Random random = new Random(1);
        final Long2LongHashMap old = new Long2LongHashMap(0);
        final SteadyLongMap map = new SteadyLongMap(0);
        for (int i = 0; i < 200_000; i++) {
            final long key = random.nextInt(300);
            if (random.nextBoolean()) {
                old.put(key, old.get(key) + 1);
                map.increment(key, 1);
            } else {
                if (old.get(key) <= 1) {
                    old.remove(key);
                } else {
                    old.put(key, old.get(key) - 1);
                }
                map.decrement(key, 1);
            }
            assertEquals(old.get(key), map.get(key));
            assertEquals(old.size(), map.size());
        }
    }

    /** The old map refuses it too; a ledger floor of -1 must not turn into a key without a value. */
    @Test
    public void theMissingValueIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new Long2LongHashMap(MISSING).put(1, MISSING));
        assertThrows(IllegalArgumentException.class, () -> new SteadyLongMap(MISSING).put(1, MISSING));
    }

    /** One insert adds one bucket at the most, and the control, the old map, fails the same check. */
    @Test
    public void noInsertRehashesTheIndex() {
        final SteadyIndex index = new SteadyIndex(0);
        int most = 0;
        for (int row = 1; row <= 1_500_000; row++) {
            final int before = index.buckets();
            index.insert(row, KeyHash.hash(row));
            most = Math.max(most, index.buckets() - before);
        }
        assertEquals(MOST_NEW_BUCKETS, most);
        assertEquals("two buckets per row", 2 * index.size(), index.buckets());

        final Long2LongHashMap old = new Long2LongHashMap(MISSING);
        most = 0;
        for (int i = 0; i < 1_500_000; i++) {
            final int before = old.capacity();
            old.put(i, i);
            most = Math.max(most, old.capacity() - before);
        }
        assertEquals("control: 2^21 slots at 1,363,148 entries", 1 << 21, most);
    }

    /** Sized for its rows it never grows, also when all of them left and others came. */
    @Test
    public void anIndexSizedForItsRowsNeverGrows() {
        for (final int rows : new int[]{1, 16, 17, 4_096, 65_537}) {
            final SteadyIndex index = new SteadyIndex(rows);
            final int buckets = index.buckets();
            assertTrue(buckets >= 2 * rows);
            for (int round = 0; round < 3; round++) {
                for (int row = 1; row <= rows; row++) {
                    index.insert(row, KeyHash.hash(row, round));
                }
                assertEquals(rows, index.size());
                for (int row = 1; row <= rows; row++) {
                    index.remove(row);
                }
            }
            assertEquals(buckets, index.buckets());
        }
    }

    /** Ids a sender could choose so that a hash without a secret puts them into few buckets: chains stay short. */
    @Test
    public void chosenKeysDoNotMeet() {
        final int n = 1 << 17;
        // Steps of a power of two, and the inverse of the unkeyed mix the ledger's index had before.
        final long[] unmixed = java.util.stream.IntStream.iterate(1, i -> i + 1).mapToLong(SteadyLongMapTest::unmixed)
                .filter(x -> x << 10 >> 10 == x).limit(n).map(x -> x << 10).toArray();
        final IntToLongFunction[] chosen = {i -> i, i -> (long) i << 10, i -> (long) i << 32, i -> (long) i << 17,
                i -> unmixed[i]};
        for (int c = 0; c < chosen.length; c++) {
            final int[] inBucket = new int[n];
            for (int i = 0; i < n; i++) {
                inBucket[KeyHash.hash(chosen[c].applyAsLong(i)) & (n - 1)]++;
            }
            final int longest = Arrays.stream(inBucket).max().getAsInt();
            // One row per bucket on average: 16 in one has a chance of about 1 in 10^8 for a whole table.
            assertTrue("keys " + c + ": " + longest + " in one bucket", longest < 16);
        }
    }

    /** Ids that count up do not meet at all within a block of 1,024, whatever the secret is. */
    @Test
    public void neighboursStandApart() {
        for (long id = -2_048; id < 1L << 20; id += 1_024) {
            final java.util.BitSet seen = new java.util.BitSet();
            for (int i = 0; i < 1_024; i++) {
                assertEquals(KeyHash.hash(id) >>> 10, KeyHash.hash(id + i) >>> 10);
                seen.set(KeyHash.hash(id + i) & 1_023);
            }
            assertEquals(1_024, seen.cardinality());
        }
    }

    /** What the old, unkeyed mix turned into {@code i << 17}, a multiple of the bucket count. */
    private static long unmixed(final int i) {
        long x = (long) i << 17;
        x ^= x >>> 33;
        x *= inverse(0xFF51AFD7ED558CCDL);
        return x ^ x >>> 33;
    }

    private static long inverse(final long odd) {
        long x = odd;
        for (int i = 0; i < 6; i++) {
            x *= 2 - odd * x;
        }
        return x;
    }

    /** The bytes the reserve and the cost of a listing count on. */
    @Test
    public void itsMemoryIsWhatTheFormulasSay() {
        final int n = 300_000;
        final long index = allocated(() -> new SteadyIndex(n));
        assertEquals(SteadyIndex.heapBytes(n), index, index / 50.0);
        final long map = allocated(() -> {
            final SteadyLongMap m = new SteadyLongMap(MISSING);
            for (int i = 0; i < n; i++) {
                m.put(i, i);
            }
        });
        assertEquals((long) n * SteadyLongMap.HEAP_BYTES_PER_ENTRY, map, map / 50.0);
    }

    private static long allocated(final Runnable r) {
        final var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        final long before = threads.getCurrentThreadAllocatedBytes();
        r.run();
        return threads.getCurrentThreadAllocatedBytes() - before;
    }
}

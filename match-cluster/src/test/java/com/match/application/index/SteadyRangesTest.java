// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Random;
import java.util.function.IntToLongFunction;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The tree against the two sorted arrays the command ledger kept its tombstone ranges in before. */
public class SteadyRangesTest {

    /** Those arrays, unchanged. */
    private static final class Before {
        private long[] rangeLo = new long[16];
        private long[] rangeHi = new long[16];
        private int rangeCount;

        boolean contains(final long h) {
            int lo = 0, hi = rangeCount - 1;
            while (lo <= hi) {
                final int mid = (lo + hi) >>> 1;
                if (rangeHi[mid] < h) {
                    lo = mid + 1;
                } else if (rangeLo[mid] > h) {
                    hi = mid - 1;
                } else {
                    return true;
                }
            }
            return false;
        }

        void add(final long h) {
            final int n = rangeCount;
            int at;
            if (n == 0 || h > rangeHi[n - 1]) {
                at = n;
            } else {
                int lo = 0, hi = n - 1;
                while (lo <= hi) {
                    final int mid = (lo + hi) >>> 1;
                    if (rangeLo[mid] < h) {
                        lo = mid + 1;
                    } else {
                        hi = mid - 1;
                    }
                }
                at = lo;
            }
            final boolean mergePrev = at > 0 && rangeHi[at - 1] == h - 1;
            final boolean mergeNext = at < n && h != Long.MAX_VALUE && rangeLo[at] == h + 1;
            if (mergePrev && mergeNext) {
                rangeHi[at - 1] = rangeHi[at];
                System.arraycopy(rangeLo, at + 1, rangeLo, at, n - at - 1);
                System.arraycopy(rangeHi, at + 1, rangeHi, at, n - at - 1);
                rangeCount = n - 1;
            } else if (mergePrev) {
                rangeHi[at - 1] = h;
            } else if (mergeNext) {
                rangeLo[at] = h;
            } else {
                if (n == rangeLo.length) {
                    rangeLo = Arrays.copyOf(rangeLo, n * 2);
                    rangeHi = Arrays.copyOf(rangeHi, n * 2);
                }
                System.arraycopy(rangeLo, at, rangeLo, at + 1, n - at);
                System.arraycopy(rangeHi, at, rangeHi, at + 1, n - at);
                rangeLo[at] = h;
                rangeHi[at] = h;
                rangeCount = n + 1;
            }
        }
    }

    private static byte[] bytes(final SteadyRanges ranges) {
        final byte[] out = new byte[16 * ranges.size()];
        assertEquals(out.length, ranges.write(new UnsafeBuffer(out), 0));
        return out;
    }

    private static byte[] bytes(final Before before) {
        final byte[] out = new byte[16 * before.rangeCount];
        final UnsafeBuffer b = new UnsafeBuffer(out);
        for (int i = 0; i < before.rangeCount; i++) {
            b.putLong(16 * i, before.rangeLo[i]);
            b.putLong(16 * i + 8, before.rangeHi[i]);
        }
        return out;
    }

    /** As a restore does. */
    private static SteadyRanges restored(final byte[] image) {
        final UnsafeBuffer b = new UnsafeBuffer(image);
        final SteadyRanges out = new SteadyRanges(0);
        for (int i = 0; i < image.length; i += 16) {
            out.append(b.getLong(i), b.getLong(i + 8));
        }
        return out;
    }

    /** Every id of {@code ids} is released once; the state is replaced by its own image several times on the way. */
    private static void check(final String name, final int n, final IntToLongFunction ids) {
        final Before before = new Before();
        SteadyRanges now = new SteadyRanges(0);
        for (int i = 0; i < n; i++) {
            final long id = ids.applyAsLong(i);
            assertEquals(name, before.contains(id), now.contains(id));
            if (!before.contains(id)) {
                before.add(id);
                now.add(id);
            }
            for (int k = -2; k <= 2; k++) {
                final long near = k > Long.MAX_VALUE - id ? id : id + k;
                assertEquals(name + " " + near, before.contains(near), now.contains(near));
            }
            assertEquals(name, before.rangeCount, now.size());
            assertTrue(name + " takes too much for " + now.size() + " ranges",
                    i % 97 != 0 || 1_024L * now.nodes() <= SteadyRanges.heapBytes(now.size()));
            if (i % (n / 7 + 1) == n / 8) {
                final byte[] image = bytes(now);
                assertArrayEquals(name, bytes(before), image);
                now = restored(image);
                assertArrayEquals(name + " restored", image, bytes(now));
            }
        }
        assertArrayEquals(name, bytes(before), bytes(now));
    }

    private static int[] shuffled(final int n, final int seed) {
        final int[] out = new int[n];
        final Random random = new Random(seed);
        for (int i = 0; i < n; i++) {
            final int k = random.nextInt(i + 1);
            out[i] = out[k];
            out[k] = i;
        }
        return out;
    }

    @Test
    public void everyOrderOfReleasesGivesTheSameRanges() {
        final int n = 60_000;
        final int[] all = shuffled(n, 1);
        check("all, shuffled", n, i -> 1 + all[i]);
        check("ascending", n, i -> 1 + i);
        check("descending", n, i -> n - i);
        check("every second one, then the rest", n, i -> 1 + 2L * i % n + 2L * i / n);
        check("every second one shuffled, then the rest from the top", n,
                i -> i < n / 2 ? 2L + 2 * (all[i] / 2) : 1 + 2L * (n - 1 - i));
        final Random random = new Random(2);
        check("a window that moves on", n, i -> 1 + i + random.nextInt(20_000));
        check("one id in fifty stays open", n, i -> 1 + i + random.nextInt(500) / 499 + i / 49);
        check("far apart", n, i -> 1 + all[i] * 9_000_000_000_000L);
        check("the largest ids", n, i -> Long.MAX_VALUE - all[i] - (i & 1));
        for (int seed = 3; seed < 40; seed++) {
            final Random small = new Random(seed);
            final int ids = 140 * seed;
            check("small " + seed, 3_000, i -> 1 + small.nextInt(ids));
        }
    }

    private static long[] content(final SteadyRanges ranges) throws ReflectiveOperationException {
        final Field pages = SteadyRanges.class.getDeclaredField("pages");
        pages.setAccessible(true);
        final Field arrays = LongPages.class.getDeclaredField("pages");
        arrays.setAccessible(true);
        return Arrays.stream((long[][]) arrays.get(pages.get(ranges))).filter(p -> p != null).flatMapToLong(Arrays::stream)
                .toArray();
    }

    /** The most longs a frame of 48 releases changed among {@code n} ranges: new ranges, longer ones and closed gaps. */
    private static long mostOfAFrame(final int n) throws ReflectiveOperationException {
        final SteadyRanges ranges = new SteadyRanges(2 * n);
        for (int i = 0; i < n; i++) {
            ranges.append(4L * i + 4, 4L * i + 4);
        }
        final Random random = new Random(n);
        long most = 0;
        long[] before = content(ranges);
        for (int frame = 0; frame < 60; frame++) {
            for (int k = 0; k < 47; k++) {
                final long id = 4L * random.nextInt(n) + 5; // of a gap of three
                if (ranges.contains(id + 1)) {
                    for (long rest = id; rest <= id + 2; rest += 2) {
                        if (!ranges.contains(rest)) {
                            ranges.add(rest);
                            k++;
                        }
                    }
                } else {
                    ranges.add(id + 1);
                }
            }
            final long[] after = content(ranges);
            long changed = Math.abs(after.length - before.length);
            for (int i = 0; i < Math.min(before.length, after.length); i++) {
                changed += before[i] == after[i] ? 0 : 1;
            }
            most = Math.max(most, changed);
            before = after;
        }
        return most;
    }

    /** The arrays moved about two longs for every range behind the id. */
    @Test
    public void aFrameChangesAsMuchInAMillionRangesAsInTenThousand() throws ReflectiveOperationException {
        final long few = mostOfAFrame(10_000);
        final long many = mostOfAFrame(1_000_000);
        System.out.println("RANGES a frame of 48 changed at most " + few + " longs at 10,000 ranges, " + many + " at 1,000,000");
        assertTrue(few + " and " + many, many < 48 * 2 * 128);
        assertTrue(few + " and " + many, many < 2 * few);
    }

    @Test
    public void belowTheReadyRangesNothingAllocates() {
        final int n = 100_000;
        final var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        final long start = threads.getCurrentThreadAllocatedBytes();
        final SteadyRanges ranges = new SteadyRanges(n);
        final long made = threads.getCurrentThreadAllocatedBytes() - start;
        assertEquals(SteadyRanges.heapBytes(n), made, made / 100.0);
        assertEquals("about 45 bytes for each", 45.0 * n, made, made / 50.0);
        final long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < n; i++) {
            ranges.add(2L * n - 2L * i);
        }
        final long used = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue("allocated " + used, used < 1_024);
        assertEquals(n, ranges.size());
    }

    @Test
    public void aValueTwiceIsRefused() {
        final SteadyRanges ranges = new SteadyRanges(0);
        assertFalse(ranges.contains(5));
        ranges.add(5);
        try {
            ranges.add(5);
        } catch (final IllegalStateException expected) {
            try {
                ranges.append(5, 6);
            } catch (final IllegalArgumentException alsoExpected) {
                return;
            }
        }
        throw new AssertionError("accepted");
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.index.SteadyRanges;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.domain.commands.DurableOrderIntent;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.collections.Long2LongHashMap;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The ledger against a plain model, with the floors in the map they were in before: several entries under one idHigh, both
 * releases, slots used again, and more entries than the constructor has ready.
 */
public class DurableCommandLedgerV2ModelTest {

    private static DurableCommandOutcome outcome(final long high, final long low, final long tag) {
        return new DurableCommandOutcome(new DurableOrderIntent(high, low, 1 + tag % 1_000, high, 0, 5, 7, 0, 1, 0, 0, 0, 0, 0),
                tag, tag, tag + 1, 0, 0, false, 0);
    }

    private static byte[] block(final DurableCommandLedgerV2 ledger) {
        final ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        final int length = ledger.write(b, 0);
        assertEquals(ledger.encodedLength(), length);
        return Arrays.copyOf(b.byteArray(), length);
    }

    /** @param highs how many idHighs are in use at once */
    private static void check(final int seed, final int capacity, final int highs, final int commands) {
        final Random random = new Random(seed);
        final DurableCommandLedgerV2 ledger = new DurableCommandLedgerV2(capacity);
        final Map<Long, TreeMap<Long, Long>> entries = new HashMap<>(); // idHigh -> idLow -> tag
        final Long2LongHashMap floors = new Long2LongHashMap(-1L);
        final java.util.TreeSet<Long> tombstones = new java.util.TreeSet<>();
        long first = 1;
        int size = 0;
        int most = 0;
        for (int i = 0; i < commands; i++) {
            final long high = first + random.nextInt(highs);
            final long low = 4L * random.nextInt(12); // the two low bits are the kind
            final int op = random.nextInt(100);
            final boolean gone = tombstones.contains(high);
            if (op < 80) {
                final boolean covered = gone || low <= floors.get(high);
                assertEquals(covered, ledger.covered(high, low));
                final TreeMap<Long, Long> mine = entries.get(high);
                final Long tag = mine == null ? null : mine.get(low);
                final int slot = ledger.find(high, low);
                assertEquals(tag != null, slot >= 0);
                if (tag != null) {
                    assertEquals(outcome(high, low, tag), ledger.outcomeAt(slot));
                } else if (!covered && size < capacity) {
                    ledger.record(outcome(high, low, i));
                    entries.computeIfAbsent(high, k -> new TreeMap<>()).put(low, (long) i);
                    size++;
                }
            } else if (op < 92) {
                int expected = -1;
                if (!gone && low > floors.get(high)) {
                    final TreeMap<Long, Long> mine = entries.getOrDefault(high, new TreeMap<>());
                    expected = mine.headMap(low, true).size();
                    mine.headMap(low, true).clear();
                    floors.put(high, low);
                }
                assertEquals(expected, ledger.releaseUpTo(high, low));
                size -= Math.max(0, expected);
            } else if (!gone) {
                final TreeMap<Long, Long> mine = entries.remove(high);
                final int expected = mine == null ? 0 : mine.size();
                assertEquals(expected, ledger.releaseOrder(high));
                floors.remove(high);
                tombstones.add(high);
                size -= expected;
            }
            assertEquals(size, ledger.size());
            assertEquals(floors.size(), ledger.floorCount());
            assertEquals(floors.get(high), ledger.floor(high));
            most = Math.max(most, size);
            if (i % 40 == 0) {
                first++; // the ids move on, as an order counter does
            }
        }
        for (final var e : entries.entrySet()) {
            for (final var x : e.getValue().entrySet()) {
                assertEquals(outcome(e.getKey(), x.getKey(), x.getValue()), ledger.get(e.getKey(), x.getKey()));
            }
        }
        final java.util.ArrayList<Long> ranges = new java.util.ArrayList<>();
        for (final long high : tombstones) {
            if (!ranges.isEmpty() && ranges.get(ranges.size() - 1) == high - 1) {
                ranges.set(ranges.size() - 1, high);
            } else {
                ranges.add(high);
                ranges.add(high);
            }
        }
        assertArrayEquals(ranges.stream().mapToLong(Long::longValue).toArray(), ledger.ranges());
        assertTrue("it was full or grew past what is ready: " + most, most == capacity || most > DurableCommandLedgerV2.READY_ENTRIES);

        // A restored ledger writes the same bytes, before and after both live on.
        final byte[] image = block(ledger);
        final DurableCommandLedgerV2 restored = DurableCommandLedgerV2.read(new org.agrona.concurrent.UnsafeBuffer(image),
                0, image.length, capacity);
        assertArrayEquals(image, block(restored));
        for (long high = first; high < first + highs; high += 3) {
            if (!ledger.tombstoned(high)) {
                assertEquals(ledger.releaseUpTo(high, 20), restored.releaseUpTo(high, 20));
            }
            if (!ledger.tombstoned(high + 1)) {
                assertEquals(ledger.releaseOrder(high + 1), restored.releaseOrder(high + 1));
            }
        }
        assertArrayEquals(block(ledger), block(restored));
    }

    @Test
    public void aSmallLedgerThatIsOftenFull() {
        for (int seed = 1; seed <= 5; seed++) {
            check(seed, 50 * seed, 200, 200_000);
        }
    }

    @Test
    public void aLargeLedgerThatGrows() {
        check(7, 400_000, 150_000, 1_500_000);
    }

    /** What the reserve of {@code ListingRoom} counts on; and below the ready entries nothing allocates. */
    @Test
    public void itTakesTheMemoryTheFormulasSay() {
        final int n = 1_300_000;
        final DurableCommandOutcome[] outcomes = new DurableCommandOutcome[n];
        for (int i = 0; i < n; i++) {
            outcomes[i] = outcome(i + 1, 0, i);
        }
        final long start = allocated();
        final DurableCommandLedgerV2 ledger = new DurableCommandLedgerV2(n);
        final long before = allocated();
        for (int i = 0; i < DurableCommandLedgerV2.READY_ENTRIES; i++) {
            ledger.record(outcomes[i]);
        }
        final long ready = allocated() - before;
        assertTrue("the ready ones: " + ready, ready < 1_024);
        for (int i = DurableCommandLedgerV2.READY_ENTRIES; i < n; i++) {
            ledger.record(outcomes[i]);
        }
        final long made = allocated() - start;
        final long noRangeYet = SteadyRanges.heapBytes(n) - SteadyRanges.heapBytes(DurableCommandLedgerV2.READY_ENTRIES);
        assertEquals(DurableCommandLedgerV2.heapBytes(n) - noRangeYet, made, made / 200.0);
        assertEquals(DurableCommandLedgerV2.readyHeapBytes(n), before - start, (before - start) / 200.0);
    }

    private static long allocated() {
        return ((com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean())
                .getCurrentThreadAllocatedBytes();
    }
}

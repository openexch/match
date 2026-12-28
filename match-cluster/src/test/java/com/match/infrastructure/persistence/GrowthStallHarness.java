// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.DurableCommandLedgerV2;
import com.match.application.orderbook.MatchingEngine;
import org.agrona.collections.Long2LongHashMap;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * The slowest single command while the engine's node-local indexes grow, and which of them grew under it. No cluster;
 * the caller is the service thread ({@link ListingRig}). Run it in a JVM of its own with the member's flags.
 *
 * <p>Usage: {@code GrowthStallHarness <scenario> <commands>}; {@code ledger}: every order is a new command id and the book
 * stays small. {@code book}: every order rests, on both sides of five array books. {@code floors}: one {@code UP_TO} release for each command id. {@code cycle}: like {@code ledger}, but each
 * block of 1,000 orders is released again, so nothing grows after the first ones.</p>
 *
 * <p>{@code GrowthStallHarness release <frames> <open>}: the time of a frame that releases 24 orders picked at random from
 * {@code open} finished ones, which 24 new orders then replace: each release parts, moves or joins tombstone ranges.</p>
 */
public final class GrowthStallHarness {

    private static final int WARM = 200_000;
    private static final int LEVELS = 500;
    private static final int SLOWEST = 12;
    private static final int RELEASED_AFTER = 200_000;

    private record Watched(String name, IntSupplier size) { }

    private final List<Watched> watched = new ArrayList<>();
    private final long[] idHigh = new long[1];
    private final long[] floor = new long[1];
    private final int[] scope = new int[1];
    private int seed = 1;

    public static void main(final String[] args) throws Exception {
        if (args[0].equals("release")) {
            releases(Integer.parseInt(args[1]), Integer.parseInt(args[2]));
        } else {
            new GrowthStallHarness().run(args[0], Integer.parseInt(args[1]));
        }
    }

    private static void releases(final int frames, final int open) throws Exception {
        final int frame = 24;
        final ListingRig rig = new ListingRig(1_024, 2 * open);
        final long[] ids = new long[open];
        final java.util.Random random = new java.util.Random(1);
        long next = ListingRig.FIRST_ID;
        for (int i = 0; i < open; i++) {
            ids[i] = next++;
            rig.order(1, i & 1, 60_000); // the second of a pair takes the first
        }
        final long[] high = new long[frame];
        final long[] low = new long[frame];
        final int[] kinds = new int[frame];
        Arrays.fill(kinds, DurableCommandLedgerV2.SCOPE_ORDER);
        final long[] ns = new long[frames];
        long ranges = 0;
        final int unmeasured = Math.max(20_000, 2 * open / frame); // compiled, and as many ranges as there will be
        for (int f = -unmeasured; f < frames; f++) {
            for (int k = 0; k < frame; k++) {
                final int from = random.nextInt(open / frame) * frame + k; // no id twice
                high[k] = ids[from];
                ids[from] = next + k;
            }
            final int before = rig.engine.ledgerV2().size();
            final long t0 = System.nanoTime();
            rig.engine.applyRelease(1, frame, high, low, kinds);
            final long took = System.nanoTime() - t0;
            if (before - rig.engine.ledgerV2().size() != frame) {
                throw new IllegalStateException("not all were released");
            }
            if (f >= 0) {
                ns[f] = took;
                ranges += rig.engine.ledgerV2().rangeCount();
            }
            for (int k = 0; k < frame; k++, next++) {
                rig.order(1, k & 1, 60_000);
            }
            rig.journal.ringBuffer().read((type, buffer, index, length) -> { }, Integer.MAX_VALUE);
        }
        Arrays.sort(ns);
        System.out.printf("STALL release open=%d frames=%d ranges=%d median=%d p90=%d p99=%d p99.9=%d max=%d ns a frame of %d%n",
                open, frames, ranges / frames, ns[frames / 2], ns[(int) (frames * 0.9)], ns[(int) (frames * 0.99)],
                ns[(int) (frames * 0.999)], ns[frames - 1], frame);
        System.exit(0);
    }

    private void run(final String scenario, final int commands) throws Exception {
        // Both compiled loads of the measured engine, on an engine of their own that is thrown away.
        final ListingRig warm = new ListingRig(65_536, 1_000_000);
        for (int i = 0; i < WARM; i++) {
            command(warm, scenario, i);
        }
        warm.close();

        final ListingRig rig = new ListingRig(scenario.equals("book") ? 524_288 : 65_536, 6_000_000);
        watch(rig);
        if (!scenario.equals("book")) {
            for (int i = 0; i < 20_000; i++) {
                rig.order(1, i & 1, (i & 1) == 0 ? 59_000 - random() : 61_000 + random());
            }
        }
        System.gc();
        Thread.sleep(500);

        final int[] last = new int[watched.size()];
        for (int k = 0; k < last.length; k++) {
            last[k] = watched.get(k).size().getAsInt();
        }
        final long[] ns = new long[commands];
        final long[] endedAt = new long[commands];
        final long jvmStart = System.nanoTime() - java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() * 1_000_000;
        final List<String> grown = new ArrayList<>();
        for (int i = 0; i < commands; i++) {
            ns[i] = command(rig, scenario, i);
            endedAt[i] = System.nanoTime() - jvmStart;
            for (int k = 0; k < last.length; k++) {
                final int size = watched.get(k).size().getAsInt();
                if (size != last[k]) {
                    if (ns[i] > 200_000) {
                        grown.add(String.format("  command %,d: %,d ns, %s grew %,d -> %,d", i, ns[i],
                                watched.get(k).name(), last[k], size));
                    }
                    last[k] = size;
                }
            }
        }
        grown.forEach(System.out::println);
        final long[] byTime = new long[commands];
        for (int i = 0; i < commands; i++) {
            byTime[i] = ns[i] << 24 | i; // the index in the low bits
        }
        Arrays.sort(byTime);
        for (int i = commands - 1; i >= commands - SLOWEST; i--) {
            final int command = (int) (byTime[i] & 0xFF_FFFF);
            System.out.printf("  slow: command %,d took %,d ns, %.4f s after the JVM started%n", command, ns[command],
                    endedAt[command] / 1e9);
        }
        Arrays.sort(ns);
        System.out.printf("STALL %s n=%d median=%d p90=%d p99=%d p99.9=%d p99.99=%d max=%d ns%n", scenario, commands,
                ns[commands / 2], ns[(int) (commands * 0.9)], ns[(int) (commands * 0.99)],
                ns[(int) (commands * 0.999)], ns[(int) (commands * 0.9999)], ns[commands - 1]);
        rig.close();
        System.exit(0);
    }

    private long command(final ListingRig rig, final String scenario, final int i) {
        return switch (scenario) {
            case "book" -> rig.order(1 + i % ListingRig.GENESIS_MARKETS, i / ListingRig.GENESIS_MARKETS & 1,
                    (i / ListingRig.GENESIS_MARKETS & 1) == 0 ? 59_000 - random() : 61_000 + random());
            case "floors" -> release(rig, 1_000_000_000L + i, 0, DurableCommandLedgerV2.SCOPE_UP_TO);
            case "cycle" -> {
                // As a sender does that has read the outcomes; an order that still rests keeps its entry.
                if (i % 1_000 == 999 && i > RELEASED_AFTER) {
                    for (int k = 0; k < 1_000; k++) {
                        release(rig, 21_000L + i - k - RELEASED_AFTER, 0, DurableCommandLedgerV2.SCOPE_ORDER);
                    }
                }
                yield load(rig, i);
            }
            default -> load(rig, i);
        };
    }

    /** Four orders in turn: a bid at a random level, an ask that takes the best bid, and the same on the other side. */
    private long load(final ListingRig rig, final int i) {
        return switch (i & 3) {
            case 0 -> rig.order(1, 0, 59_000 - random());
            case 1 -> rig.order(1, 1, 58_000);
            case 2 -> rig.order(1, 1, 61_000 + random());
            default -> rig.order(1, 0, 62_000);
        };
    }

    private long release(final ListingRig rig, final long high, final long low, final int kind) {
        idHigh[0] = high;
        floor[0] = low;
        scope[0] = kind;
        final long t0 = System.nanoTime();
        rig.engine.applyRelease(1, 1, idHigh, floor, scope);
        final long took = System.nanoTime() - t0;
        if ((high & 255) == 0) {
            rig.journal.ringBuffer().read((type, buffer, index, length) -> { }, Integer.MAX_VALUE);
        }
        return took;
    }

    private int random() {
        seed = seed * 1_103_515_245 + 12_345;
        return (seed >>> 16) % LEVELS;
    }

    /** Every structure that rehashes as a whole, by reflection: an engine without one runs here too. */
    private void watch(final ListingRig rig) throws IllegalAccessException {
        watchFields("ledger", rig.engine.ledgerV2());
        watchFields("legIndex", rig.engine.legIndex());
        for (final var it = rig.engine.getEngines().values().iterator(); it.hasNext(); ) {
            final MatchingEngine book = it.next();
            for (final Field f : book.getClass().getDeclaredFields()) {
                if (f.getName().equals("bidBook") || f.getName().equals("askBook")) {
                    f.setAccessible(true);
                    watchFields(f.getName(), f.get(book));
                }
            }
        }
        watched.forEach(w -> System.out.println("  watching " + w.name() + " at " + w.size().getAsInt()));
    }

    private void watchFields(final String owner, final Object o) throws IllegalAccessException {
        for (final Field f : o.getClass().getDeclaredFields()) {
            f.setAccessible(true);
            if (f.getType() == Long2LongHashMap.class) {
                watched.add(new Watched(owner + "." + f.getName(), ((Long2LongHashMap) f.get(o))::capacity));
            } else if (f.getName().equals("slabCapacity")) {
                watched.add(new Watched(owner + ".slab and its index", () -> {
                    try {
                        return f.getInt(o);
                    } catch (final IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }));
            }
        }
    }
}

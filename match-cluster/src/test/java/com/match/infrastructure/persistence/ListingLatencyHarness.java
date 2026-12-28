// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import java.util.Arrays;

/**
 * What a listing does to the time of one order on the service thread: an old market before the listing, while the
 * builder works, and after it; then the added market against a market of the genesis under the same load. No cluster.
 * Run it with the member's own flags and {@code -Xlog:gc,gc+phases}, so that the collections stand between the windows.
 *
 * <p>Usage: {@code ListingLatencyHarness <bookCapacity> <mode>}; mode
 * {@code inline} or {@code prepared}.</p>
 */
public final class ListingLatencyHarness {

    private static final int OLD = 1;
    private static final int GENESIS = 5; // idle until the comparison, like the added one
    private static final int WINDOW = 100_000;
    private static final int LEVELS = 500;

    private final long[] ns = new long[1_000_000];
    private int seed = 1;

    public static void main(final String[] args) throws Exception {
        new ListingLatencyHarness().run(args);
    }

    private void run(final String[] args) throws Exception {
        final String name = String.join(" ", args);
        final ListingRig rig = new ListingRig(Long.parseLong(args[0]), 4_000_000);
        // Compiled code, and the engine's maps past a growth: at 1363148 entries (0.65 of 2^21) one is rehashed on the
        // service thread, which takes tens of milliseconds and would stand in one of the windows.
        fill(rig, OLD);
        for (int i = 0; i < 1_400_000; i++) {
            load(rig, OLD + i / 1_000 % 4, i);
        }
        System.gc();
        Thread.sleep(500);

        System.out.println("WINDOW before");
        print(name, "old market, before", load(rig, OLD, 0, WINDOW));
        final boolean prepared = args[1].equals("prepared");
        if (prepared) {
            System.out.println("WINDOW building");
            int n = 0;
            for (int build = 0; build < 20; build++) { // one build is too short for a p99.9; each replaces the last
                rig.prepare("TRY" + build);
                while (rig.building()) {
                    ns[n] = load(rig, OLD, n);
                    n++;
                }
            }
            print(name, "old market, builder at work (20 builds)", n);
            rig.prepare();
            if (rig.awaitPrepared() < 0) {
                throw new IllegalStateException("not prepared");
            }
        }
        System.out.println("WINDOW listing");
        System.out.println("LISTED " + name + " held_us=" + rig.list() / 1_000);
        System.out.println("WINDOW after");
        print(name, "old market, after", load(rig, OLD, 0, WINDOW));

        final int added = rig.markets();
        fill(rig, GENESIS);
        fill(rig, added);
        System.out.println("WINDOW compare");
        final long[] other = new long[WINDOW];
        for (int i = 0; i < WINDOW; ) { // in turns, so that a collection or a clock change meets both
            for (int k = 0; k < 100; k++) {
                ns[i + k] = load(rig, GENESIS, i + k);
            }
            for (int k = 0; k < 100; k++) {
                other[i + k] = load(rig, added, i + k);
            }
            i += 100;
        }
        print(name, "genesis market 5", WINDOW);
        System.arraycopy(other, 0, ns, 0, WINDOW);
        print(name, "added market " + added, WINDOW);
        System.out.println("WINDOW end");
        rig.close();
        System.exit(0);
    }

    /** 20,000 resting orders over the price levels of both sides. */
    private void fill(final ListingRig rig, final int market) {
        for (int i = 0; i < 20_000; i++) {
            rig.order(market, i & 1, (i & 1) == 0 ? 59_000 - random() : 61_000 + random());
        }
    }

    private int load(final ListingRig rig, final int market, final int from, final int count) {
        for (int i = 0; i < count; i++) {
            ns[from + i] = load(rig, market, i);
        }
        return count;
    }

    /** Four orders in turn: a bid at a random level, an ask that takes the best bid, and the same on the other side. */
    private long load(final ListingRig rig, final int market, final int i) {
        return switch (i & 3) {
            case 0 -> rig.order(market, 0, 59_000 - random());
            case 1 -> rig.order(market, 1, 58_000);
            case 2 -> rig.order(market, 1, 61_000 + random());
            default -> rig.order(market, 0, 62_000);
        };
    }

    private int random() {
        seed = seed * 1_103_515_245 + 12_345;
        return (seed >>> 16) % LEVELS;
    }

    private void print(final String name, final String what, final int n) {
        Arrays.sort(ns, 0, n);
        System.out.printf("ORDER %s | %s: n=%d median=%d p99=%d p99.9=%d max=%d ns%n", name, what, n, ns[n / 2],
                ns[(int) (n * 0.99)], ns[(int) (n * 0.999)], ns[n - 1]);
    }
}

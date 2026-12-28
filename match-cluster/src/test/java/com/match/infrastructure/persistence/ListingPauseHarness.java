// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * How long one AddMarket holds the service thread of one member, which is how long every market of it waits, and where
 * the time goes. No cluster, no archive and no network. Run it in a new JVM for each sample with the member's own
 * flags: a member lists rarely, so the first line is the one a cluster sees.
 *
 * <p>Usage: {@code ListingPauseHarness <bookCapacity> <mode>}; mode
 * {@code inline} lists without a preparation, {@code prepared} after one that is complete. One line for each of
 * ten listings, in microseconds: the whole, the book (what the other parts leave), the ring, the start of the
 * publisher's threads, the journal record; then the page faults and the collections that fell in it.</p>
 */
public final class ListingPauseHarness {

    private static final int WARM_ORDERS = 200_000;

    private ListingPauseHarness() {
    }

    public static void main(final String[] args) throws Exception {
        final ListingRig rig = new ListingRig(Long.parseLong(args[0]));
        for (int i = 0; i < WARM_ORDERS; i++) {
            rig.rest(1 + i % ListingRig.GENESIS_MARKETS, i / ListingRig.GENESIS_MARKETS % 2);
        }
        final boolean prepared = args[1].equals("prepared");
        for (int k = 1; k <= 10; k++) {
            if (prepared) {
                // A room no collection has measured is unknown, and the builder refuses it.
                System.gc();
                Thread.sleep(200);
                rig.prepare();
                if (rig.awaitPrepared() < 0) {
                    throw new IllegalStateException("not prepared");
                }
            }
            final long faults = pageFaults();
            final long collections = collections();
            final long all = rig.list();
            System.out.printf("PAUSE %s %s listing=%d all=%d book=%d start=%d journal=%d faults=%d gcs=%d%n",
                    args[0], args[1], k, all / 1_000, (all - rig.startNs - rig.journalNs) / 1_000,
                    rig.startNs / 1_000, rig.journalNs / 1_000, pageFaults() - faults,
                    collections() - collections);
        }
        rig.close();
        System.exit(0);
    }

    /** Minor page faults of this process: memory touched for the first time. */
    private static long pageFaults() throws Exception {
        final String stat = Files.readString(Path.of("/proc/self/stat"));
        return Long.parseLong(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[7]);
    }

    private static long collections() {
        long n = 0;
        for (final GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            n += bean.getName().contains("Pauses") ? 0 : bean.getCollectionCount();
        }
        return n;
    }
}

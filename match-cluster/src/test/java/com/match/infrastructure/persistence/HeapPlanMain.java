// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.DurableCommandLedgerV2;
import com.match.application.engine.Engine;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * A member at the size that {@link com.match.infrastructure.metrics.HeapPlan} lets through, for
 * {@link HeapPlanProcessTest}: {@code <bookCapacity> <markets> <commandLedgerCapacity> <image file>}. It lists all markets
 * but one, fills the member ({@link ListingRoomMain#fill}), writes snapshots between commands, lists the last market and
 * writes the image to the file. {@code <image file>} alone restores it, as a member that starts does, and takes one more
 * snapshot, which must be the same.
 */
public final class HeapPlanMain {

    /** What lives in a member's heap beside the engine: Aeron, the archive, metrics. */
    static final int BESIDE_BYTES = 48 << 20;

    private HeapPlanMain() {
    }

    public static void main(final String[] args) throws Exception {
        final byte[][] beside = new byte[BESIDE_BYTES >> 16][1 << 16];
        try {
            if (args.length == 1) {
                restore(Path.of(args[0]));
            } else {
                run(Integer.parseInt(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]), Path.of(args[3]));
            }
        } catch (final OutOfMemoryError e) {
            Runtime.getRuntime().halt(ListingRoomMain.DIED);
        }
        System.out.println("END " + beside.length);
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    private static void run(final int book, final int markets, final int capacity, final Path file) throws Exception {
        final ListingRig rig = new ListingRig(book, capacity, 10_000);
        while (rig.markets() < markets - 1) {
            rig.list();
        }
        ListingRoomMain.fill(rig, 0);
        System.out.println("FULL markets=" + rig.markets() + " resting=" + rig.engine.restingOrdersGauge() + " ledger="
                + rig.engine.ledgerV2().size() + " floors=" + rig.engine.ledgerV2().floorCount());
        final int[] order = {DurableCommandLedgerV2.SCOPE_ORDER};
        long finished = ListingRig.FIRST_ID + capacity;
        for (int n = 0; n < 5; n++) {
            snapshot(rig.engine);
            for (int i = 0; i < capacity / 10; i++) { // the oldest finished orders go, as many new ones come
                rig.engine.applyRelease(i, 1, new long[]{finished++}, new long[1], order);
                rig.miss(1 + i % rig.markets());
            }
        }
        System.out.println("LAST room=" + rig.gauge("match_listing_room_bytes") + " cost="
                + rig.gauge("match_listing_cost_bytes"));
        rig.list();
        final ExpandableArrayBuffer image = snapshot(rig.engine);
        final int length = lastLength;
        try (OutputStream out = Files.newOutputStream(file)) {
            for (int at = 0; at < length; at += 1 << 16) {
                final byte[] part = new byte[Math.min(1 << 16, length - at)];
                image.getBytes(at, part);
                out.write(part);
            }
        }
        System.out.println("WROTE markets=" + rig.markets() + " bytes=" + length);
    }

    private static int lastLength;

    private static ExpandableArrayBuffer snapshot(final Engine engine) {
        final ExpandableArrayBuffer image = new ExpandableArrayBuffer();
        final long t0 = System.nanoTime();
        lastLength = SnapshotCodec.serialize(engine, TimeUnit.MICROSECONDS, image);
        System.out.println("SNAPSHOT bytes=" + lastLength + " ms=" + (System.nanoTime() - t0) / 1_000_000);
        return image;
    }

    private static void restore(final Path file) throws Exception {
        final ExpandableArrayBuffer read = new ExpandableArrayBuffer(); // chunk by chunk, as from the archive
        int length = 0;
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            final byte[] part = new byte[1 << 16];
            for (int n; (n = in.read(part)) > 0; length += n) {
                read.putBytes(length, part, 0, n);
            }
        }
        final Engine engine = Engine.deferredUntilConfig();
        SnapshotCodec.deserialize(read, 0, length, engine);
        final ExpandableArrayBuffer again = snapshot(engine);
        final boolean same = lastLength == length
                && new UnsafeBuffer(again, 0, length).equals(new UnsafeBuffer(read, 0, length));
        System.out.println("RESTORED markets=" + engine.getEngines().size() + " resting=" + engine.restingOrdersGauge()
                + " same=" + same);
    }
}

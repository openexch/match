// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

/** Test support: an {@link AppClusteredService} with or without compiled-market engines and recording fail-fast seams. */
final class LaunchModeServices {

    private LaunchModeServices() {
    }

    /**
     * A hand-built v9 body (through the omsMap count) framed as the retired behaviour-1 writer framed it: the empty
     * v1 ledger block, the time trailer (no book clocks, log time 0), then envelope 3 with its length and CRC32C.
     * This build refuses every such image by its envelope version.
     */
    static byte[] envelopeV3(final byte[] body) {
        final org.agrona.ExpandableArrayBuffer b = new org.agrona.ExpandableArrayBuffer();
        int p = 20;
        b.putBytes(p, body);
        p += body.length;
        b.putByte(p, (byte) 2);
        b.putInt(p + 1, 1);
        b.putInt(p + 5, 0);
        p += 9;
        b.putInt(p, 0); // the time trailer: no book clocks
        p += 4;
        b.putLong(p, 0L); // and log time 0
        p += SnapshotCodec.LOG_TIME_LENGTH;
        final byte[] payload = java.util.Arrays.copyOfRange(b.byteArray(), 20, p);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(payload, 0, payload.length);
        b.putLong(0, SnapshotCodec.DURABLE_MAGIC);
        b.putInt(8, SnapshotCodec.ENVELOPE_V3);
        b.putInt(12, payload.length);
        b.putInt(16, (int) crc.getValue());
        return java.util.Arrays.copyOf(b.byteArray(), p);
    }

    /**
     * A hand-built v9 body (through the omsMap count) framed as an image before the genesis: no config block, the
     * time trailer (no book clocks, microseconds, log time 0), then envelope 4 with its length and CRC32C.
     */
    static byte[] envelopeV4(final byte[] body) {
        final org.agrona.ExpandableArrayBuffer b = new org.agrona.ExpandableArrayBuffer();
        int p = 20;
        b.putBytes(p, body);
        p += body.length;
        b.putInt(p, 0); // the time trailer: no book clocks
        p += 4;
        b.putByte(p, SnapshotCodec.UNIT_MICROSECONDS); // the cluster time unit
        p += SnapshotCodec.CLUSTER_TIME_UNIT_LENGTH;
        b.putLong(p, 0L); // and log time 0
        p += SnapshotCodec.LOG_TIME_LENGTH;
        final byte[] payload = java.util.Arrays.copyOfRange(b.byteArray(), 20, p);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(payload, 0, payload.length);
        b.putLong(0, SnapshotCodec.DURABLE_MAGIC);
        b.putInt(8, SnapshotCodec.ENVELOPE_V4);
        b.putInt(12, payload.length);
        b.putInt(16, (int) crc.getValue());
        return java.util.Arrays.copyOf(b.byteArray(), p);
    }

    /**
     * The replicated state of a sealed image without its log time: the payload minus its last field (the envelope
     * header, whose CRC covers it, is dropped too); the book clocks stay. Two members that applied the same commands
     * but not the same timer or term entries hold equal state and different log times.
     */
    static byte[] stateWithoutLogTime(final byte[] image) {
        return java.util.Arrays.copyOfRange(image, SnapshotCodec.ENVELOPE_HEADER_LENGTH,
                image.length - SnapshotCodec.LOG_TIME_LENGTH);
    }

    /** {@code image} with its log time (the last payload field) set to {@code logTime} and its CRC32C resealed. */
    static byte[] withLogTime(final byte[] image, final long logTime) {
        final byte[] out = image.clone();
        final org.agrona.concurrent.UnsafeBuffer b = new org.agrona.concurrent.UnsafeBuffer(out);
        b.putLong(out.length - SnapshotCodec.LOG_TIME_LENGTH, logTime);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(out, SnapshotCodec.ENVELOPE_HEADER_LENGTH, out.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        b.putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());
        return out;
    }

    /** The log time a sealed image recorded (its last payload field). */
    static long logTimeOf(final byte[] image) {
        return new org.agrona.concurrent.UnsafeBuffer(image).getLong(image.length - SnapshotCodec.LOG_TIME_LENGTH);
    }

    /** Run {@code r} with System.err captured; return what was printed. */
    static String stderrOf(final Runnable r) {
        final java.io.PrintStream prior = System.err;
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(out, true));
        try {
            r.run();
        } finally {
            System.setErr(prior);
        }
        return out.toString();
    }

    static final class Service {
        final AppClusteredService service;
        final AtomicInteger failFast = new AtomicInteger();

        /** Counts the exit-78 seam alone; {@link #failFast} counts both seams. */
        final AtomicInteger failFastIncompatible = new AtomicInteger();

        /**
         * @param configMode true: the production service (no engines until the first EngineConfig);
         *                   false: a service around a test-factory engine past its behaviour-2 genesis
         *                   over the compiled markets
         */
        Service(boolean configMode) {
            service = configMode ? new AppClusteredService()
                    : AppClusteredService.withEngine(com.match.application.engine.TestEngines.withCompiledMarkets());
            service.failFast = failFast::incrementAndGet;
            service.failFastIncompatible = () -> {
                failFastIncompatible.incrementAndGet();
                failFast.incrementAndGet();
            };
        }

        Engine engine() {
            try {
                final Field f = AppClusteredService.class.getDeclaredField("engine");
                f.setAccessible(true);
                return (Engine) f.get(service);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        /** The restore step after the bind: the unit the container reads from the snapshot (microseconds) first. */
        void restore(byte[] image) {
            if (service.clusterTime() == null) {
                service.bindClusterTime(java.util.concurrent.TimeUnit.MICROSECONDS, "snapshot");
            }
            service.processSnapshotPayload(new org.agrona.concurrent.UnsafeBuffer(image), 0, image.length);
        }

        /**
         * The onStart load path (reassembly, decode, the CRITICAL refusal and failFast); true when
         * the node would serve, false when it refused the image.
         */
        boolean load(byte[] image) {
            if (service.clusterTime() == null) {
                service.bindClusterTime(java.util.concurrent.TimeUnit.MICROSECONDS, "snapshot");
            }
            try {
                service.loadSnapshot(new EpochHelloNode.OneShotSource(image), org.agrona.concurrent.NoOpIdleStrategy.INSTANCE);
                return true;
            } catch (final IllegalStateException refused) {
                return false;
            }
        }
    }
}

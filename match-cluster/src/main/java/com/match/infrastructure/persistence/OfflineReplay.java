// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.log.ShadowEngine;
import io.aeron.cluster.codecs.CloseReason;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/** OER1 is an export of service callbacks, not an Aeron recording. All integers are big endian. */
record OfflineReplay(long snapshotPosition, long targetPosition, int events, String stateSha256) {
    static OfflineReplay verify(final Path directory, final ShadowEngine engine,
                                final Consumer<TimeUnit> bindTime, final LongConsumer stampPosition)
            throws IOException, NoSuchAlgorithmException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(directory.resolve("replay.bin"))))) {
            require(in.readInt() == 0x4f455231, "unknown replay format");
            final long start = in.readLong();
            final long end = in.readLong();
            final TimeUnit unit = switch (in.readUnsignedByte()) {
                case 1 -> TimeUnit.MILLISECONDS;
                case 2 -> TimeUnit.MICROSECONDS;
                case 3 -> TimeUnit.NANOSECONDS;
                default -> throw new IOException("unknown clock unit");
            };
            final int count = in.readInt();
            require(start > 0 && end > start && count > 0 && count <= end - start, "invalid replay bounds");
            final byte[] expected = new byte[32];
            in.readFully(expected);
            bindTime.accept(unit);
            final byte[] bytes = Files.readAllBytes(directory.resolve("snapshot.bin"));
            engine.restore(new UnsafeBuffer(bytes), bytes.length);
            stampPosition.accept(start);
            long previous = start;
            for (int i = 0; i < count; i++) {
                final int kind = in.readUnsignedByte();
                final long position = in.readLong();
                final long timestamp = in.readLong();
                final long id = in.readLong();
                final int length = in.readInt();
                require(position > previous && position <= end && timestamp >= 0, "invalid replay position or time");
                require(length >= 0 && length <= 16 * 1024 * 1024, "invalid callback length");
                final byte[] payload = new byte[length];
                in.readFully(payload);
                switch (kind) {
                    case 1 -> {
                        require(length > 0, "missing principal");
                        engine.onSessionOpen(id, position, timestamp, payload);
                    }
                    case 2 -> {
                        require(length == 1, "invalid close");
                        final CloseReason reason = CloseReason.get(payload[0] & 255);
                        require(reason != CloseReason.NULL_VAL, "missing close reason");
                        engine.onSessionClose(id, position, timestamp, reason);
                    }
                    case 3 -> {
                        require(length >= 8, "short SBE header");
                        engine.onSessionMessage(id, position, timestamp, new UnsafeBuffer(payload), 0, length);
                    }
                    case 4 -> {
                        require(length == 0, "invalid timer");
                        engine.onTimerEvent(id, position, timestamp);
                    }
                    case 5 -> {
                        require(length == Integer.BYTES, "invalid term: no leader app version");
                        engine.onNewLeadershipTermEvent(id, position, timestamp, unit,
                                java.nio.ByteBuffer.wrap(payload).getInt());
                    }
                    default -> throw new IOException("unknown callback");
                }
                previous = position;
            }
            require(previous == end && in.read() == -1, "replay boundary mismatch");
            final var restored = new ExpandableArrayBuffer();
            final int length = engine.serialize(restored);
            final var digest = MessageDigest.getInstance("SHA-256");
            digest.update(restored.byteArray(), 0, length);
            final byte[] actual = digest.digest();
            require(MessageDigest.isEqual(expected, actual), "terminal state mismatch");
            return new OfflineReplay(start, end, count, HexFormat.of().formatHex(actual));
        }
    }

    private static void require(final boolean condition, final String message) throws IOException {
        if (!condition) {
            throw new IOException(message);
        }
    }
}

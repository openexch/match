// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.EngineConfigState;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.SleepingMillisIdleStrategy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Writes {@value #FILE_NAME} into this member's cluster directory: the replicated engine config this member
 * applied, as one JSON object, for readers outside the cluster (an operator tool, a monitoring agent) that have
 * read-only access to the directory and no cluster session.
 *
 * <p><b>Threads.</b> The service thread only builds an immutable {@link Status} (on a FRESH or BUMP EngineConfig
 * and after a config-bearing snapshot load, never on order traffic) and hands it over with one reference store
 * ({@link #submit}); the latest value wins. This writer's own thread renders the JSON and does every byte of file
 * I/O. Nothing in the cluster reads the file back: no replicated state, no reply and no snapshot depends on it.</p>
 *
 * <p><b>Atomic replace.</b> The JSON goes to {@value #TMP_NAME}, which is fsynced, then renamed over
 * {@value #FILE_NAME}, then the directory is fsynced. A reader sees the previous complete file or the new
 * complete file, never a partial one.</p>
 *
 * <p><b>Failures.</b> A failed write is logged and counted ({@link #failureCount()}, exported as
 * {@code match_config_status_write_failures_total}); nothing leaves the writer thread and the next submitted value
 * is written as usual.</p>
 */
final class ConfigStatusWriter implements Agent, AutoCloseable {

    static final String FILE_NAME = "config-status.json";
    static final String TMP_NAME = FILE_NAME + ".tmp";
    static final String FORMAT = "oe-config-status/1";
    static final String ENGINE = "match";

    /** Largest integer written as a JSON number; larger magnitudes are written as strings (2^53). */
    static final long MAX_JSON_SAFE_INTEGER = 1L << 53;

    private static final Set<PosixFilePermission> MODE_0644 = PosixFilePermissions.fromString("rw-r--r--");

    /**
     * One applied config of this member, immutable. {@code appliedAt} and {@code logPosition} are those of the
     * log entry that applied it; both are null when this member installed the config from a snapshot, which does
     * not carry them.
     */
    record Status(int member, String build, EngineConfigState config, Long appliedAt, Long logPosition) {

        /** The file's bytes, with {@code writtenAt} the wall time of the write (epoch microseconds). */
        byte[] toJson(final long writtenAtMicros) {
            final StringBuilder sb = new StringBuilder(512);
            sb.append('{');
            str(sb, "format", FORMAT).append(',');
            str(sb, "engine", ENGINE).append(',');
            num(sb, "member", member).append(',');
            str(sb, "build", build).append(',');
            num(sb, "genesisId", config.genesisId).append(',');
            num(sb, "configVersion", config.configVersion).append(',');
            num(sb, "appliedAt", appliedAt).append(',');
            num(sb, "logPosition", logPosition).append(',');
            num(sb, "writtenAt", writtenAtMicros).append(',');
            str(sb, "impl", config.impl).append(',');
            num(sb, "bookCapacity", config.bookCapacity).append(',');
            num(sb, "maxMatchesPerOrder", config.maxMatchesPerOrder).append(',');
            num(sb, "maxOrdersPerLevel", config.maxOrdersPerLevel).append(',');
            num(sb, "behaviorVersion", config.behaviorVersion).append(',');
            num(sb, "commandLedgerCapacity", config.commandLedgerCapacity).append(',');
            num(sb, "maxWireVersion", config.maxWireVersion).append(',');
            sb.append("\"markets\":[");
            // EngineConfigState.of keeps the markets sorted ascending by marketId.
            for (int i = 0; i < config.markets.length; i++) {
                final EngineConfigState.MarketDef m = config.markets[i];
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('{');
                num(sb, "marketId", m.marketId).append(',');
                str(sb, "symbol", m.symbol).append(',');
                num(sb, "tickSize", m.tickSize).append(',');
                num(sb, "minPrice", m.minPrice).append(',');
                num(sb, "maxPrice", m.maxPrice);
                sb.append('}');
            }
            sb.append("]}\n");
            return sb.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    /** The file operation, a seam so tests can make the disk fail. */
    interface Sink {
        void write(Path dir, byte[] bytes) throws IOException;
    }

    /** Production sink: tmp file, fsync, rename over the file, fsync the directory. */
    static final Sink ATOMIC_FILE = ConfigStatusWriter::atomicWrite;

    static void atomicWrite(final Path dir, final byte[] bytes) throws IOException {
        final Path tmp = dir.resolve(TMP_NAME);
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            final ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        }
        try {
            Files.setPosixFilePermissions(tmp, MODE_0644); // independent of the process umask
        } catch (final UnsupportedOperationException notPosix) {
            // a non-POSIX file system keeps its default mode
        }
        Files.move(tmp, dir.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
            d.force(true);
        } catch (final AccessDeniedException | UnsupportedOperationException noDirSync) {
            // a platform that cannot open a directory for sync: the rename stands, durability is the file system's
        }
    }

    private final Path dir;
    private final Sink sink;
    private final AtomicReference<Status> pending = new AtomicReference<>();
    private volatile AgentRunner runner;

    // Written on the writer thread only, read by /metrics.
    private volatile long writeCount;
    private volatile long failureCount;
    private volatile String lastError;

    ConfigStatusWriter(final Path dir, final Sink sink) {
        this.dir = dir;
        this.sink = sink;
    }

    /** Start the writer thread. */
    ConfigStatusWriter start() {
        final ErrorHandler onError = t -> {
            failureCount++;
            System.err.println("[CONFIG-STATUS] writer error: " + t);
        };
        final AgentRunner r = new AgentRunner(new SleepingMillisIdleStrategy(20), onError, null, this);
        runner = r;
        AgentRunner.startOnThread(r);
        return this;
    }

    /**
     * Service thread: hand the latest status to the writer. One reference store, no I/O, never blocks, never
     * throws; a value not yet written is replaced (latest value wins).
     */
    void submit(final Status status) {
        pending.set(status);
    }

    @Override
    public int doWork() {
        final Status status = pending.getAndSet(null);
        if (status == null) {
            return 0;
        }
        write(status);
        return 1;
    }

    private void write(final Status status) {
        try {
            sink.write(dir, status.toJson(nowMicros()));
            writeCount++;
        } catch (final Throwable t) {
            final long n = ++failureCount;
            lastError = t.toString();
            if (n == 1 || n % 100 == 0) {
                System.err.println("[CONFIG-STATUS] could not write " + dir.resolve(FILE_NAME) + " (failures=" + n
                        + "): " + t + "; nothing in the cluster depends on this file");
            }
        }
    }

    private static long nowMicros() {
        final java.time.Instant now = java.time.Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }

    @Override
    public void onClose() {
        // the last value handed over before the stop is still written
        final Status status = pending.getAndSet(null);
        if (status != null) {
            write(status);
        }
    }

    @Override
    public String roleName() {
        return "match-config-status-writer";
    }

    /** Files written. */
    long writeCount() {
        return writeCount;
    }

    /** Writes that failed (match_config_status_write_failures_total). */
    long failureCount() {
        return failureCount;
    }

    /** The last write failure, or null. */
    String lastError() {
        return lastError;
    }

    @Override
    public void close() {
        final AgentRunner r = runner;
        if (r != null) {
            runner = null;
            r.close();
        }
    }

    // ---- JSON ----

    private static StringBuilder num(final StringBuilder sb, final String key, final Long value) {
        if (value == null) {
            return sb.append('"').append(key).append("\":null");
        }
        return num(sb, key, value.longValue());
    }

    private static StringBuilder num(final StringBuilder sb, final String key, final long value) {
        sb.append('"').append(key).append("\":");
        if (value > MAX_JSON_SAFE_INTEGER || value < -MAX_JSON_SAFE_INTEGER) {
            return sb.append('"').append(value).append('"');
        }
        return sb.append(value);
    }

    private static StringBuilder str(final StringBuilder sb, final String key, final String value) {
        sb.append('"').append(key).append("\":");
        if (value == null) {
            return sb.append("null");
        }
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7E) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"');
    }
}

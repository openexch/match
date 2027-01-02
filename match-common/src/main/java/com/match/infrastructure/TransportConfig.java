// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import io.aeron.CommonContext;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.SleepingMillisIdleStrategy;

import java.util.function.Supplier;

/**
 * Transport-layer configuration for the Aeron media driver and channels.
 *
 * All values are read env-var-first with a system-property fallback, following the
 * convention established in AeronCluster (CLUSTER_ADDRESSES / cluster.addresses etc.).
 *
 * The Java code is deliberately agnostic to HOW packets reach the wire: in EXTERNAL
 * driver mode the media driver runs as a separate process (optionally wrapped in
 * Onload/VMA via LD_PRELOAD for kernel bypass) and this JVM only talks to it over
 * shared-memory IPC through {@link #aeronDir(int)}. Nothing here may assume kernel
 * sockets vs bypass.
 *
 * | Env var                | System property        | Default                          |
 * |------------------------|------------------------|----------------------------------|
 * | TRANSPORT_DRIVER_MODE  | transport.driver.mode  | embedded                         |
 * | TRANSPORT_IDLE_MODE    | transport.idle.mode    | busy_spin                        |
 * | TRANSPORT_DRIVER_THREADING | transport.driver.threading | dedicated                 |
 * | AERON_DIR              | aeron.driver.dir       | &lt;aeron-default&gt;-&lt;nodeId&gt;-driver  |
 * | TRANSPORT_MTU          | transport.mtu          | 8192                             |
 * | TRANSPORT_TERM_LENGTH  | transport.term.length  | 16m                              |
 * | TRANSPORT_LOG_TERM_LENGTH | transport.log.term.length | 64m                       |
 * | TRANSPORT_LOG_RCV_WINDOW | transport.log.rcv.window | min(16m, log term / 2)      |
 * | TRANSPORT_LOG_SO_RCVBUF | transport.log.so.rcvbuf  | 16m                          |
 * | TRANSPORT_LOG_SO_SNDBUF | transport.log.so.sndbuf  | 16m                          |
 *
 * The external driver wait (TRANSPORT_EXTERNAL_DRIVER_TIMEOUT_MS) and the process lifecycle bounds
 * (ENGINE_SHUTDOWN_TIMEOUT_MS, ENGINE_FATAL_EXIT_GRACE_MS), all required with no default, are read by cluster-kit's
 * EngineLifecycle, the code both engines share.
 */
public final class TransportConfig {

    /** How the Aeron media driver is provided to this JVM. */
    public enum DriverMode {
        /** Media driver runs as a separate process; connect via shared-memory IPC (prod). */
        EXTERNAL,
        /** Media driver is launched inside this JVM (dev / single-process convenience). */
        EMBEDDED
    }

    /** Idle strategy profile for driver-facing agents (consensus, containers, embedded driver). */
    public enum IdleMode {
        /** Lowest latency, burns a core per agent (prod on isolated cores). */
        BUSY_SPIN,
        /** Spin, then yield, then park (dev laptops, CI). */
        BACKOFF,
        /** Park ~1ms every idle, no spin phase: ~0% CPU when quiet, ~1ms added latency.
         *  For resource-constrained hosts (cloud demo boxes) where burning cores idling
         *  is the problem, not tail latency. */
        SLEEP
    }

    /**
     * Media-driver / archive threading mode. DEDICATED runs a separate thread per agent
     * (conductor/sender/receiver) for lowest latency but spins up to 3 cores per node;
     * SHARED collapses them onto one thread (a fraction of the cores) for constrained
     * hosts; SHARED_NETWORK keeps the conductor separate from a shared sender/receiver.
     */
    public enum DriverThreading {
        DEDICATED,
        SHARED,
        SHARED_NETWORK
    }

    private TransportConfig() {}

    /**
     * Driver mode for this process. Defaults to EMBEDDED so existing deployments are
     * unaffected until they opt in with TRANSPORT_DRIVER_MODE=external.
     *
     * @return the configured driver mode.
     */
    public static DriverMode driverMode() {
        final String value = envOrProp("TRANSPORT_DRIVER_MODE", "transport.driver.mode", "embedded");
        try {
            return DriverMode.valueOf(value.trim().toUpperCase());
        } catch (final IllegalArgumentException e) {
            // A typo silently falling back to the wrong mode would be far worse than failing fast.
            throw new IllegalArgumentException(
                    "Invalid TRANSPORT_DRIVER_MODE/transport.driver.mode '" + value +
                    "' (expected external|embedded)");
        }
    }

    /**
     * Idle strategy profile. Defaults to BUSY_SPIN (today's behavior on pinned cores).
     *
     * @return the configured idle mode.
     */
    public static IdleMode idleMode() {
        final String value = envOrProp("TRANSPORT_IDLE_MODE", "transport.idle.mode", "busy_spin");
        try {
            return IdleMode.valueOf(value.trim().toUpperCase());
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid TRANSPORT_IDLE_MODE/transport.idle.mode '" + value +
                    "' (expected busy_spin|backoff|sleep)");
        }
    }

    /**
     * Media-driver / archive threading mode. Defaults to DEDICATED (today's ultra-low-latency
     * behavior). Opt in to SHARED / SHARED_NETWORK on constrained hosts.
     *
     * @return the configured driver threading mode.
     */
    public static DriverThreading driverThreadingMode() {
        final String value = envOrProp("TRANSPORT_DRIVER_THREADING", "transport.driver.threading", "dedicated");
        try {
            return DriverThreading.valueOf(value.trim().toUpperCase());
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid TRANSPORT_DRIVER_THREADING/transport.driver.threading '" + value +
                    "' (expected dedicated|shared|shared_network)");
        }
    }

    /**
     * Supplier of idle strategies matching {@link #idleMode()}. A supplier because every
     * Aeron agent (consensus module, service containers, driver threads in embedded mode)
     * needs its own instance.
     *
     * @return idle strategy supplier.
     */
    public static Supplier<IdleStrategy> idleStrategySupplier() {
        return idleStrategySupplier(BackoffIdleStrategy::new);
    }

    /**
     * As {@link #idleStrategySupplier()}, for the member archive: with {@code backoff} it waits as Aeron's own default
     * does.
     *
     * @return idle strategy supplier.
     */
    public static Supplier<IdleStrategy> archiveIdleStrategySupplier() {
        return idleStrategySupplier(() -> new BackoffIdleStrategy(10, 20, 1_000, 1_000_000));
    }

    private static Supplier<IdleStrategy> idleStrategySupplier(final Supplier<IdleStrategy> backoff) {
        switch (idleMode()) {
            case BUSY_SPIN:
                return BusySpinIdleStrategy::new;
            case SLEEP:
                return () -> new SleepingMillisIdleStrategy(1);
            case BACKOFF:
            default:
                return backoff;
        }
    }

    /**
     * The aeron.dir this process should use to reach its media driver. The default matches
     * ClusterConfig's embedded-driver naming (/dev/shm/aeron-&lt;user&gt;-&lt;nodeId&gt;-driver), so
     * EXTERNAL and EMBEDDED modes share one layout.
     *
     * @param nodeId cluster member id used in the default directory name.
     * @return aeron directory path.
     */
    public static String aeronDir(final int nodeId) {
        return envOrProp("AERON_DIR", "aeron.driver.dir",
                CommonContext.getAeronDirectoryName() + "-" + nodeId + "-driver");
    }

    /**
     * Channel MTU. Default 8192 preserves current behavior; requires loopback or jumbo
     * frames end-to-end (see the warning in AeronCluster).
     *
     * @return MTU in bytes.
     */
    public static int mtuLength() {
        return Integer.parseInt(envOrProp("TRANSPORT_MTU", "transport.mtu", "8192"));
    }

    /**
     * Term buffer length for UDP channels, in Aeron URI syntax (e.g. "16m").
     *
     * @return term length string.
     */
    public static String termLength() {
        return envOrProp("TRANSPORT_TERM_LENGTH", "transport.term.length", "16m");
    }

    /**
     * Term buffer length for the cluster LOG channel (consensus log fan-out and
     * follower catch-up replay), in Aeron URI syntax. Separate from
     * {@link #termLength()} because the log channel never goes through
     * {@link #udpChannel(String)}: without an explicit override, Aeron's own
     * LOG_CHANNEL_DEFAULT (term-length=64m) applies regardless of
     * TRANSPORT_TERM_LENGTH, and every catch-up replay maps and zero-faults a
     * fresh non-sparse 3-term buffer — 192MB at 64m — which starves small
     * hosts during elections (oms#73). The default preserves prod behavior.
     *
     * @return log channel term length string.
     */
    public static String logTermLength() {
        return envOrProp("TRANSPORT_LOG_TERM_LENGTH", "transport.log.term.length", "64m");
    }

    /**
     * Term buffer length for the cluster SNAPSHOT channel (aeron:ipc), in Aeron
     * URI syntax. Separate from {@link #logTermLength()} because a snapshot
     * publication opens a fresh non-sparse 3-term buffer every cycle: at the old
     * hardcoded 64m that is a 192MB allocation in /dev/shm per snapshot, which on
     * a co-located box (two clusters sharing one tmpfs) exhausts the archive and
     * fails the snapshot with StorageSpaceException — so nothing prunes and the
     * log grows without bound. Snapshots are ~6MB, so a small term is ample; the
     * 64m default preserves the historical value for hosts that never set it.
     *
     * @return snapshot channel term length string.
     */
    public static String snapshotTermLength() {
        return envOrProp("TRANSPORT_SNAPSHOT_TERM_LENGTH", "transport.snapshot.term.length", "64m");
    }

    /**
     * Term buffer length for the settlement journal publication (aeron:ipc), in Aeron URI
     * syntax. Journal records are encoded into a 256-byte scratch buffer and offered one per
     * call, so the term only sets how far the writer may run ahead of the recorder. The cost is
     * on the recording ME node: the publication and every Archive replay of it (bridge, execution
     * projector, any other reader, plus a crashed reader's replay until the archive closes it)
     * each map 3 terms in /dev/shm, 192MB apiece at 64m. The 64m default preserves the
     * historical value for hosts that never set it.
     *
     * @return settlement journal channel term length string.
     */
    public static String journalTermLength() {
        return envOrProp("TRANSPORT_JOURNAL_TERM_LENGTH", "transport.journal.term.length", "64m");
    }

    /**
     * Segment file length of the settlement journal's archive, in bytes. Journal retention deletes whole segments
     * and keeps two whole segments below the head of the active recording, so this is the unit of what a member
     * reclaims and three times this is about what it keeps once its readers are at the head. A power of two from
     * 64k to 1g, and not below {@link #journalTermLength()} (a recording's segment is never smaller than its term).
     *
     * @return the segment file length in bytes
     * @throws IllegalArgumentException naming a value that is malformed, out of range or below the term length
     */
    public static int journalSegmentLength() {
        final String raw = envOrProp("TRANSPORT_JOURNAL_SEGMENT_LENGTH", "transport.journal.segment.length", "64m");
        final String name = "TRANSPORT_JOURNAL_SEGMENT_LENGTH/transport.journal.segment.length";
        final long segment;
        final long term;
        try {
            segment = org.agrona.SystemUtil.parseSize(name, raw.trim());
            term = org.agrona.SystemUtil.parseSize("TRANSPORT_JOURNAL_TERM_LENGTH", journalTermLength().trim());
        } catch (final RuntimeException e) {
            throw new IllegalArgumentException(name + " '" + raw + "' and TRANSPORT_JOURNAL_TERM_LENGTH '"
                    + journalTermLength() + "' must be sizes (64k, 4m, 1g): " + e.getMessage());
        }
        if (segment < 64 * 1024 || segment > 1024 * 1024 * 1024 || Long.bitCount(segment) != 1) {
            throw new IllegalArgumentException(name + " must be a power of two in 64k..1g, got '" + raw + "'");
        }
        if (segment < term) {
            throw new IllegalArgumentException(name + " '" + raw + "' is below TRANSPORT_JOURNAL_TERM_LENGTH '"
                    + journalTermLength() + "': a recording's segment is never smaller than its term");
        }
        return (int) segment;
    }

    /**
     * Build a UDP channel URI with the configured term-length and MTU applied
     * consistently. Accepts a base with or without existing URI params, e.g.
     * "aeron:udp" or "aeron:udp?endpoint=host:port".
     *
     * @param base channel URI to extend.
     * @return channel URI with transport params appended.
     */
    public static String udpChannel(final String base) {
        final StringBuilder sb = new StringBuilder(base);
        sb.append(base.indexOf('?') >= 0 ? '|' : '?');
        sb.append("term-length=").append(termLength());
        sb.append("|mtu=").append(mtuLength());
        return sb.toString();
    }

    /** {@code TRANSPORT_LOG_TERM_LENGTH}: the log channel's {@code term-length}. */
    public static final String LOG_TERM_LENGTH = "TRANSPORT_LOG_TERM_LENGTH";
    /** {@code TRANSPORT_LOG_RCV_WINDOW}: the log channel's {@code rcv-wnd}. */
    public static final String LOG_RCV_WINDOW = "TRANSPORT_LOG_RCV_WINDOW";
    /** {@code TRANSPORT_LOG_SO_RCVBUF}: the log channel's {@code so-rcvbuf}. */
    public static final String LOG_SO_RCVBUF = "TRANSPORT_LOG_SO_RCVBUF";
    /** {@code TRANSPORT_LOG_SO_SNDBUF}: the log channel's {@code so-sndbuf}. */
    public static final String LOG_SO_SNDBUF = "TRANSPORT_LOG_SO_SNDBUF";
    /** The cap of the derived window: an unset window is {@code min(16m, term / 2)}. */
    public static final String DEFAULT_LOG_RCV_WINDOW = "16m";
    public static final long MAX_DERIVED_LOG_WINDOW = 16L * 1024 * 1024;
    public static final String DEFAULT_LOG_SO_BUF = "16m";
    public static final long MIN_LOG_WINDOW = 64 * 1024;
    public static final long MIN_LOG_SO_BUF = 64 * 1024;
    public static final long MAX_LOG_SO_BUF = 1024L * 1024 * 1024;

    /**
     * The log channel's transport settings, parsed and checked once at boot in every mode (the log channel is the same
     * channel in every snapshot mode). The window and both socket buffers are URI parameters of the log channel, so
     * they govern that channel under an embedded driver and under an external aeronmd alike (a URI value overrides the
     * driver context's default for that channel only); every other channel keeps the driver's own values.
     *
     * <p>An unset (or blank) {@code TRANSPORT_LOG_RCV_WINDOW} derives {@code min(16m, term-length / 2)}, rendered as
     * Aeron accepts it ({@code 8m}, {@code 512k}, or bytes) and named by {@link #windowLine()} in the boot guard's
     * line; an explicit value is taken as given and never changed.</p>
     *
     * <p>Refused at boot: a size that does not parse; {@code rcv-wnd} below 64k or above {@code term-length / 2}
     * (Aeron would clamp the window to half the term silently); a term below 128k when the window is derived (no legal
     * window); a socket buffer outside [64k, 1g]; {@code so-rcvbuf} below {@code rcv-wnd} (Aeron refuses that too, but
     * late, at the subscription inside the follower's election). The kernel's grant of the two buffers is a separate
     * boot probe ({@code SocketBufferProbe}).</p>
     */
    public record LogTransport(String termLengthText, long termLength, String rcvWindowText, long rcvWindow,
                               String soRcvbufText, long soRcvbuf, String soSndbufText, long soSndbuf,
                               boolean rcvWindowDerived) {

        /** The window as the boot line names it: {@code rcv-wnd <w> derived (min(16m, term/2) of <t>)} or {@code set}. */
        public String windowLine() {
            return rcvWindowDerived
                    ? "rcv-wnd " + rcvWindowText + " derived (min(16m, term/2) of " + termLengthText + ")"
                    : "rcv-wnd " + rcvWindowText + " set";
        }

        /** The log channel URI: {@code aeron:udp?term-length=<t>|rcv-wnd=<w>|so-rcvbuf=<r>|so-sndbuf=<s>}. */
        public String uri() {
            return "aeron:udp?term-length=" + termLengthText + "|rcv-wnd=" + rcvWindowText + "|so-rcvbuf="
                    + soRcvbufText + "|so-sndbuf=" + soSndbufText;
        }

        /** The receiver window the log image gets: {@code rcv-wnd} (already checked to be at most term / 2). */
        public long receiverWindow() {
            return rcvWindow;
        }

        /**
         * @param env the setting's raw text by its env name, null when unset
         * @throws IllegalArgumentException with the refusal text (no host prefix)
         */
        public static LogTransport parse(final java.util.function.Function<String, String> env) {
            final String term = text(env, LOG_TERM_LENGTH, "64m");
            final String rcv = text(env, LOG_SO_RCVBUF, DEFAULT_LOG_SO_BUF);
            final String snd = text(env, LOG_SO_SNDBUF, DEFAULT_LOG_SO_BUF);
            final long t = size(LOG_TERM_LENGTH, term);
            final boolean derived = text(env, LOG_RCV_WINDOW, null) == null;
            final String window;
            final long w;
            if (derived) {
                w = Math.min(MAX_DERIVED_LOG_WINDOW, t / 2);
                if (w < MIN_LOG_WINDOW) {
                    throw new IllegalArgumentException(LOG_TERM_LENGTH + " " + term + " too small for a 64k receive"
                            + " window");
                }
                window = sizeText(w);
            } else {
                window = text(env, LOG_RCV_WINDOW, null);
                w = size(LOG_RCV_WINDOW, window);
            }
            final long r = size(LOG_SO_RCVBUF, rcv);
            final long s = size(LOG_SO_SNDBUF, snd);
            if (w < MIN_LOG_WINDOW) {
                throw new IllegalArgumentException(LOG_RCV_WINDOW + " " + window + " below 64k (" + MIN_LOG_WINDOW
                        + " B)");
            }
            if (w > t / 2) {
                throw new IllegalArgumentException(LOG_RCV_WINDOW + " " + window + " above " + LOG_TERM_LENGTH + "/2 ("
                        + term + "/2): Aeron would clamp it silently");
            }
            bufferRange(LOG_SO_RCVBUF, rcv, r);
            bufferRange(LOG_SO_SNDBUF, snd, s);
            if (r < w) {
                throw new IllegalArgumentException(LOG_SO_RCVBUF + " " + rcv + " below " + LOG_RCV_WINDOW + " " + window
                        + ": Aeron refuses this inside the follower's election (SubscriptionParams); set so-rcvbuf >="
                        + " rcv-wnd");
            }
            return new LogTransport(term, t, window, w, rcv, r, snd, s, derived);
        }

        /** {@code bytes} as Aeron's size syntax accepts it: {@code <n>m}, {@code <n>k}, or plain bytes. */
        static String sizeText(final long bytes) {
            if (bytes % (1024L * 1024) == 0) {
                return bytes / (1024L * 1024) + "m";
            }
            if (bytes % 1024 == 0) {
                return bytes / 1024 + "k";
            }
            return Long.toString(bytes);
        }

        /** This process's settings (env first, then the system property, else the default). */
        public static LogTransport fromEnv() {
            return parse(TransportConfig::settingFromEnv);
        }

        private static String text(final java.util.function.Function<String, String> env, final String name,
                                   final String dflt) {
            final String v = env.apply(name);
            return v == null || v.isBlank() ? dflt : v.trim();
        }

        private static void bufferRange(final String name, final String text, final long v) {
            if (v < MIN_LOG_SO_BUF || v > MAX_LOG_SO_BUF) {
                throw new IllegalArgumentException(name + " " + text + " outside [64k, 1g]");
            }
        }
    }

    /** {@code TRANSPORT_DRIVER_CLIENT_LIVENESS_MS}: the embedded driver's client liveness timeout. */
    public static final String DRIVER_CLIENT_LIVENESS_MS = "TRANSPORT_DRIVER_CLIENT_LIVENESS_MS";
    /** {@code TRANSPORT_DRIVER_PUBLICATION_UNBLOCK_MS}: the embedded driver's publication unblock timeout. */
    public static final String DRIVER_PUBLICATION_UNBLOCK_MS = "TRANSPORT_DRIVER_PUBLICATION_UNBLOCK_MS";

    /**
     * The embedded driver's two client timeouts (external mode: the aeronmd's {@code aeron.client.liveness.timeout} and
     * {@code aeron.publication.unblock.timeout}). {@code clientLivenessMs} is also the longest whole-process pause a
     * node survives: after a longer stall its own Aeron clients close themselves and the node exits 1.
     */
    public record DriverTimeouts(long clientLivenessMs, long publicationUnblockMs) {
        public static final long DEFAULT_CLIENT_LIVENESS_MS = 5_000;
        public static final long DEFAULT_PUBLICATION_UNBLOCK_MS = 10_000;

        /** The defaults: 5000 and 10000 ms. */
        public static DriverTimeouts defaults() {
            return new DriverTimeouts(DEFAULT_CLIENT_LIVENESS_MS, DEFAULT_PUBLICATION_UNBLOCK_MS);
        }

        /** From the environment, then the {@code transport.driver.*} system properties. */
        public static DriverTimeouts fromEnv() {
            return parse(name -> envOrProp(name, name.toLowerCase(java.util.Locale.ROOT).replace('_', '.'), null));
        }

        /**
         * {@code TRANSPORT_DRIVER_CLIENT_LIVENESS_MS} (default 5000, 1000..600000) and
         * {@code TRANSPORT_DRIVER_PUBLICATION_UNBLOCK_MS} (default 10000, 2000..1200000, above the liveness).
         *
         * @throws IllegalArgumentException naming the setting, its range or the liveness it must exceed
         */
        public static DriverTimeouts parse(final java.util.function.Function<String, String> env) {
            final long liveness = millis(env, DRIVER_CLIENT_LIVENESS_MS, DEFAULT_CLIENT_LIVENESS_MS, 1_000, 600_000);
            final long unblock = millis(env, DRIVER_PUBLICATION_UNBLOCK_MS, DEFAULT_PUBLICATION_UNBLOCK_MS, 2_000,
                    1_200_000);
            if (unblock <= liveness) {
                throw new IllegalArgumentException(DRIVER_PUBLICATION_UNBLOCK_MS + " " + unblock + " must exceed "
                        + DRIVER_CLIENT_LIVENESS_MS + " " + liveness + " (Aeron refuses the driver otherwise)");
            }
            return new DriverTimeouts(liveness, unblock);
        }

        private static long millis(final java.util.function.Function<String, String> env, final String name,
                                   final long defaultMs, final long min, final long max) {
            final String v = env.apply(name);
            if (v == null || v.isBlank()) {
                return defaultMs;
            }
            final long ms;
            try {
                ms = Long.parseLong(v.trim());
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException(name + " is not an integer: " + v.trim());
            }
            if (ms < min || ms > max) {
                throw new IllegalArgumentException(name + " must be " + min + ".." + max + " ms: " + ms);
            }
            return ms;
        }
    }

    private static long size(final String name, final String text) {
        try {
            return org.agrona.SystemUtil.parseSize(name, text);
        } catch (final RuntimeException e) {
            throw new IllegalArgumentException(name + " '" + text + "' is not a size (expected <n>, <n>k, <n>m or <n>g)");
        }
    }

    /** A transport setting by its env name: env first, then {@code transport.<lower dotted>}, null when unset. */
    public static String settingFromEnv(final String envName) {
        final String prop = envName.toLowerCase(java.util.Locale.ROOT).replace('_', '.');
        final String v = envOrProp(envName, prop, null);
        return v == null || v.isEmpty() ? null : v;
    }

    private static String envOrProp(final String envName, final String propName, final String defaultValue) {
        final String env = System.getenv(envName);
        if (env != null && !env.isEmpty()) {
            return env;
        }
        return System.getProperty(propName, defaultValue);
    }
}

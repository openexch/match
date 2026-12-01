// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.Logger;
import com.match.infrastructure.TransportConfig;
import com.match.infrastructure.TransportConfig.DriverMode;
import io.aeron.archive.Archive;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.service.ClusteredServiceContainer;
import com.openexchange.cluster.EngineLifecycle;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.SystemEpochClock;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.match.infrastructure.InfrastructureConstants.SESSION_TIMEOUT_NS;
import static java.lang.Integer.parseInt;

public class AeronCluster {
    private static final Logger log = Logger.getLogger(AeronCluster.class);
    /** Counts errors surfaced by the Aeron error handler. Exposed for monitoring. */
    public static final AtomicLong AERON_ERROR_COUNT = new AtomicLong();
    /** Exit status of the hot-loop fail-fast (distinct from the lifecycle's fatal 1). */
    static final int EXIT_HOT_LOOP = 2;

    // P1.3 (match#35): fail-fast on the archive-replay hot-loop. The 2026-07-02
    // and 2026-07-04 incidents each threw the IDENTICAL ArchiveException thousands
    // of times ("replayPosition ... does not point to a valid frame") while the
    // node sat wedged forever. No healthy scenario repeats the exact same error
    // this many times in a row — exit loudly so the operator (and the process
    // manager's crash accounting) sees a broken node instead of a silent spinner.
    private static final int IDENTICAL_ERROR_EXIT_THRESHOLD = 200;
    private static final java.util.concurrent.atomic.AtomicReference<String> LAST_ERROR_SIGNATURE =
            new java.util.concurrent.atomic.AtomicReference<>("");
    private static final AtomicLong IDENTICAL_ERROR_COUNT = new AtomicLong();

    /**
     * Runs the node until it stops, then exits through the kit's {@link EngineLifecycle} (the same code
     * the core runs): a fatal fault or a failed start exits non-zero, SIGTERM closes within
     * {@code ENGINE_SHUTDOWN_TIMEOUT_MS}, a cluster termination exits 0. Never returns normally while the node is
     * running.
     */
    public AeronCluster() {
        // Every line of this process starts with its time (ISO-8601, UTC, milliseconds), whoever writes it: the
        // logger, the [TAG] lines on System.out and System.err, a library.
        com.openexchange.cluster.LogTimestamps.install();
        // A fault goes to the log at ERROR; that a watchdog was armed is information.
        final EngineLifecycle lifecycle = EngineLifecycle.install("Match Engine node", msg -> log.error(msg),
                msg -> log.status(msg));
        try {
            run(lifecycle);
        } catch (final Throwable t) {
            if (t instanceof com.openexchange.cluster.ArchiveBoot.Refused refused) {
                // An archive refusal (a setting of the profile, or what is on disk): exit 78 with its one line,
                // reason and manual step. Nothing on disk was changed.
                lifecycle.fatal(refused.exitCode(), refused.line());
            }
            if (t instanceof com.openexchange.cluster.time.ClusterTimeUnitSetting.Refused refused) {
                // CLUSTER_TIME_UNIT absent, misspelled or unsupported, or -Daeron.cluster.clock set: exit 78, which
                // the units never restart; the recovery is to set it to the profile's unit.
                lifecycle.fatal(refused.exitCode(), refused.getMessage());
            }
            if (t instanceof ClusterConfig.SettingRefusedException refused) {
                // A removed setting (S4 R-C3): exit 78, which the units never restart. The first recorded
                // stop wins, so startupFailed below prints the trace and keeps 78.
                lifecycle.fatal(EngineLifecycle.EXIT_CONFIG, refused.getMessage());
            }
            lifecycle.startupFailed(t);
            return;
        }
        lifecycle.finish();
    }

    private static void run(final EngineLifecycle lifecycle) {
        final int portBase = getBasePort();
        final int nodeId = getClusterNode();
        final String hosts = getClusterAddresses();

        final List<String> hostAddresses = List.of(hosts.split(","));
        final AppClusteredService appService = new AppClusteredService();
        final ClusterConfig clusterConfig = ClusterConfig.create(nodeId, hostAddresses, hostAddresses, portBase,
                appService);

        // Settlement journal (dark unless SETTLEMENT_JOURNAL_ENABLED): the ring is armed on the
        // event publisher NOW so the service thread journals from the first command; the journal
        // archive + writer thread start inside the launch path once the media driver is up.
        final com.match.infrastructure.journal.SettlementJournalRuntime journalRuntime =
                com.match.infrastructure.journal.SettlementJournalRuntime.createIfEnabled(nodeId, portBase);
        if (journalRuntime != null) {
            appService.setSettlementJournal(journalRuntime.journal());
            appService.settlementJournalArchive(journalRuntime::archiveClientContext);
        }
        // The journal retention settings (JOURNAL_RETENTION_SETTLEMENT, its required readers, the poll, the pass
        // budget and the two alarm bounds): a bad value, or a mode other than off on a node that writes no journal,
        // refuses the start here, before anything is launched.
        com.match.infrastructure.journal.MatchJournalProfiles.checkBoot(journalRuntime != null);

        clusterConfig.baseDir(getBaseDir(nodeId));
        // RETENTION_OFFBOX=off with an off-box watermark file in the cluster directory refuses the start (the
        // lifecycle prints the line and exits 1): a setting that was lost must not turn a bounded purge into an
        // unbounded one.
        com.openexchange.cluster.OffBoxWatermark.checkBoot(clusterConfig.consensusModuleContext().clusterDir());

        // S4: the member version. The validator's refusal stops this node with exit 78; before any Aeron
        // component, a build more than one level from the last one this node saw (or of another generation)
        // stops here, so it cannot canvass and win an election that would stop every older follower.
        final com.openexchange.cluster.BuildInfo build = com.openexchange.cluster.BuildInfo.of(AeronCluster.class);
        clusterConfig.memberCompat(MatchMemberCompat.current(),
                com.openexchange.cluster.MemberCompat.fatalOnRefusal(lifecycle, build));
        com.openexchange.cluster.MemberCompat.bootCheck(lifecycle, clusterConfig.consensusModuleContext().clusterDir(),
                clusterConfig.memberCompat(), build);

        // The archive boot, before anything is launched: the four durability settings of the profile (no default: a
        // missing or malformed one refuses with 78), then both archives (the member's and the settlement journal's)
        // prepared: record checksums, the profile's sync level, the tail repair after a hard stop and the check after
        // a host restart. The boot holds each archive's lock for the life of this process.
        final com.openexchange.cluster.ArchiveDurability durability = com.openexchange.cluster.ArchiveDurability.fromEnv();
        final java.util.function.Consumer<String> archiveLog = AeronCluster::archiveLine;
        final MatchArchiveBoot archiveBoot = MatchArchiveBoot.prepare(clusterConfig, journalRuntime, durability, build,
                archiveLog, TransportConfig.driverMode() == DriverMode.EXTERNAL
                        ? MatchArchiveBoot.externalDriverPeers(clusterConfig, TransportConfig.aeronDir(nodeId),
                                archiveLog)
                        : null);
        appService.archiveBoot(archiveBoot);

        // Route Aeron driver/archive/consensus/service errors to the application logger so
        // operators see them in node{N}.log instead of just the cluster mark file. Without
        // this, a misconfigured channel or back-pressure storm is silent.
        final DriverMode driverMode = TransportConfig.driverMode();
        // Parsed before anything launches: a bad value stops the node at boot (embedded mode applies it)
        final TransportConfig.DriverTimeouts driverTimeouts = TransportConfig.DriverTimeouts.fromEnv();

        final ErrorHandler errorHandler = (Throwable t) -> {
            AERON_ERROR_COUNT.incrementAndGet();
            final StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            log.error("Aeron error #%d: %s", AERON_ERROR_COUNT.get(), sw.toString());
            // Hot-loop fail-fast (match#35): the signature is class + message —
            // exactly what stayed byte-identical across thousands of throws in the
            // replay-loop incidents. Any different error resets the streak.
            final String signature = String.valueOf(t);
            final long streak = signature.equals(LAST_ERROR_SIGNATURE.getAndSet(signature))
                    ? IDENTICAL_ERROR_COUNT.incrementAndGet()
                    : resetIdenticalErrorCount();
            if (streak >= IDENTICAL_ERROR_EXIT_THRESHOLD) {
                lifecycle.fatal(EXIT_HOT_LOOP, "FAIL-FAST: " + streak + " consecutive identical Aeron errors "
                        + "(hot-loop, match#35): " + signature + "; local state likely needs reseed/recovery");
            }
            // In EXTERNAL mode a dead media driver surfaces as a FATAL AeronException (e.g.
            // DriverTimeoutException); an agent can also terminate unexpectedly. The lifecycle closes the
            // components and then halts with 1, never 0: non-daemon application threads (market
            // publishers, disruptors) cannot keep the JVM alive and the process manager restarts it.
            lifecycle.onError(t, driverMode == DriverMode.EXTERNAL);
        };
        clusterConfig.errorHandler(errorHandler);


        // Idle strategies for consensus module, service container and (embedded mode only)
        // media driver threads: busy-spin in prod, backoff on dev laptops (TRANSPORT_IDLE_MODE).
        clusterConfig.idleStrategySupplier(TransportConfig.idleStrategySupplier());

        // ==================== ULTRA-LOW LATENCY CHANNEL CONFIG ====================
        // Large term buffers for high throughput without fragmentation.
        // WARNING: the default mtu=8192 requires path MTU >= 8192. Loopback (lo, 65536) and
        // jumbo-frame networks (MTU 9000) are fine. Standard Ethernet (MTU 1500) will
        // IP-fragment every packet > 1408 bytes, dramatically increasing loss and triggering
        // NAK storms. Before moving cluster nodes off 127.0.0.1, either enable jumbo frames
        // end-to-end or set TRANSPORT_MTU=1408 (Aeron default). Same warning applies to the
        // MTU on the media driver (embedded below, driver.properties for external) and to
        // the OMS / market-gateway client ingress channels.
        clusterConfig.consensusModuleContext().ingressChannel(TransportConfig.udpChannel("aeron:udp"));
        clusterConfig.consensusModuleContext().egressChannel(TransportConfig.udpChannel("aeron:udp"));
        // Cluster LOG channel (consensus log fan-out + follower catch-up replay). Without an
        // explicit override Aeron's LOG_CHANNEL_DEFAULT (term-length=64m) applies no matter
        // what TRANSPORT_TERM_LENGTH says; each catch-up replay then maps a fresh non-sparse
        // 192MB (3x64m) buffer, starving small hosts during elections (oms#73).
        clusterConfig.consensusModuleContext().logChannel(
            "aeron:udp?term-length=" + TransportConfig.logTermLength());

        // ==================== FAST LEADER ELECTION CONFIG ====================
        // Single source of truth for cluster timing. Aeron defaults are: heartbeat-interval=200ms,
        // heartbeat-timeout=10s, election-timeout=1s, startup-canvass=60s, termination=10s.
        // We tighten heartbeat/canvass/termination for sub-second failover; election-timeout stays
        // at the default 1s. JVM uses ZGC so safepoint pauses fit well under the 1s heartbeat
        // timeout. systemd force-kills at 5s, so termination must complete in <5s.
        clusterConfig.consensusModuleContext()
            .leaderHeartbeatIntervalNs(TimeUnit.MILLISECONDS.toNanos(100))   // 100ms
            .leaderHeartbeatTimeoutNs(TimeUnit.SECONDS.toNanos(1))           // 1s (10x interval)
            .electionTimeoutNs(TimeUnit.SECONDS.toNanos(1))                  // 1s (Aeron default)
            .startupCanvassTimeoutNs(TimeUnit.SECONDS.toNanos(2))            // 2s
            .terminationTimeoutNs(TimeUnit.SECONDS.toNanos(2))               // 2s (systemd kills at 5s)
            .sessionTimeoutNs(SESSION_TIMEOUT_NS)                            // 10s
            ;
        //await DNS resolution of all the hostnames
        hostAddresses.forEach(AeronCluster::awaitDnsResolution);

        try {
            if (driverMode == DriverMode.EXTERNAL) {
                launchWithExternalDriver(clusterConfig, nodeId, lifecycle, journalRuntime, archiveBoot);
            } else {
                launchWithEmbeddedDriver(clusterConfig, lifecycle, journalRuntime, driverTimeouts, archiveBoot);
            }
        } finally {
            // after every archive closed: the member archive's lock (the journal runtime releases its own)
            archiveBoot.close();
        }
    }

    /**
     * A line of the archive boot: a refusal or a host-restart cut at ERROR (the cut may have removed log this member
     * had acknowledged), everything else as status.
     */
    private static void archiveLine(final String line) {
        if (line.contains(" REFUSED ") || line.contains("[ARCHIVE-HOST-RESTART] CUT ")) {
            log.error("%s", line);
        } else {
            log.status(line);
        }
    }

    /**
     * EXTERNAL driver mode (prod): the media driver runs as a separate process (see
     * deploy/media-driver/launch-driver.sh), optionally under Onload/VMA for kernel bypass.
     * This JVM launches only Archive + ConsensusModule + ClusteredServiceContainer, talking
     * to the driver over shared-memory IPC. Driver tuning lives in
     * deploy/media-driver/driver.properties (the external counterpart of the embedded
     * overrides in {@link #launchWithEmbeddedDriver}); the driver process owns the aeron.dir
     * lifecycle, so no dirDeleteOnStart/Shutdown here.
     */
    private static void launchWithExternalDriver(
            final ClusterConfig clusterConfig, final int nodeId, final EngineLifecycle lifecycle,
            final com.match.infrastructure.journal.SettlementJournalRuntime journalRuntime,
            final MatchArchiveBoot archiveBoot) {
        final String aeronDir = TransportConfig.aeronDir(nodeId);
        log.info("Driver mode EXTERNAL: connecting to media driver at %s", aeronDir);
        final long driverWaitMs = EngineLifecycle.driverWaitMs();
        lifecycle.awaitExternalDriver(aeronDir, driverWaitMs);
        log.info("External media driver detected at %s", aeronDir);
        // Must be set on ALL contexts: ClusteredMediaDriver.launch used to propagate the
        // driver's dir to the consensus module; launched separately, a context without it
        // would silently connect to the default /dev/shm/aeron-<user> dir.
        clusterConfig.aeronDirectoryName(aeronDir);

        // Launch order mirrors ClusteredMediaDriver.launch: Archive -> ConsensusModule -> container.
        // The journal runtime (second, disk-backed archive + writer thread) is first-in/last-out:
        // it must outlive the container so the ring is drained through service shutdown.
        try (
                com.match.infrastructure.journal.SettlementJournalRuntime ignoredJournal =
                        journalRuntime == null ? null
                                : journalRuntime.start(aeronDir, clusterConfig.archiveContext().errorHandler());
                Archive ignored = Archive.launch(clusterConfig.archiveContext());
                ConsensusModule ignored1 = watchQuorum(lifecycle, verified(archiveBoot, clusterConfig,
                        ConsensusModule.launch(clusterConfig.consensusModuleContext()
                                .terminationHook(lifecycle::onClusterTermination))), archiveBoot);
                ClusteredServiceContainer ignored2 = ClusteredServiceContainer.launch(
                        clusterConfig.clusteredServiceContext().terminationHook(lifecycle::onClusterTermination)))
        {
            lifecycle.awaitStop();
        }
    }

    /**
     * EMBEDDED driver mode (dev default): media driver, archive and consensus module all
     * run inside this JVM. Driver tuning below is the embedded counterpart of
     * deploy/media-driver/driver.properties: keep the two in sync.
     */
    private static void launchWithEmbeddedDriver(
            final ClusterConfig clusterConfig, final EngineLifecycle lifecycle,
            final com.match.infrastructure.journal.SettlementJournalRuntime journalRuntime,
            final TransportConfig.DriverTimeouts driverTimeouts, final MatchArchiveBoot archiveBoot) {
        log.info("Embedded driver client liveness %d ms, publication unblock %d ms",
                driverTimeouts.clientLivenessMs(), driverTimeouts.publicationUnblockMs());
        try (
                ClusteredMediaDriver ignored = watchQuorum(lifecycle, verified(archiveBoot, clusterConfig,
                        ClusteredMediaDriver.launch(
                        embeddedDriverTimeouts(clusterConfig.mediaDriverContext(), driverTimeouts)
                            // Directory management
                            .dirDeleteOnStart(true)
                            .dirDeleteOnShutdown(true)
                            // Timeouts
                            .driverTimeoutMs(500)
                            .timerIntervalNs(TimeUnit.MICROSECONDS.toNanos(500))  // 500us for faster polling
                            .untetheredWindowLimitTimeoutNs(TimeUnit.MILLISECONDS.toNanos(100))
                            .untetheredRestingTimeoutNs(TimeUnit.MILLISECONDS.toNanos(100))
                            // Socket buffers - 4MB for high throughput (requires tuned OS)
                            .socketSndbufLength(4 * 1024 * 1024)
                            .socketRcvbufLength(4 * 1024 * 1024)
                            // Initial window - 4MB for high throughput
                            .initialWindowLength(4 * 1024 * 1024)
                            // IPC term buffer for inter-process communication
                            .ipcTermBufferLength(16 * 1024 * 1024)  // 16MB IPC buffer
                            .publicationTermBufferLength(16 * 1024 * 1024) // 16MB pub buffer
                            // MTU for reduced system calls
                            .mtuLength(8192),  // 8KB MTU
                        clusterConfig.archiveContext(),
                        clusterConfig.consensusModuleContext().terminationHook(lifecycle::onClusterTermination))),
                        archiveBoot);
                // Journal archive is a driver client: start only after ClusteredMediaDriver is up.
                com.match.infrastructure.journal.SettlementJournalRuntime ignoredJournal =
                        journalRuntime == null ? null
                                : journalRuntime.start(
                                        clusterConfig.mediaDriverContext().aeronDirectoryName(),
                                        clusterConfig.archiveContext().errorHandler());
                ClusteredServiceContainer ignored1 = ClusteredServiceContainer.launch(
                        clusterConfig.clusteredServiceContext().terminationHook(lifecycle::onClusterTermination)))
        {
            lifecycle.awaitStop();
        }
    }

    /**
     * The embedded driver's client liveness and publication unblock timeouts from their settings
     * ({@code TRANSPORT_DRIVER_CLIENT_LIVENESS_MS}, {@code TRANSPORT_DRIVER_PUBLICATION_UNBLOCK_MS}).
     */
    static io.aeron.driver.MediaDriver.Context embeddedDriverTimeouts(final io.aeron.driver.MediaDriver.Context context,
                                                                      final TransportConfig.DriverTimeouts timeouts) {
        return context
                .clientLivenessTimeoutNs(TimeUnit.MILLISECONDS.toNanos(timeouts.clientLivenessMs()))
                .publicationUnblockTimeoutNs(TimeUnit.MILLISECONDS.toNanos(timeouts.publicationUnblockMs()));
    }

    /**
     * The kit's quorum watchdog, started the moment the consensus module has launched
     * (after the DNS wait and the external-driver wait, before the service container): exit 1 when no leader is
     * ever known within ENGINE_QUORUM_WAIT_MS. Returns the module so it stays in the try-with-resources.
     */
    private static ConsensusModule watchQuorum(final EngineLifecycle lifecycle, final ConsensusModule module,
                                               final MatchArchiveBoot archiveBoot) {
        // with the member archive: a member that cut its log after a host restart and can no longer catch up exits
        // 78 naming the cut (a restart cannot bring the cut range back)
        lifecycle.watchQuorum(module.context(), archiveBoot.archiveDir());
        return module;
    }

    /** Embedded mode: the consensus module inside the clustered media driver. */
    private static ClusteredMediaDriver watchQuorum(final EngineLifecycle lifecycle, final ClusteredMediaDriver driver,
                                                    final MatchArchiveBoot archiveBoot) {
        lifecycle.watchQuorum(driver.consensusModule().context(), archiveBoot.archiveDir());
        return driver;
    }

    /**
     * After the member archive and the consensus module launched (external mode: the archive launched just before):
     * the archive boot's post-launch check. A mismatch throws (an engine fault, exit 1); the launched components are
     * closed by the caller's try-with-resources.
     */
    private static <T extends AutoCloseable> T verified(final MatchArchiveBoot archiveBoot,
                                                        final ClusterConfig clusterConfig, final T launched) {
        try {
            archiveBoot.verifyAfterLaunch(clusterConfig);
        } catch (final RuntimeException e) {
            org.agrona.CloseHelper.quietClose(launched);
            throw e;
        }
        return launched;
    }

    /***
     * Get the base directory for the cluster configuration
     * @param nodeId node id
     * @return base directory
     */
    private static File getBaseDir(final int nodeId)
    {
        final String baseDir = System.getenv("BASE_DIR");
        if (null == baseDir || baseDir.isEmpty())
        {
            return new File(System.getProperty("user.dir"), "node" + nodeId);
        }

        return new File(baseDir);
    }

    /**
     * Read the cluster addresses from the environment variable CLUSTER_ADDRESSES or the
     * system property cluster. Addresses
     * @return cluster addresses
     */
    private static String getClusterAddresses()
    {
        String clusterAddresses = System.getenv("CLUSTER_ADDRESSES");
        if (null == clusterAddresses || clusterAddresses.isEmpty())
        {
            clusterAddresses = System.getProperty("cluster.addresses", "localhost");
        }
        return clusterAddresses;
    }

    /**
     * Get the cluster node id
     * @return cluster node id, default 0
     */
    private static int getClusterNode()
    {
        String clusterNode = System.getenv("CLUSTER_NODE");
        if (null == clusterNode || clusterNode.isEmpty())
        {
            clusterNode = System.getProperty("node.id", "0");
        }
        return parseInt(clusterNode);
    }

    /**
     * Get the base port for the cluster configuration
     * @return base port, default 9000
     */
    private static int getBasePort()
    {
        String portBaseString = System.getenv("CLUSTER_PORT_BASE");
        if (null == portBaseString || portBaseString.isEmpty())
        {
            portBaseString = System.getProperty("port.base", "9000");
        }
        return parseInt(portBaseString);
    }
    /**
     * Await DNS resolution of the given host. Under Kubernetes, this can take a while.
     * @param host of the node to resolve
     */
    private static void awaitDnsResolution(final String host)
    {
        if (applyDnsDelay())
        {
            quietSleep(5000);
        }

        final long endTime = SystemEpochClock.INSTANCE.time() + 60000;
        java.security.Security.setProperty("networkaddress.cache.ttl", "0");

        boolean resolved = false;
        while (!resolved)
        {
            if (SystemEpochClock.INSTANCE.time() > endTime)
            {
                throw new RuntimeException("FATAL: Cannot resolve DNS name '" + host + "' after 60s timeout");
            }

            try
            {
                InetAddress.getByName(host);
                resolved = true;
            }
            catch (final UnknownHostException e)
            {
                quietSleep(3000);
            }
        }
    }

    /**
     * Sleeps for the given number of milliseconds, ignoring any interrupts.
     *
     * @param millis the number of milliseconds to sleep.
     */
    /** New error signature seen: streak restarts at 1. */
    private static long resetIdenticalErrorCount() {
        IDENTICAL_ERROR_COUNT.set(1);
        return 1;
    }

    private static void quietSleep(final long millis)
    {
        try
        {
            Thread.sleep(millis);
        }
        catch (final InterruptedException ex)
        {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Apply DNS delay
     * @return true if DNS delay should be applied
     */
    private static boolean applyDnsDelay()
    {
        final String dnsDelay = System.getenv("DNS_DELAY");
        if (null == dnsDelay || dnsDelay.isEmpty())
        {
            return false;
        }
        return Boolean.parseBoolean(dnsDelay);
    }
} 
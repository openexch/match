// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.Logger;
import com.match.infrastructure.TransportConfig;
import com.match.infrastructure.TransportConfig.DriverMode;
import io.aeron.archive.Archive;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.service.ClusteredServiceContainer;
import com.openexchange.cluster.AgentExit;
import com.openexchange.cluster.EngineLifecycle;
import com.openexchange.cluster.RepeatedErrorLog;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.SystemEpochClock;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.match.infrastructure.InfrastructureConstants.SESSION_TIMEOUT_NS;

public class AeronCluster {
    private static final Logger log = Logger.getLogger(AeronCluster.class);
    /** How long a follower hears nothing from the leader before it calls an election. */
    private static final long LEADER_HEARTBEAT_TIMEOUT_MS = 1_000;
    /** Counts errors surfaced by the Aeron error handler. Exposed for monitoring. */
    public static final AtomicLong AERON_ERROR_COUNT = new AtomicLong();
    /** What clients sent and this member refused or could not read: never an error of the member. */
    static final ClientInputErrors CLIENT_INPUT_ERRORS = new ClientInputErrors(log::status);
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
    /** An error whose text changes each time, or that others come in between of; the streak does not see it. */
    static final RepeatedErrorLoop ERROR_LOOP = new RepeatedErrorLoop();

    /**
     * Runs the node until it stops, then exits through the kit's {@link EngineLifecycle} (the same code
     * the core runs): a fatal fault or a failed start exits non-zero, SIGTERM closes within
     * {@code ENGINE_SHUTDOWN_TIMEOUT_MS}, a cluster termination exits 1 (the units restart it).
     * Never returns normally while the node is running.
     */
    public AeronCluster() {
        // A fault goes to the log at ERROR; that a watchdog was armed is information. Every lifecycle bound, the
        // rejoin probe, CLUSTER_PORT_STRIDE and the retention floor's settings are required (no default): one that is
        // unset, malformed or out of range refuses the start here with exit 78, before anything is registered.
        final EngineLifecycle lifecycle;
        try {
            lifecycle = EngineLifecycle.installMember("Match Engine node", msg -> log.error(msg),
                    msg -> log.status(msg));
        } catch (final EngineLifecycle.Refused refused) {
            System.err.println(refused.getMessage());
            System.err.flush();
            Runtime.getRuntime().halt(refused.exitCode());
            return;
        }
        try {
            run(lifecycle);
        } catch (final Throwable t) {
            if (t instanceof com.openexchange.cluster.ArchiveBoot.Refused refused) {
                // An archive refusal (a setting of the profile, or what is on disk): exit 78 with its one line,
                // reason and manual step. Nothing on disk was changed.
                lifecycle.fatal(refused.exitCode(), refused.line());
            }
            if (t instanceof com.match.infrastructure.journal.JournalPairing.Refused refused) {
                // the settlement journal's folder is another state's or another member's: exit 78, nothing was launched
                lifecycle.fatal(refused.exitCode(), refused.getMessage());
            }
            if (t instanceof com.match.infrastructure.ClusterMembership.Refused refused) {
                // CLUSTER_NODE / CLUSTER_ADDRESSES / CLUSTER_PORT_BASE / BASE_DIR missing, ambiguous or malformed:
                // exit 78, never restarted
                lifecycle.fatal(refused.exitCode(), refused.line());
            }
            if (t instanceof com.match.infrastructure.journal.MatchJournalProfiles.Refused refused) {
                // JOURNAL_RETENTION_* missing, malformed or out of range, or a pruning mode whose required readers do
                // not hold the journal for the reader that settles its fills: exit 78, never restarted. Nothing was
                // launched and nothing on disk was changed.
                lifecycle.fatal(refused.exitCode(), refused.getMessage());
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
        // The four boot settings, read once and strictly: a missing or malformed one exits 78 before anything exists
        final com.match.infrastructure.ClusterMembership membership =
                com.match.infrastructure.ClusterMembership.fromEnvironment();
        final int portBase = membership.portBase();
        final int nodeId = membership.nodeId();
        final List<String> hostAddresses = membership.hosts();
        // The snapshot mode and the log channel, before anything is built: a refused setting exits 78, a host whose
        // kernel cuts the log's socket buffers exits 1
        final com.openexchange.cluster.member.SnapshotModeSettings snapshotMode = MatchBootGuard.snapshotMode(
                com.openexchange.cluster.member.SnapshotModeSettings.Source.ENVIRONMENT,
                com.openexchange.cluster.SnapshotCadence.booleanFromEnv("SNAPSHOT_PRUNE_ENABLED",
                        "snapshot.prune.enabled", true), hostAddresses.size());
        MatchBootGuard.rejoinPeerWindow(EngineLifecycle.rejoinPeerWindowMs(), LEADER_HEARTBEAT_TIMEOUT_MS);
        final TransportConfig.LogTransport logTransport = MatchBootGuard.logTransport();
        final AppClusteredService appService = new AppClusteredService(snapshotMode);
        final ClusterConfig clusterConfig = ClusterConfig.create(System::getenv, nodeId, hostAddresses, hostAddresses, portBase,
                appService);
        MatchBootGuard.pullSources(snapshotMode, clusterConfig.archiveContext().controlChannel(),
                clusterConfig.consensusModuleContext().clusterMembers());

        // Settlement journal (dark unless SETTLEMENT_JOURNAL_ENABLED): the ring is armed on the
        // event publisher NOW so the service thread journals from the first command; the journal
        // archive + writer thread start inside the launch path once the media driver is up.
        final com.match.infrastructure.journal.SettlementJournalRuntime journalRuntime =
                com.match.infrastructure.journal.SettlementJournalRuntime.createIfEnabled(nodeId, portBase,
                        clusterConfig.keys());
        if (journalRuntime != null) {
            appService.setSettlementJournal(journalRuntime.journal());
            journalRuntime.journal().onStuck(reason -> lifecycle.fatal(EngineLifecycle.EXIT_FATAL, reason));
            appService.settlementJournalArchive(journalRuntime::archiveClientContext);
            clusterConfig.archiveAuthMetrics().journal(journalRuntime.authority());
        }
        // The journal retention settings (JOURNAL_RETENTION_SETTLEMENT, its required readers, the poll, the pass
        // budget and the two alarm bounds): a bad value, or a mode other than off on a node that writes no journal,
        // refuses the start here, before anything is launched.
        com.match.infrastructure.journal.MatchJournalProfiles.checkBoot(journalRuntime != null);

        clusterConfig.baseDir(membership.baseDir());
        // RETENTION_OFFBOX=off with an off-box watermark file in the cluster directory refuses the start (the
        // lifecycle prints the line and exits 1): a setting that was lost must not turn a bounded purge into an
        // unbounded one. So does a limit of the hold below one segment of this archive.
        com.openexchange.cluster.OffBoxWatermark.checkBoot(clusterConfig.consensusModuleContext().clusterDir(),
                clusterConfig.archiveContext().segmentFileLength());

        // S4: the member version. The validator's refusal stops this node: exit 78 for its own log or snapshot, exit
        // 1 for what another member sends. Before any Aeron component, a build more than one level from the last one
        // this node saw (or of another generation) stops here, so it cannot canvass and win an election that would
        // stop every older follower.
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
        final com.openexchange.cluster.MemberDroppedEntries dropped = appService.watchDroppedEntries(
                readiness -> new com.openexchange.cluster.MemberDroppedEntries(
                        clusterConfig.consensusModuleContext().clusterDir(), nodeId, lifecycle, readiness,
                        com.openexchange.cluster.MemberDroppedEntries.others(hostAddresses, nodeId, member ->
                                com.openexchange.cluster.ClusterPorts.nodeEndpointPort(member, portBase, "", null)),
                        AeronCluster::droppedLine));
        final MatchArchiveBoot archiveBoot;
        try {
            archiveBoot = MatchArchiveBoot.prepare(clusterConfig, journalRuntime, durability, build,
                    archiveLog, TransportConfig.driverMode() == DriverMode.EXTERNAL
                            ? MatchArchiveBoot.externalDriverPeers(clusterConfig, TransportConfig.aeronDir(nodeId),
                                    archiveLog)
                            : null, TransportConfig.driverMode() != DriverMode.EXTERNAL);
        } catch (final com.openexchange.cluster.ArchiveBoot.Refused refused) {
            if (!com.openexchange.cluster.MemberDroppedEntries.needsRepair(refused)) {
                throw refused;
            }
            // no good snapshot is left: up, not ready, and out of the cluster until this member is made again
            dropped.holdForRepair(refused, lifecycle, build, "match", appService.nodeEndpointPort());
            dropped.close();
            return;
        }
        appService.archiveBoot(archiveBoot);

        // Route Aeron driver/archive/consensus/service errors to the application logger so
        // operators see them in node{N}.log instead of just the cluster mark file. Without
        // this, a misconfigured channel or back-pressure storm is silent.
        final DriverMode driverMode = TransportConfig.driverMode();
        // Parsed before anything launches: a bad value stops the node at boot (embedded mode applies it)
        final TransportConfig.DriverTimeouts driverTimeouts = TransportConfig.DriverTimeouts.fromEnv();

        // Aeron writes each distinct error to a buffer of its own before it calls the handler below, and prints what no
        // longer fits, with its stack trace: a client that varies its text could fill the log. The handler logs or
        // counts every error of the member itself, so what Aeron would print is said already.
        System.setProperty(io.aeron.CommonContext.FALLBACK_LOGGER_PROP_NAME, "no_op");
        final AgentExit agentExit = new AgentExit("Match Engine node", lifecycle);
        clusterConfig.errorHandler(dropped.errorHandler(errorHandler(lifecycle, driverMode, agentExit)));
        clusterConfig.agentThreads(agentExit);

        // Idle strategies for archive, consensus module, service container and (embedded mode only)
        // media driver threads: busy-spin in prod, backoff on dev laptops (TRANSPORT_IDLE_MODE).
        clusterConfig.idleStrategySupplier(TransportConfig.idleStrategySupplier(),
                TransportConfig.archiveIdleStrategySupplier());

        // ==================== ULTRA-LOW LATENCY CHANNEL CONFIG ====================
        // Large term buffers for high throughput without fragmentation.
        // WARNING: the default mtu=8192 requires path MTU >= 8192. Loopback (lo, 65536) and
        // jumbo-frame networks (MTU 9000) are fine. Standard Ethernet (MTU 1500) will
        // IP-fragment every packet > 1408 bytes, dramatically increasing loss and triggering
        // NAK storms. TRANSPORT_MTU reaches the two client channels below and nothing else: the
        // cluster log, the consensus, replication and archive channels name no mtu and take the
        // driver's, 8192 in both modes (ClusterConfig.embeddedDriver, driver.properties). So a
        // network without jumbo frames needs the driver changed too, not TRANSPORT_MTU alone.
        clusterConfig.consensusModuleContext().ingressChannel(TransportConfig.udpChannel("aeron:udp"));
        clusterConfig.consensusModuleContext().egressChannel(TransportConfig.udpChannel("aeron:udp"));
        // Cluster LOG channel (consensus log fan-out + follower catch-up replay). Without an
        // explicit override Aeron's LOG_CHANNEL_DEFAULT (term-length=64m) applies no matter
        // what TRANSPORT_TERM_LENGTH says; each catch-up replay then maps a fresh non-sparse
        // 192MB (3x64m) buffer, starving small hosts during elections (oms#73). The receive window is this channel's
        // own too: it is what a follower that stands still while it writes an image can take. Beyond it the follower
        // loses the log and catches up from the leader's archive.
        clusterConfig.consensusModuleContext().logChannel(logTransport.uri());

        // ==================== FAST LEADER ELECTION CONFIG ====================
        // Single source of truth for cluster timing. Aeron defaults are: heartbeat-interval=200ms,
        // heartbeat-timeout=10s, election-timeout=1s, startup-canvass=60s, termination=10s.
        // We tighten heartbeat/canvass/termination for sub-second failover; election-timeout stays
        // at the default 1s. JVM uses ZGC so safepoint pauses fit well under the 1s heartbeat
        // timeout. Termination must complete well under the unit's TimeoutStopSec (30s).
        clusterConfig.consensusModuleContext()
            .leaderHeartbeatIntervalNs(TimeUnit.MILLISECONDS.toNanos(100))   // 100ms
            .leaderHeartbeatTimeoutNs(TimeUnit.MILLISECONDS.toNanos(LEADER_HEARTBEAT_TIMEOUT_MS)) // 10x interval
            .electionTimeoutNs(TimeUnit.SECONDS.toNanos(1))                  // 1s (Aeron default)
            .startupCanvassTimeoutNs(TimeUnit.SECONDS.toNanos(2))            // 2s
            .terminationTimeoutNs(TimeUnit.SECONDS.toNanos(2))               // 2s
            .sessionTimeoutNs(SESSION_TIMEOUT_NS)                            // 10s
            ;
        //await DNS resolution of all the hostnames
        hostAddresses.forEach(AeronCluster::awaitDnsResolution);

        dropped.start();
        try {
            if (driverMode == DriverMode.EXTERNAL) {
                launchWithExternalDriver(clusterConfig, appService, nodeId, lifecycle, journalRuntime, archiveBoot,
                        agentExit);
            } else {
                launchWithEmbeddedDriver(clusterConfig, appService, lifecycle, journalRuntime, driverTimeouts,
                        archiveBoot, agentExit);
            }
        } finally {
            dropped.close();
            // after every archive closed: the member archive's lock (the journal runtime releases its own)
            archiveBoot.close();
        }
    }

    /** The lines of the member's Aeron errors: at WARN when Aeron itself calls it a warning. */
    static RepeatedErrorLog errorLog() {
        return new RepeatedErrorLog(log::error, log::alwaysWarn);
    }

    /** The embedded driver's warning beside a log it did open; a log it has no space for is an error of another type. */
    private static boolean isLowSpaceWarning(final Throwable t) {
        final StackTraceElement[] trace = t.getStackTrace();
        return t instanceof io.aeron.exceptions.AeronException e
                && e.category() == io.aeron.exceptions.AeronException.Category.WARN && trace.length > 0
                && trace[0].getClassName().equals("io.aeron.driver.buffer.FileStoreLogFactory")
                && trace[0].getMethodName().equals("checkStorage");
    }

    /** What every Aeron component of this member reports its errors to. */
    static ErrorHandler errorHandler(final EngineLifecycle lifecycle, final DriverMode driverMode,
                                     final AgentExit agentExit) {
        return errorHandler(lifecycle, driverMode, agentExit, ERROR_LOOP);
    }

    static ErrorHandler errorHandler(final EngineLifecycle lifecycle, final DriverMode driverMode,
                                     final AgentExit agentExit, final RepeatedErrorLoop errorLoop) {
        final RepeatedErrorLog errors = errorLog();
        lifecycle.beforeLastLine(errors::printOpenCounts);
        return (Throwable t) -> {
            // before anything that needs heap: the agent that threw it is gone, whatever caused it
            if (t instanceof Error error) {
                agentExit.end(error);
            }
            // before the streak, so that a client repeating what it sent neither ends the member nor hides a real loop by
            // breaking its streak
            if (CLIENT_INPUT_ERRORS.onError(t)) {
                return;
            }
            errors.onError(AERON_ERROR_COUNT.incrementAndGet(), t);
            // The driver opened the log it was asked for and says that space is running low. It says so each time, so a
            // client that keeps coming back would end a member that has all it needs.
            if (isLowSpaceWarning(t)) {
                return;
            }
            // Hot-loop fail-fast (match#35): the signature is class + message —
            // exactly what stayed byte-identical across thousands of throws in the
            // replay-loop incidents. Any different error resets the streak.
            final String signature = String.valueOf(t);
            final long streak = signature.equals(LAST_ERROR_SIGNATURE.getAndSet(signature))
                    ? IDENTICAL_ERROR_COUNT.incrementAndGet()
                    : resetIdenticalErrorCount();
            if (streak >= IDENTICAL_ERROR_EXIT_THRESHOLD) {
                lifecycle.fatal(EXIT_HOT_LOOP, "FAIL-FAST: " + streak + " consecutive identical Aeron errors "
                        + "(hot-loop, match#35): " + ClientInputErrors.line(t) + "; local state likely needs reseed/recovery"
                        + " (a reseed sets the settlement journal's folder aside too)");
            }
            final RepeatedErrorLoop.Finding loop = errorLoop.onError(t);
            if (loop != null && loop.endsMember()) {
                lifecycle.fatal(EXIT_HOT_LOOP, loop.line());
            } else if (loop != null) {
                log.error("%s", loop.line());
            }
            // In EXTERNAL mode a dead media driver surfaces as a FATAL AeronException (e.g.
            // DriverTimeoutException); an agent can also terminate unexpectedly. The lifecycle closes the
            // components and then halts with 1, never 0: non-daemon application threads
            // cannot keep the JVM alive and the process manager restarts it.
            lifecycle.onError(t, driverMode == DriverMode.EXTERNAL);
        };
    }

    /**
     * A line of the archive boot: a refusal or a host-restart cut at ERROR (the cut may have removed log this member
     * had acknowledged), everything else as status.
     */
    private static void archiveLine(final String line) {
        if (line.contains(" REFUSED ") || line.contains("[ARCHIVE-HOST-RESTART] CUT ")
                || line.contains(" CRITICAL: ")) {
            log.error("%s", line);
        } else {
            log.status(line);
        }
    }

    /** A line about dropped entries, of the member's watch or of the archive boot. */
    private static void droppedLine(final String line) {
        if (line.contains("CRITICAL")) {
            log.error("%s", line);
        } else {
            log.status(line);
        }
    }

    /**
     * EXTERNAL driver mode (prod): the media driver runs as a separate process (the
     * cluster-tools aeronmd@.service), optionally under Onload/VMA for kernel bypass.
     * This JVM launches only Archive + ConsensusModule + ClusteredServiceContainer, talking
     * to the driver over shared-memory IPC. The driver's settings live in
     * deploy/media-driver/driver.properties (the external counterpart of
     * {@link ClusterConfig#embeddedDriver}); the driver process owns the aeron.dir.
     */
    private static void launchWithExternalDriver(
            final ClusterConfig clusterConfig, final AppClusteredService appService, final int nodeId,
            final EngineLifecycle lifecycle,
            final com.match.infrastructure.journal.SettlementJournalRuntime journalRuntime,
            final MatchArchiveBoot archiveBoot, final AgentExit agentExit) {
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
                                : journalRuntime.start(aeronDir, clusterConfig.archiveContext().errorHandler(),
                                        agentExit);
                Archive ignored = Archive.launch(clusterConfig.archiveContext());
                ConsensusModule ignored1 = watchQuorum(lifecycle, verified(archiveBoot, clusterConfig,
                        ConsensusModule.launch(clusterConfig.consensusModuleContext()
                                .terminationHook(lifecycle::onClusterTermination))), archiveBoot, clusterConfig);
                ClusteredServiceContainer ignored2 = ClusteredServiceContainer.launch(
                        clusterConfig.clusteredServiceContext().terminationHook(lifecycle::onClusterTermination));
                LogRecordingWatchdog ignoredWatchdog = watchLogRecording(lifecycle, clusterConfig, appService))
        {
            lifecycle.awaitStop();
        }
    }

    /**
     * EMBEDDED driver mode (dev default): media driver, archive and consensus module all
     * run inside this JVM. The driver's settings are {@link ClusterConfig#embeddedDriver}.
     */
    private static void launchWithEmbeddedDriver(
            final ClusterConfig clusterConfig, final AppClusteredService appService, final EngineLifecycle lifecycle,
            final com.match.infrastructure.journal.SettlementJournalRuntime journalRuntime,
            final TransportConfig.DriverTimeouts driverTimeouts, final MatchArchiveBoot archiveBoot,
            final AgentExit agentExit) {
        log.info("Embedded driver client liveness %d ms, publication unblock %d ms",
                driverTimeouts.clientLivenessMs(), driverTimeouts.publicationUnblockMs());
        try (
                ClusteredMediaDriver ignored = watchQuorum(lifecycle, verified(archiveBoot, clusterConfig,
                        ClusteredMediaDriver.launch(
                        embeddedDriverTimeouts(clusterConfig.mediaDriverContext(), driverTimeouts),
                        clusterConfig.archiveContext(),
                        clusterConfig.consensusModuleContext().terminationHook(lifecycle::onClusterTermination))),
                        archiveBoot, clusterConfig);
                // Journal archive is a driver client: start only after ClusteredMediaDriver is up.
                com.match.infrastructure.journal.SettlementJournalRuntime ignoredJournal =
                        journalRuntime == null ? null
                                : journalRuntime.start(
                                        clusterConfig.mediaDriverContext().aeronDirectoryName(),
                                        clusterConfig.archiveContext().errorHandler(), agentExit);
                ClusteredServiceContainer ignored1 = ClusteredServiceContainer.launch(
                        clusterConfig.clusteredServiceContext().terminationHook(lifecycle::onClusterTermination));
                LogRecordingWatchdog ignoredWatchdog = watchLogRecording(lifecycle, clusterConfig, appService))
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
     * ever known within ENGINE_QUORUM_WAIT_MS. Returns the module so it stays in the try-with-resources. The catch-up
     * watchdog reads the leader's log start from the leader's member archive as a REPLICA reader: it presents this
     * member's peer credential (ME_AUTH_CREDENTIAL), the one its archive presents for replication.
     */
    private static ConsensusModule watchQuorum(final EngineLifecycle lifecycle, final ConsensusModule module,
                                               final MatchArchiveBoot archiveBoot, final ClusterConfig clusterConfig) {
        // with the member archive: a member that cut its log after a host restart and can no longer catch up exits
        // 78 naming the cut (a restart cannot bring the cut range back)
        lifecycle.watchQuorum(module.context(), archiveBoot.archiveDir(), clusterConfig.peerCredentials().archiveSupplier());
        return module;
    }

    /** Embedded mode: the consensus module inside the clustered media driver. */
    private static ClusteredMediaDriver watchQuorum(final EngineLifecycle lifecycle, final ClusteredMediaDriver driver,
                                                    final MatchArchiveBoot archiveBoot,
                                                    final ClusterConfig clusterConfig) {
        lifecycle.watchQuorum(driver.consensusModule().context(), archiveBoot.archiveDir(),
                clusterConfig.peerCredentials().archiveSupplier());
        return driver;
    }

    /**
     * Over the member archive, which records the cluster log; the settlement journal's own archive has the journal's
     * rules. Started last, so it is closed before anything it reads about.
     */
    private static LogRecordingWatchdog watchLogRecording(final EngineLifecycle lifecycle,
                                                          final ClusterConfig clusterConfig,
                                                          final AppClusteredService appService) {
        final LogRecordingWatchdog watchdog = LogRecordingWatchdog.start(
                clusterConfig.archiveContext().aeronDirectoryName(),
                clusterConfig.consensusModuleContext().logStreamId(), clusterConfig.archiveContext().archiveId(),
                appService::leaderCommitPosition,
                reason -> lifecycle.fatal(EngineLifecycle.EXIT_FATAL, reason));
        appService.logRecording(watchdog);
        return watchdog;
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

    /**
     * Await DNS resolution of the given host. Under Kubernetes, this can take a while.
     * @param host of the node to resolve
     */
    private static void awaitDnsResolution(final String host)
    {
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

    /** New error signature seen: streak restarts at 1. */
    private static long resetIdenticalErrorCount() {
        IDENTICAL_ERROR_COUNT.set(1);
        return 1;
    }

    /** Sleep {@code millis}; an interrupt ends it early and stays set. */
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
}

// SPDX-License-Identifier: Apache-2.0
/*
 * Copyright 2014-2025 Real Logic Limited.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.match.infrastructure.persistence;

import io.aeron.CommonContext;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.service.ClusteredService;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.MaxMulticastFlowControlSupplier;
import io.aeron.driver.ThreadingMode;
import com.match.infrastructure.TransportConfig;

import org.agrona.ErrorHandler;
import org.agrona.concurrent.NoOpLock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Wrapper class to simplify cluster configuration. This is sample code and is intended to show a mechanism for
 * managing the configuration of the components required for Aeron Cluster. This code may change between versions
 * and API compatibility is not guaranteed.
 */
public final class ClusterConfig
{
    /**
     * The channel between an archive of this node and its clients on the node. Two files of three terms for each
     * client, written page by page and never given back while the client lives, so the term is what a client costs in
     * the end: 768 KiB a file. Requests and answers of a few hundred bytes go over it; the longest message it takes
     * is an eighth of the term, 32 KiB. A client that reads nothing has its session ended when half a term waits.
     */
    public static final String LOCAL_CONTROL_CHANNEL = "aeron:ipc?term-length=256k";

    /**
     * How often an archive of this node pings each of its control sessions (Aeron's default is 1 s). A ping takes 64
     * bytes of the window: a client that is alive and never reads is ended after 2048 pings, 34 minutes at the default
     * and 85 days at an hour. That is the second line; the first is that every client reads its answers or is closed. A
     * client that is gone is noticed by its connection, without a ping.
     */
    public static final long SESSION_LIVENESS_CHECK_INTERVAL_NS = java.util.concurrent.TimeUnit.HOURS.toNanos(1);

    /**
     * Ports per node when several members share a host. Zero by default now:
     * see {@link com.openexchange.cluster.ClusterPorts}. Kept as a named
     * constant because the historical layout is still what a one-host demo
     * wants, and because callers used to read this to mean "the stride".
     */
    public static final int PORTS_PER_NODE = com.openexchange.cluster.ClusterPorts.SHARED_HOST_STRIDE;

    /**
     * Offset from base port that the archive control channel is on.
     */
    public static final int ARCHIVE_CONTROL_PORT_OFFSET =
            com.openexchange.cluster.ClusterPorts.ARCHIVE_CONTROL_OFFSET;

    /**
     * Offset from base port that the client facing port is on for ingress.
     */
    public static final int CLIENT_FACING_PORT_OFFSET =
            com.openexchange.cluster.ClusterPorts.CLIENT_FACING_OFFSET;

    /**
     * Offset from base port that the member listens on for consensus traffic.
     */
    public static final int MEMBER_FACING_PORT_OFFSET =
            com.openexchange.cluster.ClusterPorts.MEMBER_FACING_OFFSET;

    /**
     * Offset from base port that the cluster log is on.
     */
    public static final int LOG_PORT_OFFSET = com.openexchange.cluster.ClusterPorts.LOG_OFFSET;

    /**
     * Offset from base port that the transfer of files is on.
     */
    public static final int TRANSFER_PORT_OFFSET =
            com.openexchange.cluster.ClusterPorts.TRANSFER_OFFSET;

    /**
     * Subdirectory into which archive files are stored.
     */
    public static final String ARCHIVE_SUB_DIR = "archive";

    /**
     * Subdirectory into which cluster files are stored.
     */
    public static final String CLUSTER_SUB_DIR = "cluster";

    private final int memberId;
    private final String ingressHostname;
    private final String clusterHostname;
    private final MediaDriver.Context mediaDriverContext;
    private final Archive.Context archiveContext;
    private final AeronArchive.Context aeronArchiveContext;
    private final ConsensusModule.Context consensusModuleContext;
    private final List<ClusteredServiceContainer.Context> clusteredServiceContexts;
    /** The member version every context carries (S4) and what a refusal by its validator does. */
    private com.openexchange.cluster.MemberCompat memberCompat = MatchMemberCompat.current();
    /**
     * Fail closed until the node installs the lifecycle's exit 78 (or a rig its explicit test refusal):
     * {@code NOT_INSTALLED} refuses every version.
     */
    private com.openexchange.cluster.MemberCompat.Refusal memberCompatRefusal =
            com.openexchange.cluster.MemberCompat.NOT_INSTALLED;
    /** The service, when it is the engine's, so its /ready {@code compat=} is the validator's own value. */
    private AppClusteredService engineService;
    private com.openexchange.cluster.auth.AuthKeyTable keys;
    private com.openexchange.cluster.auth.ClusterCredentials peerCredentials;
    private com.match.infrastructure.auth.ArchiveAuthority archiveAuthority;
    private com.match.infrastructure.auth.ArchiveAuthMetrics archiveAuthMetrics;

    ClusterConfig(
            final int memberId,
            final String ingressHostname,
            final String clusterHostname,
            final MediaDriver.Context mediaDriverContext,
            final Archive.Context archiveContext,
            final AeronArchive.Context aeronArchiveContext,
            final ConsensusModule.Context consensusModuleContext,
            final List<ClusteredServiceContainer.Context> clusteredServiceContexts)
    {
        this.memberId = memberId;
        this.ingressHostname = ingressHostname;
        this.clusterHostname = clusterHostname;
        this.mediaDriverContext = mediaDriverContext;
        this.archiveContext = archiveContext;
        this.aeronArchiveContext = aeronArchiveContext;
        this.consensusModuleContext = consensusModuleContext;
        this.clusteredServiceContexts = clusteredServiceContexts;
    }

    /**
     * Every setting of the embedded driver, but for the two timeouts an operator may set
     * ({@link AeronCluster#embeddedDriverTimeouts}). An external driver reads
     * {@code deploy/media-driver/driver.properties} instead; a test holds the two equal.
     *
     * <p>Threading and idle are configurable (TRANSPORT_DRIVER_THREADING / TRANSPORT_IDLE_MODE):
     * DEDICATED + busy-spin (default) gives ultra-low latency on isolated cores but burns up
     * to 3 cores per node; SHARED + sleep lets a constrained host run the same
     * cluster on a fraction of a core when quiet.</p>
     */
    static MediaDriver.Context embeddedDriver(final String aeronDirName)
    {
        return new MediaDriver.Context()
                .aeronDirectoryName(aeronDirName)
                // This process owns the driver, and with it the directory
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(driverThreadingMode(TransportConfig.driverThreadingMode()))
                .conductorIdleStrategy(TransportConfig.idleStrategySupplier().get())
                .senderIdleStrategy(TransportConfig.idleStrategySupplier().get())
                .receiverIdleStrategy(TransportConfig.idleStrategySupplier().get())
                .sharedIdleStrategy(TransportConfig.idleStrategySupplier().get())
                // Memory: pre-allocated term buffers for consistent latency (no sparse file faults)
                .termBufferSparseFile(false)
                .publicationTermBufferLength(16 * 1024 * 1024)
                .ipcTermBufferLength(16 * 1024 * 1024)
                // 4 MB each, for bursts: needs a tuned OS (net.core.rmem_max / wmem_max)
                .socketSndbufLength(4 * 1024 * 1024)
                .socketRcvbufLength(4 * 1024 * 1024)
                .initialWindowLength(4 * 1024 * 1024)
                // Every channel that names no mtu of its own takes this one, the cluster log among them
                .mtuLength(8192)
                // The log does not wait for its slowest follower: one that falls behind catches up from the leader's archive
                .multicastFlowControlSupplier(new MaxMulticastFlowControlSupplier())
                // Timing
                .timerIntervalNs(500_000)       // 500us
                .driverTimeoutMs(500)           // how long a silent driver of the same directory counts as alive
                .untetheredWindowLimitTimeoutNs(100_000_000)  // 100ms
                .untetheredRestingTimeoutNs(100_000_000)      // 100ms
                // Loss/NAK handling
                .nakUnicastDelayNs(100_000)           // 100us
                .nakMulticastMaxBackoffNs(1_000_000)  // 1ms
                .retransmitUnicastDelayNs(100_000);   // 100us
    }

    /**
     * The channel a member replicates the log of the leader and its snapshots over. The leader's archive opens one
     * publication on it per attempt, with the log's term length: three terms of 64m, and its driver writes to every page
     * of them before anything is sent, unless the channel says sparse. A follower gives an attempt up when the log has not
     * advanced within the leader heartbeat timeout. On a busy host these buffers used up most of that time, and every
     * attempt given up left the leader's driver more of them to write. Sparse, a page is written when the replay reaches
     * it. The follower's own buffer of the replication and the live log's buffers are written in full as before.
     */
    static String replicationChannel(final String hostname)
    {
        return "aeron:udp?endpoint=" + hostname + ":0|term-length=" + TransportConfig.logTermLength() + "|sparse=true";
    }

    /**
     * Create a new ClusterConfig. This call allows for 2 separate lists of hostnames, so that there can be 'external'
     * addresses for ingress requests and 'internal' addresses that will handle all the cluster replication and
     * control traffic.
     *
     * @param startingMemberId   id for the first member in the list of entries.
     * @param memberId           id for this node.
     * @param ingressHostnames   list of hostnames that will receive ingress request traffic.
     * @param clusterHostnames   list of hostnames that will receive cluster traffic.
     * @param portBase           base port to derive remaining ports from.
     * @param parentDir          directory under which the persistent directories will be created.
     * @param clusteredService   instance of the clustered service that will run with this configuration.
     * @param additionalServices instances of additional clustered services that will run with this configuration.
     * @param env                the lookup of the member's credential ({@code ME_AUTH_CREDENTIAL}): {@code System::getenv}
     *                           in production, a map of its own for an in-process test member
     * @return configuration that wraps all aeron service configuration.
     */
    public static ClusterConfig create(
            final java.util.function.Function<String, String> env,
            final int startingMemberId,
            final int memberId,
            final List<String> ingressHostnames,
            final List<String> clusterHostnames,
            final int portBase,
            final File parentDir,
            final ClusteredService clusteredService,
            final ClusteredService... additionalServices)
    {
        if (memberId < startingMemberId || (startingMemberId + ingressHostnames.size()) <= memberId)
        {
            throw new IllegalArgumentException(
                    "memberId=" + memberId + " is invalid, should be " + startingMemberId +
                            " <= memberId < " + startingMemberId + ingressHostnames.size());
        }
        // S4 R-C3: the removed launch-mode settings refuse the boot (exit 78) before any Aeron component.
        refuseRemovedSettings();
        // Both archive control channels listen on a named address, never a wildcard: the member archive on this
        // member's CLUSTER_ADDRESSES entry, the journal archive on SETTLEMENT_JOURNAL_ARCHIVE_BIND. Exit 78, before
        // anything is read from disk or launched.
        refuseWildcardBind("CLUSTER_ADDRESSES entry of member " + memberId,
                clusterHostnames.get(memberId - startingMemberId));
        refuseWildcardBind(com.match.infrastructure.journal.SettlementJournalRuntime.ARCHIVE_BIND_ENV,
                System.getenv(com.match.infrastructure.journal.SettlementJournalRuntime.ARCHIVE_BIND_ENV), true);
        // The cluster time unit (CLUSTER_TIME_UNIT, no default): the one source of the consensus module's clock. A
        // missing or misspelled value, or -Daeron.cluster.clock, refuses here (exit 78) before any Aeron component.
        final com.openexchange.cluster.time.ClusterTimeUnitSetting timeUnit =
                com.openexchange.cluster.time.ClusterTimeUnitSetting.fromEnv();
        // MATCH_MAX_CLIENT_SESSIONS, no default: a missing or out-of-range value refuses here (exit 78) as well.
        final int maxClientSessions = maxClientSessions(System.getenv(MAX_CLIENT_SESSIONS_ENV),
                System.getProperty(MAX_CLIENT_SESSIONS_PROP));

        final String clusterMembers = clusterMembers(startingMemberId, ingressHostnames, clusterHostnames, portBase);

        final String aeronDirName = CommonContext.getAeronDirectoryName() + "-" + memberId + "-driver";
        final File baseDir = new File(parentDir, "aeron-cluster-" + memberId);

        final String ingressHostname = ingressHostnames.get(memberId - startingMemberId);
        final String hostname = clusterHostnames.get(memberId - startingMemberId);

        final MediaDriver.Context mediaDriverContext = embeddedDriver(aeronDirName);

        // The node-local key table (ME_AUTH_KEYS from env only), loaded once: the consensus module judges every
        // cluster session by it, and both archives judge their remote readers by it. A malformed table throws here; a
        // set -Dmatch.auth.keys (any value) is refused: exit 78, the message names the property, never a value.
        final com.openexchange.cluster.auth.AuthKeyTable keys;
        try {
            keys = com.openexchange.cluster.auth.AuthKeyTable.fromEnvironment(
                    com.match.infrastructure.auth.MatchAuth.POLICY, java.util.Objects.requireNonNull(env, "env"));
        } catch (final IllegalStateException setProperty) {
            throw new SettingRefusedException(setProperty.getMessage());
        }
        // This member's REPLICA credential (ME_AUTH_CREDENTIAL from env only, required): what its archive presents to a
        // peer's archive when it replicates log or snapshots from it. Unset, another class, not in the table or a set
        // -Dmatch.auth.credential: exit 78.
        final com.openexchange.cluster.auth.ClusterCredentials peerCredentials;
        try {
            peerCredentials = com.match.infrastructure.auth.MatchAuth.requirePeerCredential(env, keys);
        } catch (final IllegalStateException e) {
            throw new SettingRefusedException(e.getMessage());
        }
        // The member archive's authority: the engine's own clients present the in-process owner credential and may
        // send any request; a remote REPLICA reader may replay and read the catalog; nothing else is admitted
        // (ArchiveAuthority).
        final com.match.infrastructure.auth.ArchiveAuthority archiveAuthority =
                com.match.infrastructure.auth.ArchiveAuthority.member(keys);
        final com.match.infrastructure.auth.ArchiveAuthMetrics archiveAuthMetrics =
                new com.match.infrastructure.auth.ArchiveAuthMetrics(archiveAuthority);

        final AeronArchive.Context replicationArchiveContext = new AeronArchive.Context()
                .controlResponseChannel("aeron:udp?endpoint=" + hostname + ":0")
                .credentialsSupplier(peerCredentials.archiveSupplier());

        // ==================== ULTRA-LOW LATENCY ARCHIVE CONFIG ====================
        final Archive.Context archiveContext = new Archive.Context()
                .aeronDirectoryName(aeronDirName)
                .archiveDir(new File(baseDir, ARCHIVE_SUB_DIR))
                .controlChannel(udpChannel(memberId, hostname, portBase))
                .archiveClientContext(replicationArchiveContext)
                .localControlChannel(LOCAL_CONTROL_CHANNEL)
                .sessionLivenessCheckIntervalNs(SESSION_LIVENESS_CHECK_INTERVAL_NS)
                .replicationChannel("aeron:udp?endpoint=" + hostname + ":0|term-length="
                        + TransportConfig.logTermLength())
                // Disable events for lower latency
                .recordingEventsEnabled(false)
                // Threading follows TRANSPORT_DRIVER_THREADING (DEDICATED default = low latency;
                // SHARED collapses the archive's recorder/replayer/conductor onto one thread on
                // constrained hosts).
                .threadingMode(archiveThreadingMode(TransportConfig.driverThreadingMode()))
                // Catalog and segment sizes
                .catalogCapacity(1024 * 1024)  // 1MB catalog for more recordings
                // Segment length sets archive RECLAMATION granularity, not throughput:
                // purgeSegments can only delete whole inactive segment files. 1GB
                // segments meant nothing was reclaimable until the log passed 1GB.
                // 64MB = multiple of the 16MB term buffer, reclaimable in usable units.
                .segmentFileLength(64 * 1024 * 1024)
                // Max concurrent recordings/replays
                .maxConcurrentRecordings(10)
                .maxConcurrentReplays(10);
        archiveAuthority.install(archiveContext);

        // The engine's own client of the member archive (the consensus module, every service container, and what
        // clones their contexts: the snapshot check, the log pruner, the catch-up watchdog's own read): the owner.
        final AeronArchive.Context aeronArchiveContext = new AeronArchive.Context()
                .lock(NoOpLock.INSTANCE)
                .controlRequestChannel(archiveContext.localControlChannel())
                .controlRequestStreamId(archiveContext.localControlStreamId())
                .controlResponseChannel(archiveContext.localControlChannel())
                .credentialsSupplier(archiveAuthority.ownerCredentials())
                .aeronDirectoryName(aeronDirName);

        // Snapshot channel term-length is configurable (TRANSPORT_SNAPSHOT_TERM_LENGTH):
        // a snapshot publication maps a fresh 3-term buffer per cycle, so 64m = 192MB in
        // /dev/shm every snapshot. On a co-located box (two clusters, one tmpfs) that
        // exhausts the archive and fails the snapshot; nothing prunes, the log grows.
        // Small/co-located hosts set this down (snapshots are ~6MB); default stays 64m
        // (8MB max message) to preserve prod behavior. See TransportConfig#snapshotTermLength.
        final String snapshotChannel = "aeron:ipc?term-length=" + TransportConfig.snapshotTermLength();

        // ==================== ULTRA-LOW LATENCY CONSENSUS MODULE CONFIG ====================
        final ConsensusModule.Context consensusModuleContext = new ConsensusModule.Context()
                .clusterMemberId(memberId)
                .clusterMembers(clusterMembers)
                .clusterDir(new File(baseDir, CLUSTER_SUB_DIR))
                .archiveContext(aeronArchiveContext.clone())
                .serviceCount(1 + additionalServices.length)
                .replicationChannel(replicationChannel(hostname))
                .snapshotChannel(snapshotChannel)
                // TRANSPORT_CONSENSUS_TERM_LENGTH (default 1m): Aeron's default consensus channel names no term, so it
                // took the driver's 16m (two publications and two images of 48 MB per member of three)
                .consensusChannel(com.openexchange.cluster.ConsensusChannel.fromEnvironment().uri())
                // Idle strategy for consensus
                .idleStrategySupplier(org.agrona.concurrent.BusySpinIdleStrategy::new)
                // NOTE: leaderHeartbeatIntervalNs / leaderHeartbeatTimeoutNs / electionTimeoutNs /
                // startupCanvassTimeoutNs / terminationTimeoutNs / sessionTimeoutNs are set in
                // AeronCluster.java to keep all cluster timing in one place.
                // Log buffer size
                .logFragmentLimit(64)  // Process more fragments per work cycle
                // Wheel timer tick resolution
                .wheelTickResolutionNs(1_000_000)  // 1ms tick resolution
                .ticksPerWheel(1024)  // More ticks for finer granularity
                .maxConcurrentSessions(maxClientSessions)
                // The clock of the configured unit; the engine binds the unit the log reports and cross-checks it.
                .clusterClock(timeUnit.newClock());

        // Every session authenticates against the node-local key table (ME_AUTH_KEYS) and the minted principal
        // rides SessionOpen to every member.
        // Always on, on every behaviour: an empty table rejects everyone, loudly; a malformed table
        // throws here, so the node never starts with a partial table. BackupQuery, HeartbeatRequest,
        // StandbySnapshot and AdminRequest pass the class table: REPLICA may BackupQuery, nothing else.
        // One instance of each; Aeron calls each supplier once per consensus module. Their /metrics series are
        // rendered here (AuthMetrics) and handed to the service as text: the service holds no authenticator.
        final com.openexchange.cluster.auth.ClusterAuthenticator authenticator =
                com.match.infrastructure.auth.MatchAuth.authenticator(keys, consensusModuleContext::sessionTimeoutNs);
        final com.openexchange.cluster.auth.ClassAuthorisationService authorisation =
                com.match.infrastructure.auth.MatchAuth.authorisationService();
        consensusModuleContext
                .authenticatorSupplier(() -> authenticator)
                .authorisationServiceSupplier(() -> authorisation);

        if (clusteredService instanceof AppClusteredService engineService) {
            // The probe and metrics port follows the member ports' rule; a METRICS_PORT that disagrees refuses the
            // boot here, before any Aeron component exists.
            engineService.nodeEndpointPort(nodeEndpointPort(memberId, portBase));
            engineService.readinessConsensus(consensusModuleContext);
            engineService.authMetrics(new com.match.infrastructure.auth.AuthMetrics(authenticator, authorisation)::render);
            engineService.archiveAuthMetrics(archiveAuthMetrics::render);
            engineService.clusterTimeUnit(timeUnit);
            engineService.memberId(memberId);
        }

        final List<ClusteredServiceContainer.Context> serviceContexts = new ArrayList<>();

        // ==================== ULTRA-LOW LATENCY SERVICE CONTAINER CONFIG ====================
        final ClusteredServiceContainer.Context clusteredServiceContext = new ClusteredServiceContainer.Context()
                .aeronDirectoryName(aeronDirName)
                .archiveContext(aeronArchiveContext.clone())
                .clusterDir(new File(baseDir, CLUSTER_SUB_DIR))
                .clusteredService(clusteredService)
                .serviceId(0)
                // Idle strategy: BusySpin for lowest latency
                .idleStrategySupplier(org.agrona.concurrent.BusySpinIdleStrategy::new)
                // Snapshot duration threshold (trigger warning if snapshot takes too long)
                .snapshotDurationThresholdNs(5_000_000_000L)  // 5 seconds
                // Snapshot channel: 64MB term buffer -> 8MB max message size
                .snapshotChannel(snapshotChannel);
        serviceContexts.add(clusteredServiceContext);

        for (int i = 0; i < additionalServices.length; i++)
        {
            final ClusteredServiceContainer.Context additionalServiceContext = new ClusteredServiceContainer.Context()
                    .aeronDirectoryName(aeronDirName)
                    .archiveContext(aeronArchiveContext.clone())
                    .clusterDir(new File(baseDir, CLUSTER_SUB_DIR))
                    .clusteredService(additionalServices[i])
                    .serviceId(i + 1)
                    .idleStrategySupplier(org.agrona.concurrent.BusySpinIdleStrategy::new)
                    .snapshotDurationThresholdNs(5_000_000_000L)
                    .snapshotChannel(snapshotChannel);
            serviceContexts.add(additionalServiceContext);
        }

        final ClusterConfig config = new ClusterConfig(
                memberId,
                ingressHostname,
                hostname,
                mediaDriverContext,
                archiveContext,
                aeronArchiveContext,
                consensusModuleContext,
                serviceContexts);
        if (clusteredService instanceof AppClusteredService engineService)
        {
            config.engineService = engineService;
            engineService.memberArchiveId(archiveContext::archiveId);
            // the follower retention floor reads the leader's log start from the leader's member archive as a REPLICA
            // reader: the same credential this member's archive presents for replication. It stays in this closure;
            // the service gets the wiring, never the credential.
            final io.aeron.security.CredentialsSupplier floorCredentials = peerCredentials.archiveSupplier();
            engineService.retentionFloor((pruner, cluster, isLeader) -> pruner.reportWatermark(
                    com.openexchange.cluster.ClusterMemberPositions.from(cluster.aeron(), cluster.context()),
                    isLeader, floorCredentials));
            // the images of the other followers, read with the same credential
            engineService.peerArchives(peerArchives(floorCredentials));
        }
        config.keys = keys;
        config.peerCredentials = peerCredentials;
        config.archiveAuthority = archiveAuthority;
        config.archiveAuthMetrics = archiveAuthMetrics;
        config.applyMemberCompat();
        return config;
    }

    /** The readers of a peer's images, each presenting {@code credentials} (this member's REPLICA credential). */
    static MatchShadowMode.PeerArchives peerArchives(final io.aeron.security.CredentialsSupplier credentials)
    {
        java.util.Objects.requireNonNull(credentials, "credentials");
        return new MatchShadowMode.PeerArchives()
        {
            @Override
            public com.openexchange.cluster.member.MemberShadowHousekeeping housekeeping(
                    final MatchMemberShadowEngine engine, final File clusterDir,
                    final AeronArchive.Context archiveContext, final int clusterId,
                    final com.openexchange.cluster.member.SnapshotModeSettings settings,
                    final com.openexchange.cluster.member.SnapshotModeCounters snapshotCounters,
                    final com.openexchange.cluster.shadow.ShadowCounters shadowCounters,
                    final com.openexchange.cluster.shadow.ShadowVerdicts verdicts,
                    final java.util.function.LongSupplier genesisId, final org.agrona.ErrorHandler fatalErrors,
                    final com.openexchange.cluster.shadow.ShadowPullSettings pullSettings, final String responseHost,
                    final java.util.function.BooleanSupplier leaderNow, final String pullerThreadName)
            {
                return new com.openexchange.cluster.member.MemberShadowHousekeeping(engine, clusterDir, archiveContext,
                        clusterId, settings, snapshotCounters, shadowCounters, verdicts,
                        new com.openexchange.cluster.shadow.ShadowHousekeeping.Counters(), genesisId, fatalErrors,
                        pullSettings, responseHost, credentials, leaderNow, pullerThreadName);
            }

            @Override
            public com.openexchange.cluster.member.ShadowRestore.StartupPull startupPull(
                    final com.openexchange.cluster.shadow.ShadowPullSettings pullSettings, final String responseHost,
                    final java.util.function.BooleanSupplier leaderNow,
                    final java.util.function.Consumer<String> status,
                    final java.util.function.Consumer<com.openexchange.cluster.shadow.ShadowPuller> created)
            {
                return new com.openexchange.cluster.member.ShadowRestore.StartupPull(pullSettings, responseHost,
                        credentials, leaderNow, status, created);
            }
        };
    }

    /** The node-local key table the consensus module and both archives judge sessions by. */
    public com.openexchange.cluster.auth.AuthKeyTable keys()
    {
        return keys;
    }

    /** This member's REPLICA credential, presented to its peers' archives (replication, the boot's log-start read). */
    public com.openexchange.cluster.auth.ClusterCredentials peerCredentials()
    {
        return peerCredentials;
    }

    /** The archives' authority counters as /metrics text; the journal runtime adds its archive's authority. */
    public com.match.infrastructure.auth.ArchiveAuthMetrics archiveAuthMetrics()
    {
        return archiveAuthMetrics;
    }

    /** The member archive's authenticator and authorisation service, and its owner credential. */
    public com.match.infrastructure.auth.ArchiveAuthority archiveAuthority()
    {
        return archiveAuthority;
    }

    // ==================== S4: removed launch-mode settings ====================

    public static final String ENGINE_IMPL_ENV = "MATCH_ENGINE_IMPL";
    public static final String ENGINE_IMPL_PROP = "match.engine.impl";
    public static final String BOOK_CAPACITY_ENV = "MATCH_ENGINE_BOOK_CAPACITY";
    public static final String BOOK_CAPACITY_PROP = "match.engine.book.capacity";
    /** The send address of the member's channels, once a setting (see {@link #removedSettingsRefusal}). */
    /**
     * How many client sessions the consensus module holds at once, the ones still connecting included; the leader
     * refuses the next one. Every bridge, market data reader and operator tool holds one. A process that died without
     * a close keeps its session until the session timeout ({@code InfrastructureConstants.SESSION_TIMEOUT_NS}, 10 s),
     * so a restart of everything needs twice that number for a moment. Only a connect is judged by it: a member
     * restores a snapshot with more open sessions than this and keeps them.
     */
    public static final String MAX_CLIENT_SESSIONS_ENV = "MATCH_MAX_CLIENT_SESSIONS";
    public static final String MAX_CLIENT_SESSIONS_PROP = "match.max.client.sessions";
    static final int MIN_CLIENT_SESSIONS = 16;
    static final int MAX_CLIENT_SESSIONS = 1024;

    static final String SEND_INTERFACE_ENV = "TRANSPORT_INTERFACE";
    static final String SEND_INTERFACE_PROP = "transport.interface";

    /**
     * A setting the node no longer reads refuses the boot. Thrown before any Aeron component exists;
     * the launcher stops with {@link com.openexchange.cluster.EngineLifecycle#EXIT_CONFIG} (78), which
     * the units never restart: the recovery is to unset it.
     */
    public static final class SettingRefusedException extends IllegalStateException
    {
        public SettingRefusedException(final String message)
        {
            super(message);
        }
    }

    /**
     * The refusal for the removed settings, null when none is set. The old launch switch is not among
     * them: it is no longer a setting at all, so {@code Main} refuses it as an unknown name.
     *
     * <p>The send address is refused because the consensus module writes the parameters of its egress channel into
     * each client session's response channel, and the session carries that channel to every later leader: an address
     * of one member there makes the next leader send from an address it does not hold, and no client keeps its
     * session.</p>
     *
     * <p>Pure: {@code get} reads one name (an environment variable or a system property) and returns null
     * when it is unset.</p>
     */
    static String removedSettingsRefusal(final java.util.function.UnaryOperator<String> get)
    {
        for (final String name : new String[] {ENGINE_IMPL_ENV, ENGINE_IMPL_PROP, BOOK_CAPACITY_ENV, BOOK_CAPACITY_PROP})
        {
            if (get.apply(name) != null)
            {
                return name + " is no longer read: the implementation and the capacity come from the replicated"
                        + " EngineConfig; unset it";
            }
        }
        for (final String name : new String[] {SEND_INTERFACE_ENV, SEND_INTERFACE_PROP})
        {
            if (get.apply(name) != null)
            {
                return name + " is no longer read: a client session would keep this member's address after a leader"
                        + " change and the next leader could not send from it; unset it, the host's routes choose the"
                        + " send address";
            }
        }
        return null;
    }

    /**
     * The refusal of an archive control listen address that is a wildcard, null when {@code value} names one host.
     * Wildcards: empty or blank, {@code *}, and any IP literal of the any-local address ({@code 0.0.0.0}, {@code 0},
     * {@code ::}, {@code [::]}, {@code 0:0:0:0:0:0:0:0}). A host name is never resolved here.
     *
     * @param unsetAllowed true when an unset value (null) has a named default (the journal archive's localhost)
     */
    public static String wildcardBindRefusal(final String setting, final String value, final boolean unsetAllowed)
    {
        if (value == null)
        {
            return unsetAllowed ? null : setting + " is not set: an archive control channel needs a named address";
        }
        final String v = value.trim();
        boolean wildcard = v.isEmpty() || "*".equals(v);
        if (!wildcard)
        {
            final String literal = v.startsWith("[") && v.endsWith("]") ? v.substring(1, v.length() - 1) : v;
            if (literal.matches("[0-9.]+") || literal.indexOf(':') >= 0)
            {
                try
                {
                    // an IP literal: parsed, never looked up
                    wildcard = java.net.InetAddress.getByName(literal).isAnyLocalAddress();
                }
                catch (final java.net.UnknownHostException e)
                {
                    return setting + "='" + v + "' is not an address an archive control channel can listen on";
                }
            }
        }
        return wildcard ? setting + "='" + v + "' is a wildcard: an archive control channel listens on this"
                + " member's own address (its CLUSTER_ADDRESSES entry), never on every interface" : null;
    }

    /** {@link #wildcardBindRefusal} thrown as a {@link SettingRefusedException} (exit 78). */
    public static void refuseWildcardBind(final String setting, final String value, final boolean unsetAllowed)
    {
        final String refusal = wildcardBindRefusal(setting, value, unsetAllowed);
        if (refusal != null)
        {
            throw new SettingRefusedException(refusal);
        }
    }

    /** The {@link #MAX_CLIENT_SESSIONS_ENV} value, the environment before the property; there is no default. */
    static int maxClientSessions(final String env, final String property)
    {
        final String range = " (" + MIN_CLIENT_SESSIONS + ".." + MAX_CLIENT_SESSIONS + ")";
        final String raw = env == null || env.isBlank() ? property : env;
        if (raw == null || raw.isBlank())
        {
            throw new SettingRefusedException("setting refused: " + MAX_CLIENT_SESSIONS_ENV + " is required" + range);
        }
        if (!raw.matches("[0-9]{1,9}"))
        {
            throw new SettingRefusedException("setting refused: " + MAX_CLIENT_SESSIONS_ENV + "=" + raw
                    + ": not a whole number" + range);
        }
        final int n = Integer.parseInt(raw);
        if (n < MIN_CLIENT_SESSIONS || n > MAX_CLIENT_SESSIONS)
        {
            throw new SettingRefusedException("setting refused: " + MAX_CLIENT_SESSIONS_ENV + "=" + raw
                    + ": out of range" + range);
        }
        return n;
    }

    static void refuseWildcardBind(final String setting, final String value)
    {
        refuseWildcardBind(setting, value, false);
    }

    /** {@link #removedSettingsRefusal} over this process's environment (the upper-case names) and properties. */
    static void refuseRemovedSettings()
    {
        final String refusal = removedSettingsRefusal(
                name -> name.indexOf('.') >= 0 ? System.getProperty(name) : System.getenv(name));
        if (refusal != null)
        {
            throw new SettingRefusedException(refusal);
        }
    }

    // ==================== S4: member version ====================

    /**
     * The member version every context carries and the refusal its validator runs (production:
     * {@code MemberCompat.fatalOnRefusal(lifecycle, build)}: exit 78 for this member's own log or
     * snapshot, 1 for what another member sends). One validator instance for the
     * consensus module and every service container, recording accepted versions in
     * {@code <clusterDir>/member-compat.seen}. Call after the base directory is final ({@link #baseDir}
     * re-applies it).
     */
    public void memberCompat(
            final com.openexchange.cluster.MemberCompat own, final com.openexchange.cluster.MemberCompat.Refusal onRefusal)
    {
        this.memberCompat = java.util.Objects.requireNonNull(own, "own");
        this.memberCompatRefusal = java.util.Objects.requireNonNull(onRefusal, "onRefusal");
        applyMemberCompat();
    }

    /** The member version the contexts carry. */
    public com.openexchange.cluster.MemberCompat memberCompat()
    {
        return memberCompat;
    }

    private void applyMemberCompat()
    {
        com.openexchange.cluster.MemberCompat.install(consensusModuleContext, clusteredServiceContexts, memberCompat,
                memberCompatRefusal);
        if (engineService != null)
        {
            engineService.memberCompat = memberCompat;
        }
    }

    /**
     * Create a new ClusterConfig. This call allows for 2 separate lists of hostnames, so that there can be 'external'
     * addresses for ingress requests and 'internal' addresses that will handle all the cluster replication and
     * control traffic.
     *
     * @param nodeId             id for this node.
     * @param ingressHostnames   list of hostnames that will receive ingress request traffic.
     * @param clusterHostnames   list of hostnames that will receive cluster traffic.
     * @param portBase           base port to derive remaining ports from.
     * @param clusteredService   instance of the clustered service that will run with this configuration.
     * @param additionalServices instances of additional clustered services that will run with this configuration.
     * @return configuration that wraps all aeron service configuration.
     */
    public static ClusterConfig create(
            final java.util.function.Function<String, String> env,
            final int nodeId,
            final List<String> ingressHostnames,
            final List<String> clusterHostnames,
            final int portBase,
            final ClusteredService clusteredService,
            final ClusteredService... additionalServices)
    {
        return create(
                env,
                0,
                nodeId,
                ingressHostnames,
                clusterHostnames,
                portBase,
                new File(System.getProperty("user.dir")),
                clusteredService,
                additionalServices);
    }

    /**
     * Create a new ClusterConfig. This only supports a single lists of hostnames.
     *
     * @param nodeId           id for this node.
     * @param hostnames        list of hostnames that will receive ingress request and cluster traffic.
     * @param portBase         base port to derive remaining ports from.
     * @param clusteredService instance of the clustered service that will run on this node.
     * @return configuration that wraps the detailed aeron service configuration.
     */
    public static ClusterConfig create(
            final java.util.function.Function<String, String> env,
            final int nodeId,
            final List<String> hostnames,
            final int portBase,
            final ClusteredService clusteredService)
    {
        return create(env, nodeId, hostnames, hostnames, portBase, clusteredService);
    }

    /**
     * Set the same error handler for all contexts.
     *
     * @param errorHandler to receive errors.
     */
    public void errorHandler(final ErrorHandler errorHandler)
    {
        this.mediaDriverContext.errorHandler(errorHandler);
        this.archiveContext.errorHandler(errorHandler);
        this.aeronArchiveContext.errorHandler(errorHandler);
        this.consensusModuleContext.errorHandler(errorHandler);
        this.clusteredServiceContexts.forEach((ctx) -> ctx.errorHandler(errorHandler));
    }

    /**
     * The threads of every agent the contexts launch.
     *
     * @param agentThreads makes them.
     */
    public void agentThreads(final java.util.concurrent.ThreadFactory agentThreads)
    {
        this.mediaDriverContext.conductorThreadFactory(agentThreads).senderThreadFactory(agentThreads)
                .receiverThreadFactory(agentThreads).sharedThreadFactory(agentThreads)
                .sharedNetworkThreadFactory(agentThreads).nativeResourceAgentThreadFactory(agentThreads);
        this.archiveContext.threadFactory(agentThreads).recorderThreadFactory(agentThreads)
                .replayerThreadFactory(agentThreads);
        this.consensusModuleContext.threadFactory(agentThreads);
        this.clusteredServiceContexts.forEach((ctx) -> ctx.threadFactory(agentThreads));
    }

    /**
     * Set the same idle strategy supplier for all contexts: media driver threads (embedded
     * mode only; an external driver reads its own driver.properties), archive, consensus module and
     * every service container. Each agent gets its own instance from the supplier.
     *
     * @param supplier of idle strategies.
     */
    public void idleStrategySupplier(final java.util.function.Supplier<org.agrona.concurrent.IdleStrategy> supplier)
    {
        idleStrategySupplier(supplier, supplier);
    }

    /**
     * As {@link #idleStrategySupplier(java.util.function.Supplier)}, with the archive's own supplier.
     *
     * @param supplier of idle strategies.
     * @param archive  supplier for the archive's agents, see {@link TransportConfig#archiveIdleStrategySupplier()}.
     */
    public void idleStrategySupplier(final java.util.function.Supplier<org.agrona.concurrent.IdleStrategy> supplier,
                                     final java.util.function.Supplier<org.agrona.concurrent.IdleStrategy> archive)
    {
        this.mediaDriverContext
                .conductorIdleStrategy(supplier.get())
                .senderIdleStrategy(supplier.get())
                .receiverIdleStrategy(supplier.get())
                .sharedIdleStrategy(supplier.get());
        this.archiveContext
                .idleStrategySupplier(archive::get)
                .recorderIdleStrategySupplier(archive::get)
                .replayerIdleStrategySupplier(archive::get);
        this.consensusModuleContext.idleStrategySupplier(supplier::get);
        this.clusteredServiceContexts.forEach((ctx) -> ctx.idleStrategySupplier(supplier::get));
    }

    /**
     * Set the aeron directory for all configuration contexts.
     *
     * @param aeronDir directory to use for aeron.
     */
    public void aeronDirectoryName(final String aeronDir)
    {
        this.mediaDriverContext.aeronDirectoryName(aeronDir);
        this.archiveContext.aeronDirectoryName(aeronDir);
        this.aeronArchiveContext.aeronDirectoryName(aeronDir);
        this.consensusModuleContext.aeronDirectoryName(aeronDir);
        this.clusteredServiceContexts.forEach(ctx -> ctx.aeronDirectoryName(aeronDir));
    }

    /**
     * Set the base directory for cluster and archive.
     *
     * @param baseDir parent directory to be used for archive and cluster stored data.
     */
    public void baseDir(final File baseDir)
    {
        this.archiveContext.archiveDir(new File(baseDir, ARCHIVE_SUB_DIR));
        this.consensusModuleContext.clusterDir(new File(baseDir, CLUSTER_SUB_DIR));
        this.clusteredServiceContexts.forEach((ctx) -> ctx.clusterDir(new File(baseDir, CLUSTER_SUB_DIR)));
        applyMemberCompat();
    }

    /**
     * Gets the configuration's media driver context.
     *
     * @return configured {@link io.aeron.driver.MediaDriver.Context}.
     * @see io.aeron.driver.MediaDriver.Context
     */
    public MediaDriver.Context mediaDriverContext()
    {
        return mediaDriverContext;
    }

    /**
     * Gets the configuration's archive context.
     *
     * @return configured {@link io.aeron.archive.Archive.Context}.
     * @see io.aeron.archive.Archive.Context
     */
    public Archive.Context archiveContext()
    {
        return archiveContext;
    }

    /**
     * Gets the configuration's aeron archive context.
     *
     * @return configured {@link io.aeron.archive.Archive.Context}.
     * @see io.aeron.archive.client.AeronArchive.Context
     */
    public AeronArchive.Context aeronArchiveContext()
    {
        return aeronArchiveContext;
    }

    /**
     * Gets the configuration's consensus module context.
     *
     * @return configured {@link io.aeron.cluster.ConsensusModule.Context}.
     * @see io.aeron.cluster.ConsensusModule.Context
     */
    public ConsensusModule.Context consensusModuleContext()
    {
        return consensusModuleContext;
    }

    /**
     * Gets the configuration's clustered service container context.
     *
     * @return configured {@link io.aeron.cluster.service.ClusteredServiceContainer.Context}.
     * @see io.aeron.cluster.service.ClusteredServiceContainer.Context
     */
    public ClusteredServiceContainer.Context clusteredServiceContext()
    {
        return clusteredServiceContexts.get(0);
    }

    /**
     * Gets the configuration's list of clustered service container contexts.
     *
     * @return configured list of {@link io.aeron.cluster.service.ClusteredServiceContainer.Context}.
     * @see io.aeron.cluster.service.ClusteredServiceContainer.Context
     */
    public List<ClusteredServiceContainer.Context> clusteredServiceContexts()
    {
        return clusteredServiceContexts;
    }

    /**
     * memberId of this node.
     *
     * @return memberId.
     */
    public int memberId()
    {
        return memberId;
    }

    /**
     * Hostname of this node that will receive ingress traffic.
     *
     * @return ingress hostname.
     */
    public String ingressHostname()
    {
        return ingressHostname;
    }

    /**
     * Hostname of this node that will receive cluster traffic.
     *
     * @return cluster hostname
     */
    public String clusterHostname()
    {
        return clusterHostname;
    }

    /**
     * String representing the cluster members configuration which can be used for
     * {@link io.aeron.cluster.ClusterMember#parse(String)}.
     *
     * @param ingressHostnames of the cluster members.
     * @param clusterHostnames of the cluster members internal address (can be the same as 'hostnames').
     * @param portBase         initial port to derive other port from via appropriate node id and offset.
     * @return the String which can be used for {@link io.aeron.cluster.ClusterMember#parse(String)}.
     */
    public static String clusterMembers(
            final List<String> ingressHostnames, final List<String> clusterHostnames, final int portBase)
    {
        return clusterMembers(0, ingressHostnames, clusterHostnames, portBase);
    }

    /**
     * String representing the cluster members configuration which can be used for
     * {@link io.aeron.cluster.ClusterMember#parse(String)}.
     *
     * @param startingMemberId first memberId to be used in the list of clusterMembers. The memberId will increment by 1
     *                         from that value for each entry.
     * @param ingressHostnames of the cluster members.
     * @param clusterHostnames of the cluster members internal address (can be the same as 'hostnames').
     * @param portBase         initial port to derive other port from via appropriate node id and offset.
     * @return the String which can be used for {@link io.aeron.cluster.ClusterMember#parse(String)}.
     */
    public static String clusterMembers(
            final int startingMemberId,
            final List<String> ingressHostnames,
            final List<String> clusterHostnames,
            final int portBase)
    {
        if (ingressHostnames.size() != clusterHostnames.size())
        {
            throw new IllegalArgumentException("ingressHostnames and clusterHostnames must be the same size");
        }

        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ingressHostnames.size(); i++)
        {
            final int memberId = i + startingMemberId;
            sb.append(memberId);
            sb.append(',').append(endpoint(memberId, ingressHostnames.get(i), portBase, CLIENT_FACING_PORT_OFFSET));
            sb.append(',').append(endpoint(memberId, clusterHostnames.get(i), portBase, MEMBER_FACING_PORT_OFFSET));
            sb.append(',').append(endpoint(memberId, clusterHostnames.get(i), portBase, LOG_PORT_OFFSET));
            sb.append(',').append(endpoint(memberId, clusterHostnames.get(i), portBase, TRANSFER_PORT_OFFSET));
            sb.append(',').append(endpoint(memberId, clusterHostnames.get(i), portBase, ARCHIVE_CONTROL_PORT_OFFSET));
            sb.append('|');
        }

        return sb.toString();
    }

    /**
     * Ingress endpoints generated from a list of hostnames.
     *
     * @param hostnames              for the cluster members.
     * @param portBase               Base port for the cluster
     * @param clientFacingPortOffset Offset for the client facing port
     * @return a formatted string of ingress endpoints for connecting to a cluster.
     */
    public static String ingressEndpoints(
            final List<String> hostnames,
            final int portBase,
            final int clientFacingPortOffset)
    {
        return ingressEndpoints(0, hostnames, portBase, clientFacingPortOffset);
    }


    /**
     * Ingress endpoints generated from a list of hostnames.
     *
     * @param startingMemberId       first memberId to be used when generating the ports.
     * @param hostnames              for the cluster members.
     * @param portBase               Base port for the cluster
     * @param clientFacingPortOffset Offset for the client facing port
     * @return a formatted string of ingress endpoints for connecting to a cluster.
     */
    public static String ingressEndpoints(
            final int startingMemberId,
            final List<String> hostnames,
            final int portBase,
            final int clientFacingPortOffset)
    {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hostnames.size(); i++)
        {
            final int memberId = i + startingMemberId;
            sb.append(memberId).append('=');
            sb.append(hostnames.get(i)).append(':').append(calculatePort(memberId, portBase, clientFacingPortOffset));
            sb.append(',');
        }

        sb.setLength(sb.length() - 1);

        return sb.toString();
    }

    /**
     * Calculates a port for use with a node based on a specific offset. Can be used with the predefined offsets, e.g.
     * {@link ClusterConfig#ARCHIVE_CONTROL_PORT_OFFSET} or with custom offsets. For custom offsets select a value
     * larger than the largest predefined offset, and smaller than the configured stride when there is one.
     *
     * <p>The arithmetic lives in {@link com.openexchange.cluster.ClusterPorts} because every client
     * of the cluster derives these same numbers independently. By default every member listens on the SAME
     * ports, one member per address; {@code CLUSTER_PORT_STRIDE=100} restores the layout where several members
     * share a host.
     *
     * @param nodeId   The id for the member of the cluster.
     * @param portBase The port base to be used.
     * @param offset   The offset to add onto the port base
     * @return a calculated port, which should be unique for the specified criteria.
     */
    public static int calculatePort(final int nodeId, final int portBase, final int offset)
    {
        return com.openexchange.cluster.ClusterPorts.port(nodeId, portBase, offset);
    }

    private static String udpChannel(final int nodeId, final String hostname, final int portBase)
    {
        final int port = calculatePort(nodeId, portBase, ClusterConfig.ARCHIVE_CONTROL_PORT_OFFSET);
        return "aeron:udp?endpoint=" + hostname + ":" + port;
    }

    private static String endpoint(final int nodeId, final String hostname, final int portBase, final int portOffset)
    {
        return hostname + ":" + calculatePort(nodeId, portBase, portOffset);
    }

    /** Map the transport-neutral threading knob to the media driver's ThreadingMode. */
    private static ThreadingMode driverThreadingMode(final TransportConfig.DriverThreading mode)
    {
        switch (mode)
        {
            case SHARED:
                return ThreadingMode.SHARED;
            case SHARED_NETWORK:
                return ThreadingMode.SHARED_NETWORK;
            case DEDICATED:
            default:
                return ThreadingMode.DEDICATED;
        }
    }

    /**
     * Map the same knob to the archive's threading mode. The archive has no SHARED_NETWORK
     * variant, so both shared options collapse to ArchiveThreadingMode.SHARED.
     */
    private static ArchiveThreadingMode archiveThreadingMode(final TransportConfig.DriverThreading mode)
    {
        switch (mode)
        {
            case SHARED:
            case SHARED_NETWORK:
                return ArchiveThreadingMode.SHARED;
            case DEDICATED:
            default:
                return ArchiveThreadingMode.DEDICATED;
        }
    }

    /** {@code METRICS_PORT} (env, then {@code metrics.port}): accepted only when it names the computed port. */
    public static final String NODE_PORT_SETTING = "METRICS_PORT";

    /**
     * The member's probe and metrics port: {@code portBase + nodeId x CLUSTER_PORT_STRIDE + 6} (kit
     * {@code ClusterPorts.NODE_ENDPOINT_OFFSET}), the same on every host at stride 0. {@code METRICS_PORT}
     * may repeat it and nothing else.
     *
     * @throws IllegalArgumentException when {@code METRICS_PORT} is not a number or names another port
     */
    public static int nodeEndpointPort(final int nodeId, final int portBase)
    {
        String override = System.getenv(NODE_PORT_SETTING);
        if (override == null || override.isBlank())
        {
            override = System.getProperty("metrics.port");
        }
        return com.openexchange.cluster.ClusterPorts.nodeEndpointPort(nodeId, portBase, NODE_PORT_SETTING, override);
    }
}

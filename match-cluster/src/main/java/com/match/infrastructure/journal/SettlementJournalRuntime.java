// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.InfrastructureConstants;
import com.match.infrastructure.Logger;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import org.agrona.CloseHelper;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;

import java.io.File;
import java.nio.file.Path;

/**
 * Owns the settlement journal's moving parts on one node: the SPSC ring
 * ({@link SettlementJournal}, written by the cluster service thread), the writer agent
 * ({@link JournalWriterAgent}, its own AgentRunner thread), and the SECOND, disk-backed
 * Archive that records the journal publication.
 *
 * Two-step lifecycle because the journal Archive is a media-driver client:
 * {@link #createIfEnabled} parses env and builds the driver-independent parts (so the
 * ring can be armed on the event publisher before launch), then {@link #start} launches
 * the Archive + writer thread once the node's media driver is available.
 *
 * Env:
 *   SETTLEMENT_JOURNAL_ENABLED  - "true" to enable (default false = dark, zero behavior change)
 *   SETTLEMENT_JOURNAL_DIR      - REQUIRED when enabled. Must be a DISK path (never tmpfs):
 *                                 this journal is the money-settlement record and the
 *                                 core rebuild input; /dev/shm dies with power.
 *   SETTLEMENT_JOURNAL_RING_BYTES - ring capacity, power of two (default 64MB)
 *   SETTLEMENT_JOURNAL_ARCHIVE_BIND - the archive's listen address (default localhost); a wildcard (0.0.0.0, ::,
 *                                 *, empty) refuses the boot with exit 78
 */
public final class SettlementJournalRuntime implements AutoCloseable {

    private static final Logger log = Logger.getLogger(SettlementJournalRuntime.class);

    private static final int DEFAULT_RING_BYTES = 64 * 1024 * 1024;

    private final int nodeId;
    private final int controlPort;
    private final Path journalDir;
    private final SettlementJournal journal;
    private final int segmentFileLength;
    /** The journal archive's client context, known once {@link #start} has the driver directory. */
    private volatile java.util.function.Supplier<AeronArchive.Context> archiveClientContext;

    /** Constant true: what production always passes to the writer's drain gate. */
    private static final java.util.function.BooleanSupplier ALWAYS_DRAIN = () -> true;

    /**
     * Drill seam: the writer's drain gate. Package-private and
     * constant-true by default; only the test-scope drill child main replaces it, before
     * bootstrap. No env var or system property reaches it.
     */
    private static volatile java.util.function.BooleanSupplier drainGate = ALWAYS_DRAIN;

    static void installDrainGateForDrill(final java.util.function.BooleanSupplier gate) {
        drainGate = gate == null ? ALWAYS_DRAIN : gate;
    }

    private Archive journalArchive;
    private AgentRunner writerRunner;
    /** The journal archive's context, built at {@link #prepareArchive}; {@link #start} adds the driver. */
    private Archive.Context archiveContext;
    /** The archive boot of the journal archive; holds the archive's lock until {@link #close}. */
    private com.openexchange.cluster.ArchiveBoot.TailReport archiveBoot;
    private com.openexchange.cluster.ArchiveDurability durability;
    /** Who may do what on the journal archive, built at {@link #prepareArchive}. */
    private com.match.infrastructure.auth.ArchiveAuthority authority;

    private SettlementJournalRuntime(final int nodeId, final int portBase, final Path journalDir, final int ringBytes) {
        this.nodeId = nodeId;
        archiveBindHost(); // a wildcard SETTLEMENT_JOURNAL_ARCHIVE_BIND refuses here (exit 78), before anything exists
        // Same arithmetic every other component uses (CLUSTER_PORT_STRIDE, required): at
        // stride 0, one member per address, this port is the same on every node.
        this.controlPort = com.openexchange.cluster.ClusterPorts.port(
                nodeId, portBase, InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET);
        this.journalDir = journalDir;
        this.journal = new SettlementJournal(ringBytes);
        // read here, before anything is launched: a bad value refuses the start
        this.segmentFileLength = com.match.infrastructure.TransportConfig.journalSegmentLength();
    }

    /** @return the runtime, or null when SETTLEMENT_JOURNAL_ENABLED is not "true" (journal dark). */
    public static SettlementJournalRuntime createIfEnabled(final int nodeId, final int portBase) {
        if (!"true".equalsIgnoreCase(System.getenv("SETTLEMENT_JOURNAL_ENABLED"))) {
            return null;
        }
        final String dir = System.getenv("SETTLEMENT_JOURNAL_DIR");
        if (dir == null || dir.isBlank()) {
            throw new IllegalStateException("SETTLEMENT_JOURNAL_ENABLED=true requires SETTLEMENT_JOURNAL_DIR "
                    + "(a DISK path — never tmpfs: this is the money-settlement journal)");
        }
        final String ringEnv = System.getenv("SETTLEMENT_JOURNAL_RING_BYTES");
        final int ringBytes = ringEnv == null || ringEnv.isBlank() ? DEFAULT_RING_BYTES : Integer.parseInt(ringEnv);
        return create(nodeId, portBase, Path.of(dir), ringBytes);
    }

    /**
     * The runtime of node {@code nodeId} with its journal under {@code dir/node<nodeId>} (what
     * {@link #createIfEnabled} builds from the environment; a rig that runs members in one JVM calls this).
     *
     * @throws IllegalArgumentException naming a bad {@code TRANSPORT_JOURNAL_SEGMENT_LENGTH}
     */
    public static SettlementJournalRuntime create(final int nodeId, final int portBase, final Path dir,
                                                  final int ringBytes) {
        final Path journalDir = dir.resolve("node" + nodeId);
        final SettlementJournalRuntime runtime =
                new SettlementJournalRuntime(nodeId, portBase, journalDir, ringBytes);
        log.info("Settlement journal ENABLED: dir=" + journalDir + " ring=" + ringBytes
                + " controlPort=" + runtime.controlPort + " segmentFileLength=" + runtime.segmentFileLength);
        return runtime;
    }

    /**
     * A new client context of this node's journal archive, for a component of this process that needs its own
     * archive session (the journal retention thread). Its Aeron client carries the node's error handler.
     *
     * @throws IllegalStateException before {@link #start}
     */
    public AeronArchive.Context archiveClientContext() {
        final java.util.function.Supplier<AeronArchive.Context> supplier = archiveClientContext;
        if (supplier == null) {
            throw new IllegalStateException("the settlement journal archive of node " + nodeId + " is not started");
        }
        return supplier.get();
    }

    /** The journal archive's authority; null before {@link #prepareArchive}. */
    public com.match.infrastructure.auth.ArchiveAuthority authority() {
        return authority;
    }

    /** The ring facade to arm on the event publisher (safe before {@link #start}: the ring buffers). */
    public SettlementJournal journal() {
        return journal;
    }

    /**
     * Archive listen host: SETTLEMENT_JOURNAL_ARCHIVE_BIND, default localhost (host-local only). A multi-host
     * deployment sets the member's own cluster address, never a wildcard: the readers (the settlement bridge, the
     * market data reader) reach it there, and the port must be reachable only from their hosts.
     */
    static String archiveBindHost() {
        return archiveBindHost(System.getenv(ARCHIVE_BIND_ENV));
    }

    /** The listen host for {@code value}: unset is localhost; a wildcard or blank value refuses (exit 78). */
    static String archiveBindHost(final String value) {
        com.match.infrastructure.persistence.ClusterConfig.refuseWildcardBind(ARCHIVE_BIND_ENV, value, true);
        return value == null ? "localhost" : value.trim();
    }

    /** The journal archive's listen address setting. */
    public static final String ARCHIVE_BIND_ENV = "SETTLEMENT_JOURNAL_ARCHIVE_BIND";

    /** The directory of the journal archive. */
    public File archiveDir() {
        return new File(journalDir.toFile(), "archive");
    }

    /**
     * The archive boot of the journal archive (before anything is launched): record checksums, the profile's file
     * sync level, never below 1 (this archive is the money journal), the tail repair after a hard stop and the host
     * restart check. A cut of the journal after a host restart needs the journal's continuity shown, which no test
     * shows yet: such a cut is refused ({@code HOST_RESTART_CUT_UNSUPPORTED_KIND}) instead of made.
     *
     * <p>The archive authenticates every session ({@link com.match.infrastructure.auth.ArchiveAuthority#journal}):
     * this process's own clients (the writer, the journal retention) present the in-process owner credential and may
     * do anything; a remote reader presents a {@code keys} credential of class GATEWAY and may only replay and read
     * the catalog; any other session is rejected.</p>
     *
     * @param keys the member's key table ({@code ME_AUTH_KEYS}), which judges the remote readers
     * @throws com.openexchange.cluster.ArchiveBoot.Refused a named refusal (exit 78); nothing on disk was changed
     */
    public com.openexchange.cluster.ArchiveBoot.TailReport prepareArchive(
            final com.openexchange.cluster.ArchiveDurability durability, final com.openexchange.cluster.BuildInfo build,
            final java.util.function.Consumer<String> log, final java.util.Set<String> continuityProven,
            final com.openexchange.cluster.auth.AuthKeyTable keys) {
        if (archiveBoot != null) {
            throw new IllegalStateException("the settlement journal archive of node " + nodeId + " is prepared");
        }
        // SETTLEMENT_JOURNAL_ARCHIVE_BIND widens the archive's listen address so an OFF-HOST
        // bridge can replay the journal (multi-host deployments; the settlement bridge is the
        // journal's consumer). Default stays localhost: on a single box nothing changes, and
        // the money journal is never exposed beyond the host unless explicitly asked for. Off-host readers present
        // a GATEWAY credential and may only replay and read the catalog (the authority below).
        final String bindHost = archiveBindHost();
        final String listenChannel = "aeron:udp?endpoint=" + bindHost + ":" + controlPort;

        // Second Archive on the SAME media driver as the consensus archive: distinct control
        // port AND distinct control/local-control stream ids (the local-control IPC channel is
        // shared driver-wide — identical stream ids would collide with the consensus archive).
        // The file sync level comes from the profile, never below 1 for this archive (the archive boot applies
        // max(level, 1)): it is the money journal, and its write rate (trades + terminals, ~100 bytes each) is
        // trivial next to the consensus log, so SHARED threading + backoff idle keeps it off the busy cores.
        archiveContext = new Archive.Context()
                .archiveDir(archiveDir())
                .controlChannel(listenChannel)
                .controlStreamId(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID)
                .localControlChannel("aeron:ipc?term-length=1m")
                .localControlStreamId(InfrastructureConstants.JOURNAL_ARCHIVE_LOCAL_CONTROL_STREAM_ID)
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .idleStrategySupplier(BackoffIdleStrategy::new)
                .segmentFileLength(segmentFileLength);
        authority = com.match.infrastructure.auth.ArchiveAuthority.journal(keys);
        authority.install(archiveContext);
        archiveBoot = com.openexchange.cluster.ArchiveBoot.prepare(archiveContext,
                com.openexchange.cluster.ArchiveRole.MATCH_JOURNAL, durability, "match", build, log,
                com.openexchange.cluster.ArchiveBoot.Options.defaults()
                        .withStreamKind(InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID, "settlement_journal")
                        .withContinuityProven(continuityProven));
        this.durability = durability;
        return archiveBoot;
    }

    /**
     * Launch the journal Archive (a client of the node's media driver) and the writer thread.
     * Call once the media driver at {@code aeronDirectoryName} is up, after {@link #prepareArchive}.
     * Idempotence not needed: bootstrap calls this exactly once per process.
     *
     * @throws IllegalStateException when the archive was not prepared, or after the launch when the archive does not
     *                               carry what its boot set (an engine fault, exit 1)
     */
    public SettlementJournalRuntime start(final String aeronDirectoryName, final ErrorHandler errorHandler) {
        if (archiveBoot == null) {
            throw new IllegalStateException("the settlement journal archive of node " + nodeId
                    + " was not prepared: prepareArchive runs before start");
        }
        // In-process clients (writer agent, journal retention) connect to the listen address (never a wildcard).
        final String controlChannel = "aeron:udp?endpoint=" + archiveBindHost() + ":" + controlPort;
        archiveContext.aeronDirectoryName(aeronDirectoryName).errorHandler(errorHandler);

        journalArchive = Archive.launch(archiveContext);
        archiveBoot.verifyAfterLaunch(archiveContext,
                durability.archiveLevel(com.openexchange.cluster.ArchiveRole.MATCH_JOURNAL));

        // The writer's archive client owns its Aeron client: it must carry the node's error handler. Without one
        // Aeron installs Aeron.Configuration.DEFAULT_ERROR_HANDLER, which answers a driver timeout with
        // Runtime.exit(-1) on a "runtime-exit-runner" thread: the node took a signal stop (status 255, the FATAL
        // never recorded) while its archives tore down under an unmapped CnC (exit 139 3/3).
        // ...and they are the archive's owner: the writer starts and extends the recording, the retention purges it.
        final com.match.infrastructure.auth.ArchiveAuthority owner = authority;
        archiveClientContext = () -> new AeronArchive.Context()
                .credentialsSupplier(owner.ownerCredentials())
                .errorHandler(errorHandler)
                .aeronDirectoryName(aeronDirectoryName)
                .controlRequestChannel(controlChannel)
                .controlRequestStreamId(InfrastructureConstants.JOURNAL_ARCHIVE_CONTROL_STREAM_ID)
                .controlResponseChannel("aeron:udp?endpoint=localhost:0");
        final JournalWriterAgent agent = new JournalWriterAgent(
                journal.ringBuffer(),
                archiveClientContext,
                InfrastructureConstants.settlementJournalChannel(),
                InfrastructureConstants.SETTLEMENT_JOURNAL_STREAM_ID,
                drainGate);

        writerRunner = new AgentRunner(new BackoffIdleStrategy(), errorHandler, null, agent);
        AgentRunner.startOnThread(writerRunner);
        log.info("Settlement journal writer started (node " + nodeId + ")");
        return this;
    }

    @Override
    public void close() {
        // Runner first (stops the agent -> closes publication/archive-client),
        // then the Archive itself.
        CloseHelper.quietClose(writerRunner);
        CloseHelper.quietClose(journalArchive);
        // the archive's lock goes last: no other process may take the directory while this archive runs
        CloseHelper.quietClose(archiveBoot);
    }
}

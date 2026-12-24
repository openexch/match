// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.PrincipalGate;
import com.openexchange.cluster.auth.PrincipalLessSessionException;

import com.match.application.engine.Engine;
import com.match.application.publisher.MarketDataBroadcaster;
import com.match.application.publisher.MatchEventPublisher;
import com.match.infrastructure.websocket.MarketPublisher;
import com.match.infrastructure.websocket.SubscriptionManager;
import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusteredService;
import io.aeron.cluster.service.Cluster.Role;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.logbuffer.Header;
// FragmentHandler replaced with FragmentAssembler for proper multi-fragment reassembly
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import com.match.infrastructure.Logger;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.ClusterHeartbeatEncoder;

import static com.match.infrastructure.InfrastructureConstants.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLong;

public class AppClusteredService implements ClusteredService {
    private static final Logger logger = Logger.getLogger(AppClusteredService.class);

    // Engines are created only from the replicated EngineConfig (S4 R-C1): the engine starts EMPTY
    // and the logged EngineConfig (or a config-bearing snapshot) creates the engines on every member
    // at the same log position; order commands before that are refused (nothing changes).
    // There is no launch mode: a node-local switch that decided replicated state is gone, and
    // ClusterConfig.create refuses the old settings (exit 78). Tests hand in an engine (built by the
    // engine package's test factory through a genesis config) only through withEngine() (package-private).
    private static final ThreadLocal<Engine> TEST_ENGINE = new ThreadLocal<>();
    private final Engine engine = takeEngine();

    private static Engine takeEngine() {
        final Engine e = TEST_ENGINE.get();
        TEST_ENGINE.remove();
        return e != null ? e : Engine.deferredUntilConfig();
    }

    /** TEST ONLY: a service around a given engine (a test-factory engine past its genesis). */
    static AppClusteredService withEngine(final Engine engine) {
        TEST_ENGINE.set(java.util.Objects.requireNonNull(engine, "engine"));
        try {
            return new AppClusteredService();
        } finally {
            TEST_ENGINE.remove();
        }
    }

    private final ClientSessions clientSessions = new ClientSessions();
    // Fired timers other than the flush timer. Nothing else is ever scheduled, so each one is a stray (match#25);
    // service thread writes, the metrics thread reads.
    private volatile long unknownTimerCount;
    private final SbeDemuxer sbeDemuxer = new SbeDemuxer(engine);

    // The EngineConfig decision table (fresh-create / duplicate / bump / reject) stops this node
    // through failFastIncompatible (exit 78) when the jar cannot run the record. failFast is the fail-fast exit — same principle as the egress-init fail-fast exits: a
    // node that provably diverges from the cluster's declared truth (or cannot bring up egress)
    // must not serve; the other nodes keep quorum.
    //
    // The default is Runtime.halt(1), NOT System.exit(1). Every caller of this seam runs on the
    // cluster SERVICE thread (the apply-failure fence, the snapshot refusal and the egress-init
    // catch blocks below). System.exit runs the JVM's shutdown hooks, and this process's hooks (the
    // Aeron/ShutdownSignalBarrier teardown chain) wait for the clustered service agent to stop
    // — i.e. for the very thread that is sitting inside exit(). Observed live 2026-08-23 (first
    // adopt, demo box, match @ cd85640, #223): all three nodes hit the adopt cross-check
    // mismatch, called System.exit(1) from the service thread, and ZOMBIFIED — process alive,
    // reporting HEALTHY, processing nothing, TERM-immune (kill -9 required). halt() terminates
    // the JVM without running shutdown hooks, so it cannot deadlock on them; skipping graceful
    // teardown is correct on this path because fail-fast means this node's state must not reach
    // peers anyway — recovery is restart+replay. Same mechanism as AeronCluster's hot-loop
    // fail-fast (IDENTICAL_ERROR threshold, halt(2)). Because hooks are skipped, callers must
    // log their evidence BEFORE invoking the seam, and NO caller may assume hooks ran.
    //
    // Package-private mutable seam so tests can swap the hook for a recorder (the bare fail-fast
    // System.exit had no seam; this one starts with one) — the state machine dereferences it
    // per call, so a swap after construction takes effect. The default body lives in
    // failFastHalt() so the forked-JVM test (FailFastHaltProcessTest) exercises the exact
    // production path.
    Runnable failFast = AppClusteredService::failFastHalt;

    /**
     * Production default of the {@link #failFast} seam: hookless hard stop. Must stay
     * {@link Runtime#halt(int)}, never {@link System#exit(int)} — see the seam comment: exit()
     * from the service thread deadlocks in shutdown hooks that await the service thread (live
     * incident 2026-08-23, #223). Static and package-private so the forked-JVM test can invoke
     * the exact production code path.
     */
    static void failFastHalt() {
        Runtime.getRuntime().halt(1);
    }

    /**
     * The second fail-fast seam (S4 R-A6): this jar cannot run what the cluster recorded, check (a) a
     * behaviour the jar lacks or (b) a jar below the recorded wire ceiling. A restart cannot fix a
     * jar, so it halts with {@link com.openexchange.cluster.EngineLifecycle#EXIT_CONFIG} (78), which
     * the units never restart. Same hookless halt and same service-thread rule as {@link #failFast};
     * the CRITICAL lines are logged by the state machine before it runs. Package-private for tests.
     */
    Runnable failFastIncompatible = AppClusteredService::failFastIncompatibleHalt;

    /** Production default of {@link #failFastIncompatible}; static so the forked-JVM test runs the exact path. */
    static void failFastIncompatibleHalt() {
        Runtime.getRuntime().halt(com.openexchange.cluster.EngineLifecycle.EXIT_CONFIG);
    }

    // ==================== cluster time unit ====================

    // The configured unit (CLUSTER_TIME_UNIT), set by ClusterConfig.create before launch. It picked the consensus
    // module's clock and is only cross-checked here; null in tests that build the service without ClusterConfig.
    private volatile com.openexchange.cluster.time.ClusterTimeUnitSetting clusterTimeUnit;
    // The unit the LOG reports, bound at onStart after a snapshot load or at the first term event, before any
    // session message or timer is applied; never from the environment. Service thread only.
    private com.openexchange.cluster.time.ClusterTime clusterTime;
    // What bound it: "snapshot" or the term event (for /ready readers and tests); null before the bind.
    private volatile String clusterTimeSource;
    // MARKET_DATA_FLUSH_INTERVAL_MS in cluster units, converted once at the bind.
    private long marketDataFlushInterval;

    // Control seam for MatchLogTimeMonotoneTest: false hands the raw entry timestamp on (the defect the clamp fixes).
    boolean logTimeClamp = true;
    // Control seam for the scaling test (ScalingInvarianceCorpusTest): false adds MARKET_DATA_FLUSH_INTERVAL_MS to
    // cluster time unconverted (the site before ClusterTime), which is wrong on any unit but milliseconds.
    boolean flushIntervalInClusterUnits = true;
    // Control seam for the E1 corpus capture (MeJournalCorpusCapture): the flush period in milliseconds, read at the
    // bind. The flush timer's fires are log entries at wall-clock moments; a period longer than the capture keeps them
    // out of its log, so the capture's log positions are a function of its commands.
    long marketDataFlushIntervalMs = MARKET_DATA_FLUSH_INTERVAL_MS;

    /** Set by {@code ClusterConfig.create} before launch: the configured cluster time unit, cross-checked at the bind. */
    void clusterTimeUnit(final com.openexchange.cluster.time.ClusterTimeUnitSetting setting) {
        this.clusterTimeUnit = setting;
    }

    /** The bound cluster time (null before the bind). */
    com.openexchange.cluster.time.ClusterTime clusterTime() {
        return clusterTime;
    }

    /** What bound the cluster time ({@code snapshot} or {@code term N event}); null before the bind. */
    String clusterTimeSource() {
        return clusterTimeSource;
    }

    /**
     * Bind the unit the log reports ({@code cluster.timeUnit()} after a snapshot load, or a term event's unit), and
     * re-check it at every later term event. A unit other than the configured one, or than the one already bound,
     * halts this member FATAL (exit 1) with the {@code [CLUSTER-TIME]} text; nothing after it is applied.
     */
    void bindClusterTime(final java.util.concurrent.TimeUnit reported, final String source) {
        if (clusterTimeUnit != null) {
            final String mismatch = clusterTimeUnit.mismatch(reported);
            if (mismatch != null) {
                haltClusterTime(mismatch + " (" + source + ")");
            }
        }
        if (clusterTime != null) {
            if (clusterTime.unit() != reported) {
                haltClusterTime("[CLUSTER-TIME] log unit " + reported + " != bound " + clusterTime.unit() + " ("
                        + source + ")");
            }
            return;
        }
        final com.openexchange.cluster.time.ClusterTime bound;
        try {
            bound = com.openexchange.cluster.time.ClusterTime.of(reported);
        } catch (final IllegalArgumentException unsupported) {
            haltClusterTime("[CLUSTER-TIME] " + unsupported.getMessage() + " (" + source + ")");
            return;
        }
        marketDataFlushInterval = flushIntervalInClusterUnits ? bound.millis(marketDataFlushIntervalMs)
                : marketDataFlushIntervalMs;
        clusterTime = bound;
        clusterTimeSource = source;
        System.out.println("[CLUSTER-TIME] bound " + reported + " from the " + source);
    }

    /** A session message or a timer before the bind: impossible on Aeron (the unit comes first), halted by name. */
    private void requireClusterTime(final String entry) {
        if (clusterTime == null) {
            haltClusterTime("[CLUSTER-TIME] " + entry + " before the cluster time unit was bound (no snapshot and no"
                    + " term event)");
        }
    }

    /** Log the text, mark the node not ready, run the FATAL seam (exit 1); throws so the caller latches the fault. */
    private void haltClusterTime(final String text) {
        System.err.println("FATAL " + text);
        namedHaltReason = "cluster-time-unit";
        readiness.unavailable(namedHaltReason);
        failFast.run();
        throw new ClusterTimeHalt(text);
    }

    /** A {@code [CLUSTER-TIME]} halt: already logged and already ran the FATAL seam (the callback only latches it). */
    static final class ClusterTimeHalt extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        ClusterTimeHalt(final String text) {
            super(text);
        }
    }

    /**
     * The entry's time: {@code max(logTime, timestamp)} through the engine (the control seam passes it raw). The
     * clamp is recorded for {@code match_log_time_clamped_total} and {@code match_log_time_clamp_lag}.
     */
    private long logTime(final long timestamp) {
        if (!logTimeClamp) {
            return timestamp;
        }
        final long logTime = engine.advanceLogTime(timestamp);
        nodeMetrics.recordLogTimeClamp(logTime - timestamp);
        return logTime;
    }

    /**
     * The member version this node runs (S4): the one {@code ClusterConfig} gave the validator, so
     * {@code compat=} on /ready is the validator's own value. Set before onStart.
     */
    volatile com.openexchange.cluster.MemberCompat memberCompat = MatchMemberCompat.MEMBER_COMPAT;
    /** The capability tokens of /health and /ready; built at the node endpoint's start. */
    private volatile com.openexchange.cluster.MemberCompat.Capabilities capabilities;
    // Record 5 goes through a DEFERRING adapter. This field initializer runs before the
    // eventPublisher field below is initialized, so the publisher is dereferenced per call
    // (this.eventPublisher inside the lambda body), never captured here (it would be null).
    private final com.match.application.engine.EngineConfigStateMachine engineConfigStateMachine =
            new com.match.application.engine.EngineConfigStateMachine(
                    engine, () -> failFastIncompatible.run(), this::onEnginesCreatedFromConfig,
                    (egressSeq, journalSeq, recorded, decision) ->
                            this.eventPublisher.publishEngineConfig(egressSeq, journalSeq, recorded, decision));

    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();

    // Egress keep-warm: when no market data or keep-warm (the stream every session gets) went out for this long,
    // broadcast a ClusterHeartbeat so gateway stale-egress detection stays
    // healthy during idle markets. Session liveness is handled by Aeron's
    // protocol-level keep-alive (never enters the Raft log) — NOT by this.
    private static final long EGRESS_KEEP_WARM_INTERVAL_MS = 1_000;

    // The epoch hello. The keep-warm above is sent only when no market data reached a
    // session for 1 s, so a forwarder that connects to a busy ME never sees the meEpoch it must bind before it
    // registers with the core. Every session opened on the leader, and every session present when the flush
    // timer first fires as leader in a new term, gets one ClusterHeartbeat (the keep-warm encoding, current
    // meEpoch) from the leader's flush branch; a session leaves the set only on a positive offer (kept on
    // NOT_CONNECTED or BACK_PRESSURED) or when it closes. Node-local egress only: no replicated state, no new
    // timer, no journal, nothing in the snapshot.
    private final org.agrona.collections.LongHashSet epochHelloPending = new org.agrona.collections.LongHashSet();
    private long epochHelloTerm = Long.MIN_VALUE; // the term whose first leader flush filled the set
    private long epochHelloSentCount = 0;
    private volatile long lastEgressSendMs = 0;
    // The last time the stream EVERY session receives (market data or a keep-warm) reached a session. The keep-warm
    // is timed on this, not on lastEgressSendMs: settlement egress goes only to FORWARDER and ADMIN sessions, so a
    // busy settlement lane says nothing about whether a GATEWAY session has heard from the ME (its liveness is any
    // frame within MD_EGRESS_STALE_MS).
    private volatile long lastBroadcastEgressMs = 0;
    // The last time a settlement-entitled session (FORWARDER, ADMIN) received a settlement frame
    // (match_last_settlement_egress_age_ms). Market data never stamps it.
    private volatile long lastSettlementEgressMs = 0;

    // Periodic full-book resnapshot: the lossy market-data egress can shed a
    // delta under burst (drop-oldest byte budget), after which the gateway's
    // chain-continuity gate (match#96) rightly stops applying deltas and marks
    // the book stale. Recovery REQUIRES a fresh BOOK_SNAPSHOT, but snapshots
    // were only generated on session open, so a mid-session break froze the
    // book forever (observed live 2026-07-08: sim resume burst -> 5/5 books
    // stale). Bumping the resnapshot generation periodically bounds staleness
    // at this interval; the gateway drops equal-version snapshots (match#95),
    // so steady-state cost is a handful of small frames per market.
    private static final long PERIODIC_RESNAPSHOT_INTERVAL_MS = 10_000;
    private long lastPeriodicResnapshotMs = 0;
    private final MessageHeaderEncoder keepWarmHeaderEncoder = new MessageHeaderEncoder();
    private final ClusterHeartbeatEncoder keepWarmEncoder = new ClusterHeartbeatEncoder();
    private final UnsafeBuffer keepWarmBuffer = new UnsafeBuffer(
            new byte[MessageHeaderEncoder.ENCODED_LENGTH + ClusterHeartbeatEncoder.BLOCK_LENGTH]);

    // Event publishing infrastructure
    private final MatchEventPublisher eventPublisher = new MatchEventPublisher();
    private final SubscriptionManager subscriptionManager = new SubscriptionManager();

    /**
     * Arm the settlement journal on the event publisher. Called from AeronCluster bootstrap
     * (before launch) when SETTLEMENT_JOURNAL_ENABLED — the journal itself lives with the
     * bootstrap because it owns the second (journal) archive's lifecycle.
     */
    public void setSettlementJournal(final com.match.infrastructure.journal.SettlementJournal journal) {
        // The journal stamps meEpoch from THE engine's identity (a reference, not a copy).
        if (journal != null) {
            journal.bindIdentity(engine.versions());
        }
        eventPublisher.setSettlementJournal(journal);
        settlementJournal = journal;
    }

    // The armed journal (null = dark), read by the backpressure gauge only.
    private volatile com.match.infrastructure.journal.SettlementJournal settlementJournal;

    /**
     * The settlement journal archive of this node, as a source of client contexts (null = the journal is dark and
     * there is nothing to retain). Set at bootstrap before the container is launched; the journal archive is
     * started before the container, so the supplier answers by the time {@code onStart} runs.
     */
    private volatile java.util.function.Supplier<AeronArchive.Context> settlementJournalArchive;
    // The journal retention thread (kit): purges this member's settlement journal recordings behind their registered
    // readers. Its own thread and its own session on the journal archive; it does not depend on the log pruner.
    private volatile com.openexchange.cluster.journal.JournalRetentionAgent journalRetention;
    // Why the journal retention thread did not start; null when it started, or there is no journal to retain.
    private volatile String journalRetentionStartFailure;
    /** Test seam: false leaves the journal retention unstarted (the engine before it purged its own journal). */
    boolean journalRetentionEnabled = true;

    /**
     * Wires the log pruner's retention floor. A follower bounds its purge by the leader's log start, read from the
     * leader's member archive as a REPLICA reader. {@code ClusterConfig.create} builds it around the member's peer
     * credential, so the service never holds a credential; it only passes its pruner, the cluster and its role.
     */
    @FunctionalInterface
    public interface RetentionFloor {
        com.openexchange.cluster.SnapshotLogPruner wire(com.openexchange.cluster.SnapshotLogPruner pruner,
                                                         io.aeron.cluster.service.Cluster cluster,
                                                         java.util.function.BooleanSupplier isLeader);
    }

    // Set by ClusterConfig.create before the container is launched; the pruner refuses to arm without it.
    private volatile RetentionFloor retentionFloor;

    /** Wired by {@code ClusterConfig.create}. */
    void retentionFloor(final RetentionFloor floor) {
        this.retentionFloor = java.util.Objects.requireNonNull(floor, "floor");
    }

    /** Wired at bootstrap with {@code SettlementJournalRuntime::archiveClientContext} when the journal is on. */
    public void settlementJournalArchive(final java.util.function.Supplier<AeronArchive.Context> archiveContext) {
        this.settlementJournalArchive = archiveContext;
    }

    /** The journal retention thread of this member; null when the journal is dark or the thread did not start. */
    com.openexchange.cluster.journal.JournalRetentionAgent journalRetention() {
        return journalRetention;
    }

    // Store cluster reference for snapshot idle strategy and broadcasting
    private Cluster cluster;

    // match#73: role mirror safe to read from any thread. broadcast()/broadcastReliable()
    // are invoked from the per-market Disruptor flush thread (MarketPublisher.flushBuffers()),
    // which must never touch `cluster` directly — Cluster is scoped to the single Aeron
    // service thread. Updated everywhere nodeMetrics.setRole() is (onStart/onRoleChange).
    private volatile boolean isLeader = false;

    // match#33: hot-path-safe metrics — plain longs written on this (agent)
    // thread, scraped via a JDK HTTP server on its own daemon thread.
    private final com.match.infrastructure.metrics.NodeMetrics nodeMetrics =
            new com.match.infrastructure.metrics.NodeMetrics();
    private com.match.infrastructure.metrics.NodeMetricsServer metricsServer;
    /** The archive boot of this member (its /metrics series and loss flags); null in a rig without one. */
    private volatile MatchArchiveBoot archiveBoot;
    /** The kit's duty-cycle and snapshot-duration series; null when the sampler did not start. */
    private volatile com.openexchange.cluster.StallMetrics stallMetrics;
    /**
     * Test seam only: false skips the live log-position update, so a test can prove its assertion
     * notices a gauge that no longer follows the log. Always true in production.
     */
    boolean recordLogPosition = true;
    // What this node answers about ITSELF. An orchestrator replaces the old
    // external supervisor, and it asks two questions: should I kill this pod
    // (/health) and may I move on to restarting the next one (/ready). Getting
    // the second one wrong costs quorum, so it is deliberately pessimistic.
    private final com.openexchange.cluster.NodeReadiness readiness =
            new com.openexchange.cluster.NodeReadiness();
    private com.openexchange.cluster.NodeEndpoint nodeEndpoint;
    /** The node endpoint's port, computed and checked by {@code ClusterConfig.create}; 0 until then. */
    private volatile int nodeEndpointPort;
    // The build /health and /ready name. null = read it from the manifest of the jar this class was loaded
    // from, at onStart; a test sets it to check that the endpoint carries it.
    com.openexchange.cluster.BuildInfo buildInfo;
    private com.openexchange.cluster.ConsensusReadiness consensusReadiness;
    // Aeron can reenter doBackgroundWork via idle() before the callback returns.
    // Its logPosition is already the new event's position at that point.
    private int applicationCallbackDepth;
    private boolean applicationCallbackFailed;

    /** Wired before launch; the context owns the same-process consensus evidence. */
    public void readinessConsensus(final io.aeron.cluster.ConsensusModule.Context context) {
        consensusReadiness = new com.openexchange.cluster.ConsensusReadiness(context, readiness);
    }

    // The session authority's /metrics series (authenticated and rejected connects, BackupQuery denials) as text,
    // rendered by ClusterConfig's AuthMetrics next to the authenticator: the service holds no authenticator. Null when
    // the service runs without ClusterConfig (in-process tests); the series are then absent.
    private volatile java.util.function.Supplier<String> authMetrics;

    /** Wired before launch by ClusterConfig. */
    public void authMetrics(final java.util.function.Supplier<String> text) {
        this.authMetrics = java.util.Objects.requireNonNull(text, "text");
    }

    // The archives' authority counters as /metrics text, rendered by ClusterConfig's ArchiveAuthMetrics: the service
    // holds no authority. Null when the service runs without ClusterConfig (in-process tests); the series are then
    // absent.
    private volatile java.util.function.Supplier<String> archiveAuthMetrics;

    /** Wired before launch by ClusterConfig. */
    public void archiveAuthMetrics(final java.util.function.Supplier<String> text) {
        this.archiveAuthMetrics = java.util.Objects.requireNonNull(text, "text");
    }

    /**
     * A session without a valid principal reached the log, a restored
     * container session or a message. Authentication is always on, so only a log or snapshot from before authentication (or a
     * session id Aeron does not know) can produce one. The decision reads replicated bytes only, so every
     * member halts at the same log position instead of replaying a divergent, engine-less state.
     * The class-code decision and the message are the kit's {@link PrincipalGate}, one rule for
     * both engines; this node prints the CRITICAL line, fences its callbacks and fail-fasts.
     */
    private void requirePrincipal(final byte[] encodedPrincipal, final String where, final long sessionId,
                                  final long logPosition) {
        try {
            PrincipalGate.requireClass(encodedPrincipal, where, sessionId, logPosition);
        } catch (final PrincipalLessSessionException principalLess) {
            System.err.println(principalLess.getMessage());
            failApplicationCallback();
            failFast.run();
            throw principalLess; // test hooks may return; production halt does not
        }
    }

    // What makes this cluster snapshot itself, with no outside scheduler.
    // Aeron calls onTakeSnapshot but nothing calls Aeron; without this rhythm
    // an engine never truncates its log and eventually fills its disk (2026-07-25).
    private final com.openexchange.cluster.SnapshotCadence snapshotCadence =
            com.openexchange.cluster.SnapshotCadence.fromEnv();
    // ...and what turns the snapshot into reclaimed disk on THIS node.
    private volatile com.openexchange.cluster.SnapshotLogPruner logPruner;
    /**
     * The recorded EngineConfig genesisId (the ME epoch), published by the service thread for the pruner thread:
     * the identity the off-box watermark file must carry. 0 while no config is recorded (before the genesis),
     * which leaves a required off-box watermark unbound and the log held.
     */
    private volatile long publishedGenesisId;
    /** Test seam: the off-box retention mode of this member instead of the process setting (one JVM, three members). */
    com.openexchange.cluster.OffBoxWatermark.Mode offBoxModeOverride;

    // Lazy-initialized AeronArchive client used to confirm snapshot recordings are durable
    // before onTakeSnapshot returns. See awaitSnapshotRecorded() for the full reasoning.
    private AeronArchive snapshotArchive;

    // Buffer for broadcasting market data via Aeron egress
    // Uses ExpandableDirectByteBuffer to handle large book snapshots (can exceed 32KB with many orders)
    private final org.agrona.ExpandableDirectByteBuffer broadcastBuffer = new org.agrona.ExpandableDirectByteBuffer(64 * 1024); // 64KB initial, grows as needed

    // Queue for market data messages (SBE binary, thread-safe for producer on Disruptor thread)
    // Bounded to prevent OOM if cluster egress backs up
    private static final int MARKET_DATA_QUEUE_CAPACITY = 10_000;
    private final Queue<QueuedMessage> marketDataQueue = new ArrayBlockingQueue<>(MARKET_DATA_QUEUE_CAPACITY);
    private final AtomicLong droppedMessages = new AtomicLong(0);
    // match#73: lossy market-data egress skipped on followers, which have no connected
    // consumer (only the leader's gateway session drains marketDataQueue). Counted
    // separately from droppedMessages so /metrics can distinguish "shed under load"
    // (leader, real problem) from "never buffered, wrong role" (follower, by design).
    private final AtomicLong followerSkipped = new AtomicLong(0);

    // OMS-bound settlement egress (OrderStatus + TradeExecution) uses a SEPARATE, much larger
    // queue so it is never evicted by a flood of refreshable UI market data (book snapshots/
    // deltas/trades). The shared marketDataQueue silently drops on overflow (fine for UI book
    // data), but dropping an OrderStatus terminal (CANCELLED/REJECTED) leaves an OMS hold stuck
    // forever (oms#21) and dropping a TradeExecution loses a fill. Drained with priority in flush().
    private static final int OMS_EGRESS_QUEUE_CAPACITY = 1 << 18; // 262144
    private final Queue<QueuedMessage> omsEgressQueue = new ArrayBlockingQueue<>(OMS_EGRESS_QUEUE_CAPACITY);
    private final AtomicLong droppedOmsEgress = new AtomicLong(0);

    // match#115 audit: drainQueue() gives up on a message for a session after bounded backpressure
    // retries — a real egress loss the enqueue-side drop counters above can never see. Must stay 0;
    // if it climbs, frames are vanishing between the queue and the wire (gateway chain breaks are
    // then EXPECTED and correct — this counter says why).
    private final AtomicLong egressOfferGiveUps = new AtomicLong(0);
    // Frames larger than a session publication's maxMessageLength (its term length / 8). Aeron
    // throws from offer for these; the frame is lost for that session, like a give-up.
    private final AtomicLong egressOversizeDrops = new AtomicLong(0);

    long egressOversizeDropTotal() { return egressOversizeDrops.get(); }

    // match#140: per-session egress delivery observability. egressOfferGiveUps above only sees the
    // BACKPRESSURE give-up; a session going dark via NOT_CONNECTED/CLOSED/MAX_POSITION_EXCEEDED hit a
    // bare `break` in drainQueue with NO counter, and lastEgressSendMs was stamped on poll not on
    // delivery, so match_last_egress_age_ms read healthy during a single-session blackout. This holds
    // the per-disposition skip counters, per-session skip tally + last-successful-offer age, and the
    // per-drain delivery flag. Observability only — no delivery/backpressure/retry behavior changes.
    // See EgressSessionMetrics for the (service-thread-only maps, AtomicLong/volatile scrape) model.
    private final EgressSessionMetrics egressSessionMetrics = new EgressSessionMetrics();

    // The bound on what a session that refuses its egress costs the apply thread, and on how long it stays open.
    private final EgressStalls egressStalls = new EgressStalls();
    // Frames not offered to a session because it had used up its offers of the flush (lost for that session).
    private final AtomicLong egressFramesWithheld = new AtomicLong(0);
    // Sessions this leader asked the cluster to close because they accepted no egress for the bound.
    private final AtomicLong egressStallCloses = new AtomicLong(0);
    // Gauge copy of the stalled session count, written by the flush timer.
    private volatile int egressStalledSessions;

    long egressFramesWithheldTotal() { return egressFramesWithheld.get(); }

    long egressStallCloseTotal() { return egressStallCloses.get(); }

    // The queues above are bounded by ENTRY COUNT, but each entry holds a copied batch buffer
    // (up to ~150KB), so a count limit alone is NOT a memory bound — under a backed-up egress
    // consumer (or while replaying a huge log) they can fill the heap and OOM the matching node.
    // Also cap total queued BYTES. Incremented on offer, decremented on drain.
    private static final long MARKET_DATA_MAX_BYTES = 32L << 20;  // 32 MB (UI data; lossy)
    private static final long OMS_EGRESS_MAX_BYTES = 128L << 20;  // 128 MB (settlement; generous)
    private final AtomicLong marketDataBytes = new AtomicLong(0);
    private final AtomicLong omsEgressBytes = new AtomicLong(0);

    // Per-drain work cap. drainQueue() processes at most this many messages per call, so a
    // freshly promoted leader inheriting a full warm-standby omsEgressQueue (up to
    // OMS_EGRESS_QUEUE_CAPACITY = 262144 entries) does not stall behind one unbounded drain before it
    // can handle a new command (the core's 60s failover-blindness mechanism). Override with env
    // MATCH_EGRESS_DRAIN_MAX or -Dmatch.egress.drain.max; read once at startup. An explicitly set but
    // unparseable or non-positive value is REFUSED at startup (see resolveEgressDrainMax), never
    // silently defaulted, matching the SnapshotCadence tunables. The leftover backlog is never
    // dropped; the next flush drains it and match_egress_drain_capped_total counts the deferrals.
    static final int DEFAULT_EGRESS_DRAIN_MAX = 4096;
    private static final int EGRESS_DRAIN_MAX = resolveEgressDrainMax(
            System.getenv("MATCH_EGRESS_DRAIN_MAX"), System.getProperty("match.egress.drain.max"));
    // Drains that hit the cap with work still queued (deferred to the next flush, no loss). Climbs
    // during a leader takeover inheriting a deep queue; must not stay pinned high in steady state.
    private final AtomicLong drainCapped = new AtomicLong(0);

    // P1.5/P1.1 (match#32/#30): overflow rejects are counted in Engine at order
    // admission (notional does not fit 64-bit fixed-point) and read from there
    // for the EGRESS-DIAG lines below.

    // Simple wrapper for queued SBE messages (holds copy of buffer content)
    // Package-private (was private) so the drain-cap test can enqueue synthetic messages.
    static final class QueuedMessage {
        final byte[] data;
        final int length;

        QueuedMessage(byte[] data, int length) {
            this.data = data;
            this.length = length;
        }
    }

    /**
     * MarketDataBroadcaster implementation that queues SBE messages for later sending.
     * Messages are queued from the Disruptor thread and flushed on gateway heartbeats.
     * This is required because Aeron Cluster only allows sending from the main service thread.
     */
    private final MarketDataBroadcaster aeronBroadcaster = new MarketDataBroadcaster() {
        private final AtomicLong resnapshotGeneration = new AtomicLong(0);

        @Override
        public void requestResnapshot() {
            resnapshotGeneration.incrementAndGet();
        }

        @Override
        public long resnapshotGeneration() {
            return resnapshotGeneration.get();
        }

        @Override
        public void broadcast(org.agrona.DirectBuffer buffer, int offset, int length) {
            // match#73: followers can never publish this (only the leader has a connected
            // gateway session; flush() below is leader-gated) — buffering it would just fill
            // the byte budget and trigger the "egress full" WARN for output that can never
            // drain. Skip the enqueue entirely rather than shed after queuing.
            if (!isLeader) {
                followerSkipped.incrementAndGet();
                return;
            }
            // Copy the buffer content (since the source buffer is reused)
            byte[] copy = new byte[length];
            buffer.getBytes(offset, copy, 0, length);

            boolean queued = marketDataBytes.get() + length <= MARKET_DATA_MAX_BYTES
                    && marketDataQueue.offer(new QueuedMessage(copy, length));
            if (queued) {
                marketDataBytes.addAndGet(length);
            } else {
                long dropped = droppedMessages.incrementAndGet();
                if (dropped % 10000 == 1) {
                    System.err.println("WARNING: Market data egress full (count or "
                        + (MARKET_DATA_MAX_BYTES >> 20) + "MB byte budget)! Dropped " + dropped +
                        " total messages. Clients may have stale data.");
                }
            }
        }

        @Override
        public void broadcastReliable(org.agrona.DirectBuffer buffer, int offset, int length) {
            // OMS-bound settlement egress (OrderStatus / TradeExecution). MUST NOT be silently
            // dropped under market-data load: uses the separate, large omsEgressQueue, drained
            // with priority in flush(). See OMS_EGRESS_QUEUE_CAPACITY for the never-drop rationale.
            //
            // match#73: unlike broadcast() above, followers KEEP buffering this — it is a
            // deliberate warm standby so a freshly-promoted leader has settlement egress ready
            // to drain immediately (OMS re-acks are idempotent, so any overlap on takeover is
            // harmless). Only the "queue full" log is gated to the leader below.
            byte[] copy = new byte[length];
            buffer.getBytes(offset, copy, 0, length);

            boolean queued = omsEgressBytes.get() + length <= OMS_EGRESS_MAX_BYTES
                    && omsEgressQueue.offer(new QueuedMessage(copy, length));
            if (queued) {
                omsEgressBytes.addAndGet(length);
            } else {
                long dropped = droppedOmsEgress.incrementAndGet();
                // Only under extreme sustained overload (the byte budget bounds heap, preventing OOM).
                // Dropped settlement is recoverable via OMS reconciliation against the cluster log.
                // Followers stay quiet (this is expected there under sustained load since nothing
                // ever drains their queue); the counter still increments for /metrics.
                if (isLeader && (dropped == 1 || dropped % 1000 == 0)) {
                    System.err.println("CRITICAL: OMS egress full (count or "
                        + (OMS_EGRESS_MAX_BYTES >> 20) + "MB byte budget)! Dropped " + dropped +
                        " OMS-bound settlement message(s). Recoverable via OMS reconciliation.");
                }
            }
        }

        @Override
        public void flush() {
            // Market data goes to every session; settlement egress (user and order ids) only to the sessions
            // entitled to it (ClientSessions: FORWARDER and ADMIN).
            List<ClientSession> sessions = clientSessions.getAllSessions();
            List<ClientSession> settlementSessions = clientSessions.getSettlementSessions();
            egressStalls.beginFlush(); // one budget per session for both drains below
            if (sessions.isEmpty()) {
                // Don't clear the queues — initial book snapshots / OMS settlement egress may be
                // waiting for a gateway to connect. Both queues are bounded so this won't grow
                // unbounded; the gateway uses the latest snapshot and re-reads egress on (re)connect.

                // match#25 diag: queued egress with ZERO sessions to send to is the wedge
                // signature (H2). Rate-limited so a genuinely sessionless cluster doesn't spam.
                final int omsQ = omsEgressQueue.size();
                final int mktQ = marketDataQueue.size();
                if (omsQ > 0 || mktQ > 0) {
                    final long now = System.currentTimeMillis();
                    if (now - lastEmptyFlushDiagMs >= 2_000) {
                        lastEmptyFlushDiagMs = now;
                        System.out.println("EGRESS-DIAG flush-skipped: 0 sessions but queued omsQ="
                                + omsQ + " mktQ=" + mktQ
                                + " (role=" + (cluster != null ? cluster.role() : "null") + ")");
                    }
                }
                return;
            }

            // Drain OMS-bound settlement egress FIRST (reliable, priority), then lossy UI market data.
            // match#140: drainQueue now returns whether any session actually RECEIVED a frame (a
            // positive offer), not merely whether a message was polled — so lastEgressSendMs (behind
            // match_last_egress_age_ms) is stamped on real delivery, never on a poll that every
            // session skipped. This closes the false-healthy signal for a full egress blackout.
            //
            // Settlement egress is kept, like the zero-session case above, until an ENTITLED session is connected:
            // a cluster with only GATEWAY sessions holds it (counted on omsQ, reported below) and delivers it when a
            // forwarder or an admin session connects. Only a delivery to an entitled session stamps
            // lastSettlementEgressMs.
            boolean settlementDelivered = false;
            if (settlementSessions.isEmpty()) {
                final int omsQ = omsEgressQueue.size();
                if (omsQ > 0) {
                    final long now = System.currentTimeMillis();
                    if (now - lastEmptyFlushDiagMs >= 2_000) {
                        lastEmptyFlushDiagMs = now;
                        System.out.println("EGRESS-DIAG settlement-held: 0 settlement sessions (sessions="
                                + sessions.size() + ") but queued omsQ=" + omsQ
                                + " (role=" + (cluster != null ? cluster.role() : "null") + ")");
                    }
                }
            } else {
                settlementDelivered = drainQueue(omsEgressQueue, omsEgressBytes, settlementSessions);
            }
            final boolean broadcastDelivered = drainQueue(marketDataQueue, marketDataBytes, sessions);
            // Refresh the per-session oldest-offer snapshot (service thread) for the age gauge.
            egressSessionMetrics.recomputeOldestOffer();
            if (settlementDelivered || broadcastDelivered) {
                final long now = System.currentTimeMillis();
                lastEgressSendMs = now;
                if (settlementDelivered) {
                    lastSettlementEgressMs = now;
                }
                if (broadcastDelivered) {
                    lastBroadcastEgressMs = now;
                }
            }
        }

        @Override
        public boolean hasSubscribers() {
            // Only leader should broadcast market data
            if (cluster == null || cluster.role() != io.aeron.cluster.service.Cluster.Role.LEADER) {
                return false;
            }
            // Check if any sessions are connected
            return !clientSessions.getAllSessions().isEmpty();
        }
    };

    /** Test seam: when a settlement-entitled session last received settlement egress (0 = never). */
    long lastSettlementEgressMs() {
        return lastSettlementEgressMs;
    }

    /** Test seam: the broadcaster the publishers enqueue into and the leader flush drains. */
    MarketDataBroadcaster egressBroadcaster() {
        return aeronBroadcaster;
    }

    // Drains queued egress to the given sessions. Moved verbatim out of the aeronBroadcaster
    // anonymous class onto the enclosing class (behavior identical, only re-indented) so the
    // per-drain cap has a package-private unit-test seam; the two call sites in flush() bind here.
    //
    // One call processes at most EGRESS_DRAIN_MAX messages. Without the cap a freshly promoted
    // leader empties its entire warm-standby omsEgressQueue before it can process one new command,
    // stalling the node at the worst moment (the core's 60s failover-blindness mechanism). The remainder
    // stays queued and the next flush drains it; nothing is lost, only the per-cycle work is bounded.
    // A session that refuses its offers gets a fixed number of them per flush (EgressStalls), whatever the number of
    // messages; a session already asked to close gets none.
    boolean drainQueue(Queue<QueuedMessage> queue, AtomicLong queuedBytes, List<ClientSession> sessions) {
        QueuedMessage msg;
        // match#140: signal is now delivery-based, not poll-based. beginDrain() resets the
        // per-drain flag; recordDelivered() (positive offer) sets it. The RETURN value tells
        // flush() whether any session actually received a frame this drain.
        egressSessionMetrics.beginDrain();
        int processed = 0;
        while (processed < EGRESS_DRAIN_MAX && (msg = queue.poll()) != null) {
            queuedBytes.addAndGet(-msg.length);
            broadcastBuffer.putBytes(0, msg.data, 0, msg.length);

            // Send to all connected sessions
            for (ClientSession session : sessions) {
                if (session.isClosing()) {
                    continue; // its SessionClose is on the way through the log
                }
                if (!egressStalls.mayOffer(session.id())) {
                    egressFramesWithheld.incrementAndGet();
                    continue;
                }
                int retries = 0;
                while (retries < 3) {
                    final long result;
                    try {
                        result = session.offer(broadcastBuffer, 0, msg.length);
                    } catch (IllegalArgumentException oversize) {
                        // Egress is leader-local output drained inside the apply callback. Letting
                        // this reach the apply-failure fence halted the leader, and the next leader
                        // held the same frame. Count the loss (OMS reconciles) and move on.
                        long n = egressOversizeDrops.incrementAndGet();
                        if (n == 1 || n % 1000 == 0) {
                            System.err.println("CRITICAL: egress frame exceeds the session's max message length"
                                + " (session=" + session.id() + ", len=" + msg.length + ", totalOversize=" + n
                                + "): " + oversize.getMessage() + " — frame lost; raise the egress term length");
                        }
                        break;
                    }
                    if (result > 0) {
                        // match#140: real delivery to this session — record its last-offer time.
                        egressSessionMetrics.recordDelivered(session.id(), System.currentTimeMillis());
                        egressStalls.accepted(session.id());
                        break;
                    } else if (result == Publication.BACK_PRESSURED || result == Publication.ADMIN_ACTION) {
                        egressStalls.refused(session.id());
                        if (!egressStalls.mayOffer(session.id())) {
                            retries = 3; // this session's offers of the flush are used up: the frame is lost for it
                            break;
                        }
                        retries++;
                        if (cluster != null) {
                            cluster.idleStrategy().idle();
                        }
                    } else {
                        // Session closed or not connected - skip it. Behavior UNCHANGED (still
                        // break, no retry, nothing dropped differently). match#140: previously
                        // this was invisible — count the disposition and per-session tally so a
                        // whole session going dark is greppable + on /metrics.
                        egressStalls.refused(session.id());
                        recordEgressSkip(session.id(), result);
                        break;
                    }
                }
                // match#115 audit: retries exhausted = the message was silently LOST for this
                // session with no accounting anywhere — the exact "frames skip between emit and
                // apply" shape. Count it loudly so egress loss is never invisible again.
                if (retries >= 3) {
                    long n = egressOfferGiveUps.incrementAndGet();
                    if (n == 1 || n % 1000 == 0) {
                        System.err.println("CRITICAL: egress offer gave up after its"
                            + " backpressured retries (session=" + session.id() + ", len=" + msg.length
                            + ", totalGiveUps=" + n + ") — frame lost; gateway will see a chain break");
                    }
                }
            }
            processed++;
        }
        // Stopped early with work still queued, so this drain was capped. The backlog is
        // deferred to the next flush (no loss). Count it (loud on the first hit and every 1000th)
        // so a takeover inheriting a deep queue is observable; a value pinned high in steady state
        // means egress cannot keep up with ingress.
        if (processed >= EGRESS_DRAIN_MAX && !queue.isEmpty()) {
            long n = drainCapped.incrementAndGet();
            if (n == 1 || n % 1000 == 0) {
                System.err.println("CRITICAL: egress drain hit per-cycle cap of " + EGRESS_DRAIN_MAX
                    + " with messages still queued (remaining=" + queue.size()
                    + ", cappedTotal=" + n + "); backlog deferred to the next flush (no loss)");
            }
        }
        return egressSessionMetrics.deliveredThisDrain();
    }

    // Drain-cap config: env MATCH_EGRESS_DRAIN_MAX wins over -Dmatch.egress.drain.max wins over the default.
    // Package-private and pure (takes the raw values) so the parse, the default, and the refusal are
    // unit testable. An explicitly set but unparseable or non-positive value is refused at startup
    // rather than silently defaulted (the strict-config house style; same posture as SnapshotCadence).
    static int resolveEgressDrainMax(final String envValue, final String propValue) {
        final String raw = envValue != null ? envValue : propValue;
        if (raw == null) {
            return DEFAULT_EGRESS_DRAIN_MAX;
        }
        final String source = envValue != null ? "MATCH_EGRESS_DRAIN_MAX" : "match.egress.drain.max";
        final int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException(source + "=" + raw
                    + " is not a valid integer; refusing to start with an ambiguous egress drain cap");
        }
        if (value <= 0) {
            throw new IllegalArgumentException(source + "=" + value
                    + " must be a positive per-drain message cap; refusing to start");
        }
        return value;
    }

    // package-private: lets the drain-cap test size its input to the configured cap.
    static int egressDrainMax() {
        return EGRESS_DRAIN_MAX;
    }

    // package-private: metric source (match_egress_drain_capped_total) and drain-cap test assertion.
    long drainCappedTotal() {
        return drainCapped.get();
    }

    @Override
    public void onStart(final Cluster cluster, final Image snapshotImage) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnStart(cluster, snapshotImage);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnStart(final Cluster cluster, final Image snapshotImage) {
        this.cluster = cluster;
        if (consensusReadiness != null) { consensusReadiness.start(cluster.aeron()); }

        System.out.println("SERVICE onStart: role=" + cluster.role() + ", memberId=" + cluster.memberId());
        System.out.flush();

        // Load snapshot if available. cluster.logPosition() is the snapshot's position here (see
        // startDurability), the P of the restored-book republish.
        if (snapshotImage != null) {
            // The container read the unit from the snapshot before onStart and the restore step binds it; without
            // a snapshot the first term event, which precedes every session message and timer, binds it.
            restoreSnapshot(com.openexchange.cluster.SnapshotImageReader.of(snapshotImage), cluster.idleStrategy(),
                    cluster.logPosition(), cluster.timeUnit());
        }

        // The container restored the sessions open at the snapshot before onStart,
        // and they never see onSessionOpen. Register them for egress, or a leader restored from a snapshot
        // taken after a client's SessionOpen sends that client nothing (keep-warm included) until it
        // reconnects. Egress only, no replicated state. The R0 halt applies to each restored principal.
        registerRestoredSessions(cluster);

        // Initialize event publishing for all markets
        initializeEventPublishing();

        // P1.2 (match#31): OMS-requested open-order membership snapshot
        sbeDemuxer.setOpenOrdersSnapshotRequestHandler(this::emitOpenOrdersSnapshot);

        sbeDemuxer.setJournalHeadRequestHandler(this::onJournalHeadRequest);

        // Slice C: EngineConfig commands route to the decision table. Order commands before the
        // genesis are refused by the demuxer (counted, nothing changes).
        sbeDemuxer.setEngineConfigHandler(this::applyEngineConfig);

        startMetricsServer();
        // The config status file of this member, written for the restored config right away when the snapshot
        // brought one. The cluster directory is resolved inside the guarded start: a failure there leaves the
        // writer unstarted and counted, never the callback failed.
        startConfigStatusWriter(() -> cluster.context().clusterDir().toPath());
        if (engine.configured()) {
            submitConfigStatus(null, null);
        }
        startDurability(cluster);
        startJournalRetention(cluster);
        startStallMetrics(cluster);

        System.out.println("SERVICE onStart complete, markets initialized");
        System.out.flush();
    }

    /**
     * Arm the snapshot rhythm and the log pruner.
     *
     * <p>Durability is not an add-on here: with no admin process in the picture,
     * this is the only thing standing between a running engine and the disk it
     * fills. Both are wired from the node's own Aeron client - no cluster
     * directory to locate, no second JVM, nothing for an operator to remember to
     * switch on.</p>
     *
     * <p>The cadence starts from {@code cluster.logPosition()}, which at this
     * moment is the recovery position: the last snapshot's position on a node
     * that recovered from one, 0 at genesis. Starting from 0 on a recovered node
     * would make it believe the whole log had accumulated since its last
     * snapshot and fire one immediately on every restart.</p>
     */
    private void startDurability(final Cluster cluster) {
        try {
            final int clusterId = cluster.context().clusterId();
            snapshotCadence.bind(
                    () -> com.openexchange.cluster.SnapshotCadence.findControlToggle(
                            cluster.aeron(), clusterId),
                    cluster.logPosition(), System.nanoTime());

            if (com.openexchange.cluster.SnapshotCadence.booleanFromEnv(
                    "SNAPSHOT_PRUNE_ENABLED", "snapshot.prune.enabled", true)) {
                final RetentionFloor floor = java.util.Objects.requireNonNull(retentionFloor,
                        "retentionFloor: set by ClusterConfig.create; the leader's archive admits no session without"
                                + " the member's peer credential");
                // The retention floor: the purge never passes a position another member may still need
                // (RETENTION_FLOOR, required: apply; report only logs it).
                logPruner = floor.wire(new com.openexchange.cluster.SnapshotLogPruner(
                        cluster.context().clusterDir(),
                        cluster.context().archiveContext().clone(),
                        cluster.aeron().countersReader(),
                        clusterId,
                        readiness::ready), cluster, () -> isLeader)
                        // The off-box bound: one more minimum on top of the retention floor (RETENTION_OFFBOX,
                        // required; off: no bound). Under required it needs a recorded genesis id (a config).
                        .offBoxWatermark(offBoxWatermark(cluster.context().clusterDir(), clusterId));
                logPruner.start();
            } else {
                System.out.println("[PRUNE] disabled by SNAPSHOT_PRUNE_ENABLED=false — "
                        + "this node's cluster log will grow until something else purges it");
            }
        } catch (final Exception e) {
            // Loud, and NOT fatal: a node that cannot arm its own durability is
            // still a node that must serve orders. But it is exactly the failure
            // that used to be invisible, so it is reported as what it is.
            System.err.println("SERVICE CRITICAL: snapshot cadence/log pruner did not start — "
                    + "this cluster will not snapshot or reclaim disk on its own: " + e);
            e.printStackTrace();
        }
    }

    /**
     * Start the journal retention thread: the kit's agent on the settlement journal's own archive. The member purges
     * its journal recordings itself, below what every registered reader applied; outside processes only deliver the
     * readers' cursors (reader files in this member's cluster directory). It does not hang on the log pruner:
     * {@code SNAPSHOT_PRUNE_ENABLED=false} leaves it running. Identity: engine match, this member's cluster id and
     * the recorded genesis id (the ME epoch every journal record carries), as the off-box watermark. The off-box
     * bound is the member's {@code RETENTION_OFFBOX} mode and its watermark file, as the log pruner reads them,
     * applied to a record's {@code egressSeq}.
     */
    private void startJournalRetention(final Cluster cluster) {
        final java.util.function.Supplier<AeronArchive.Context> journalArchive = settlementJournalArchive;
        if (journalArchive == null || !journalRetentionEnabled) {
            return; // the journal is dark on this node: no recording, nothing to retain
        }
        try {
            final int clusterId = cluster.context().clusterId();
            final org.agrona.concurrent.status.CountersReader counters = cluster.aeron().countersReader();
            final com.openexchange.cluster.OffBoxWatermark.Mode offBoxMode = offBoxModeOverride != null
                    ? offBoxModeOverride : com.openexchange.cluster.OffBoxWatermark.modeSetting();
            final com.openexchange.cluster.journal.JournalRetentionAgent agent =
                    new com.openexchange.cluster.journal.JournalRetentionAgent(cluster.context().clusterDir(),
                            journalArchive.get(),
                            com.openexchange.cluster.journal.JournalReaders.ENGINE_MATCH, clusterId,
                            () -> publishedGenesisId,
                            // the same check as the boot's (the money reader rule included): a refusal here
                            // starts no agent, so nothing is purged
                            com.match.infrastructure.journal.MatchJournalProfiles.checkBoot(true),
                            com.match.infrastructure.journal.MatchJournalProfiles.ALL)
                            .offBox(offBoxMode, () -> {
                                final int counterId = io.aeron.cluster.service.ClusterCounters.find(counters,
                                        io.aeron.AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID, clusterId);
                                return counterId == org.agrona.concurrent.status.CountersReader.NULL_COUNTER_ID
                                        ? -1 : counters.getCounterValue(counterId);
                            });
            agent.start();
            journalRetention = agent;
        } catch (final Throwable t) {
            // loud and not fatal, as for the pruner: a member that cannot arm its retention still serves orders. The
            // failure stays visible: match_journal_retention_agent_state 4 on /metrics and a line on /health.
            journalRetentionStartFailure = "did not start: " + t;
            System.err.println("SERVICE CRITICAL: journal retention did not start: this member will not reclaim the"
                    + " disk of its settlement journal recordings: " + t);
            t.printStackTrace();
        }
    }

    /**
     * The metrics body: the registry, then {@code match_journal_retention_*{journal}} and the per-reader series,
     * rendered by the kit agent (its reader label values are the files registered on this member).
     */
    String renderMetrics() {
        final MatchArchiveBoot boot = archiveBoot;
        final java.util.function.Supplier<String> auth = authMetrics;
        final java.util.function.Supplier<String> archiveAuth = archiveAuthMetrics;
        final String registry = metricsServer.render() + renderStallMetrics() + (auth == null ? "" : auth.get())
                + (boot == null ? "" : boot.metrics()) + (archiveAuth == null ? "" : archiveAuth.get());
        final com.openexchange.cluster.journal.JournalRetentionAgent retention = journalRetention;
        if (retention != null) {
            return registry + retention.renderMetrics("match");
        }
        return journalRetentionStartFailure == null ? registry
                : registry + com.openexchange.cluster.journal.JournalRetentionAgent.renderNotStarted("match");
    }

    /**
     * The duty-cycle and snapshot-duration series of this member ({@code match_consensus_module_*},
     * {@code match_service_*}, {@code match_snapshot_total_*}, {@code match_snapshot_service_*},
     * {@code match_archive_*}, {@code match_driver_*}), rendered by the kit; empty when the sampler did not start.
     */
    private String renderStallMetrics() {
        final com.openexchange.cluster.StallMetrics stall = stallMetrics;
        return stall == null ? "" : stall.renderMetrics();
    }

    /**
     * Start the kit's sampler of Aeron's duty-cycle and snapshot-duration counters: a daemon thread of its own that
     * reads the media driver's counters file once a second through its own read-only mapping. Nothing of it runs on
     * the service thread after this call. Loud and not fatal when it cannot start: the series are then absent.
     */
    private void startStallMetrics(final Cluster cluster) {
        try {
            final com.openexchange.cluster.StallMetrics stall = com.openexchange.cluster.StallMetrics.open("match",
                    cluster.aeron().context().aeronDirectoryName(), cluster.context().clusterId(),
                    cluster.context().serviceId());
            stall.start();
            stallMetrics = stall;
        } catch (final Throwable t) {
            System.err.println("SERVICE CRITICAL: the duty-cycle metrics did not start, /metrics has no"
                    + " match_*_max_cycle_time series on this member: " + t);
        }
    }

    /**
     * The probe the endpoint serves: the kit's readiness with the journal retention's hold in the detail line (a
     * journal in mode {@code readers} that is held, or a pass that fails). Live and ready are unchanged: a member
     * that keeps its journal serves.
     */
    com.openexchange.cluster.NodeReadiness.Probe probe() {
        final com.openexchange.cluster.NodeReadiness.Probe base = readiness.probe();
        final com.openexchange.cluster.journal.JournalRetentionAgent retention = journalRetention;
        final String error = retention == null ? journalRetentionStartFailure : retention.lastError();
        final MatchArchiveBoot boot = archiveBoot;
        // a pending host-restart loss flag: a degraded marker, never a readiness gate (the member is ready once caught
        // up), read from the flag file on every probe so an acknowledgement clears it without a restart
        final String loss = boot == null ? null : boot.healthText();
        if (error == null && loss == null) {
            return base;
        }
        return new com.openexchange.cluster.NodeReadiness.Probe(base.live(), base.ready(), base.detail()
                + (error == null ? "" : " journal-retention: " + error) + (loss == null ? "" : " " + loss));
    }

    /**
     * Set by the launcher before launch: the archive boot of this member, whose counters and loss flags /metrics and
     * /health carry. Null in a rig that launches no archive through it.
     */
    void archiveBoot(final MatchArchiveBoot boot) {
        this.archiveBoot = boot;
    }

    /** This member's off-box watermark: engine match, its cluster id, and the genesis id the service thread publishes. */
    private com.openexchange.cluster.OffBoxWatermark offBoxWatermark(final java.io.File clusterDir, final int clusterId) {
        final java.util.function.LongSupplier genesis = () -> publishedGenesisId;
        return offBoxModeOverride == null
                ? new com.openexchange.cluster.OffBoxWatermark(clusterDir,
                        com.openexchange.cluster.OffBoxWatermark.ENGINE_MATCH, clusterId, genesis)
                : new com.openexchange.cluster.OffBoxWatermark(clusterDir,
                        com.openexchange.cluster.OffBoxWatermark.ENGINE_MATCH, clusterId, genesis, offBoxModeOverride,
                        offBoxSetting(com.openexchange.cluster.OffBoxWatermark.ALARM_BYTES_ENV,
                                com.openexchange.cluster.OffBoxWatermark.ALARM_BYTES_PROP, "the off-box alarm bytes",
                                com.openexchange.cluster.OffBoxWatermark.MIN_ALARM_BYTES,
                                com.openexchange.cluster.OffBoxWatermark.MAX_ALARM_BYTES),
                        offBoxSetting(com.openexchange.cluster.OffBoxWatermark.STALE_MS_ENV,
                                com.openexchange.cluster.OffBoxWatermark.STALE_MS_PROP, "the off-box stale bound in ms",
                                com.openexchange.cluster.OffBoxWatermark.MIN_STALE_MS,
                                com.openexchange.cluster.OffBoxWatermark.MAX_STALE_MS));
    }

    /** A required off-box bound for the mode seam above: the names and range the kit reads; no default. */
    private static long offBoxSetting(final String env, final String prop, final String what, final long min,
                                      final long max) {
        return com.match.infrastructure.ClusterMembership.integer(System::getenv, System::getProperty, env, prop,
                what, min, max);
    }

    // ==================== config status file ====================

    /** Test seam: the writer's file operation (a failing disk in the fault tests). */
    volatile ConfigStatusWriter.Sink configStatusSink = ConfigStatusWriter.ATOMIC_FILE;
    // The writer of config-status.json in this member's cluster directory; null before onStart or when it failed
    // to start (configStatusStartFailed).
    private volatile ConfigStatusWriter configStatusWriter;
    private volatile boolean configStatusStartFailed;
    // The recorded config last handed to the writer (service thread only): a new reference is a FRESH or a BUMP.
    private com.match.application.engine.EngineConfigState configStatusSubmitted;
    // The member id ClusterConfig.create was given; -1 when the service runs without it (then the metrics' id).
    private volatile int configuredMemberId = -1;
    private String configStatusBuild = com.openexchange.cluster.BuildInfo.UNKNOWN;
    // The log time of the session message being applied (applyOnSessionMessage), the appliedAt of a config it records.
    private long entryLogTime;

    /** Set by {@code ClusterConfig.create} before launch: this member's id. */
    void memberId(final int memberId) {
        this.configuredMemberId = memberId;
    }

    /**
     * Start the writer thread of the config status file in {@code clusterDir}. Loud and not fatal when it cannot
     * start: the file is then not written and {@code match_config_status_write_failures_total} reads 1. Package-
     * private for the tests that drive the service without onStart.
     */
    void startConfigStatusWriter(final java.util.function.Supplier<java.nio.file.Path> clusterDir) {
        try {
            configStatusBuild = (buildInfo != null ? buildInfo
                    : com.openexchange.cluster.BuildInfo.of(AppClusteredService.class)).build();
            configStatusWriter = new ConfigStatusWriter(clusterDir.get(), configStatusSink).start();
        } catch (final Throwable t) {
            configStatusStartFailed = true;
            System.err.println("SERVICE CRITICAL: the config status writer did not start, "
                    + ConfigStatusWriter.FILE_NAME + " is not written on this member: " + t);
        }
    }

    /** The config status writer of this member; null before it started (tests). */
    ConfigStatusWriter configStatusWriter() {
        return configStatusWriter;
    }

    /**
     * The EngineConfig handler: the decision table, then, when the recorded config changed (FRESH, BUMP, SWITCH), the
     * config status of the entry that applied it. Every other decision records nothing and writes nothing.
     */
    private void applyEngineConfig(final com.match.application.engine.EngineConfigState incoming) {
        engineConfigStateMachine.onEngineConfig(incoming);
        if (engine.getEngineConfig() != configStatusSubmitted) {
            submitConfigStatus(entryLogTime, engine.getCurrentLogPosition());
        }
    }

    /**
     * Service thread: hand the recorded config to the writer (an immutable value and one reference store; the
     * writer thread renders and writes). {@code appliedAt} and {@code logPosition} are null after a snapshot
     * load, which does not carry the entry that applied the config.
     */
    private void submitConfigStatus(final Long appliedAt, final Long logPosition) {
        final com.match.application.engine.EngineConfigState recorded = engine.getEngineConfig();
        if (recorded == null) {
            return;
        }
        configStatusSubmitted = recorded;
        final ConfigStatusWriter writer = configStatusWriter;
        if (writer != null) {
            final int member = configuredMemberId >= 0 ? configuredMemberId : nodeMetrics.memberId();
            writer.submit(new ConfigStatusWriter.Status(member, configStatusBuild, recorded, appliedAt, logPosition));
        }
    }

    /** Service thread: publish the recorded genesis id when it changed (a FRESH config, a restore). */
    private void publishGenesisId() {
        final com.match.application.engine.EngineConfigState config = engine.getEngineConfig();
        final long recorded = config == null ? 0L : config.genesisId;
        if (recorded != publishedGenesisId) {
            publishedGenesisId = recorded;
        }
    }

    /** Set by {@code ClusterConfig.create} before launch: the port the node endpoint binds. */
    void nodeEndpointPort(final int port) {
        this.nodeEndpointPort = port;
    }

    /** The port the node endpoint binds (0 when no cluster config set one). */
    int nodeEndpointPort() {
        return nodeEndpointPort;
    }

    /**
     * match#33: node /health, /ready and /metrics on the port {@code ClusterConfig.create} computed from the port
     * base, the member id and the stride (the same port on every host at stride 0).
     */
    private void startMetricsServer() {
        // cluster.memberId() is -1 during onStart (not yet joined): the id is the one the launcher read
        // (ClusterMembership) and ClusterConfig.create handed over. Without it no port was handed over either,
        // and the endpoint below is not started.
        if (configuredMemberId >= 0) {
            nodeMetrics.setMemberId(configuredMemberId);
        }
        nodeMetrics.setRole(cluster.role().code());
        isLeader = cluster.role() == Cluster.Role.LEADER;
        try {
            final int port = nodeEndpointPort;
            if (port <= 0) {
                throw new IllegalStateException("no node endpoint port was set (ClusterConfig.create sets it); the"
                        + " endpoint is not started and this node reads as dead");
            }
            metricsServer = new com.match.infrastructure.metrics.NodeMetricsServer(nodeMetrics)
                    .counter("match_orders_submitted_total", "Orders admitted by the engine", sbeDemuxer::createOrderCount)
                    .counter("match_ingress_schema_rejects_total",
                            "Ingress frames dropped for a schemaId/version mismatch before decode",
                            sbeDemuxer::schemaRejectCount)
                    .counter("match_ingress_decode_rejects_total",
                            "Ingress frames rejected before application for invalid frame bounds or body decoding",
                            sbeDemuxer::decodeRejectCount)
                    .counter("match_ingress_apply_errors_total",
                            "Unexpected application faults that fence this instance and trigger immediate process exit",
                            sbeDemuxer::applyErrorCount)
                    // Slice C: behaviour-versioning surface. The gauge is the constant behavior
                    // version set this build supports ({2}); the counters are the EngineConfig
                    // decision table + the refusal before the genesis.
                    .gauge("match_supported_behavior_versions",
                            "Behavior versions this build supports, as a bitmask (bit v-1): 2 = {2}",
                            () -> engine.behaviors().mask())
                    .gauge("match_engine_behavior_version",
                            "Recorded behaviour version of the replicated EngineConfig; 0 when none is recorded",
                            engineConfigStateMachine::recordedBehaviorVersion)
                    .gauge("match_member_compat_generation",
                            "Member version generation of this build (S4): members of different generations never share a cluster",
                            () -> (long) memberCompat.generation())
                    .gauge("match_member_compat_level",
                            "Member version level of this build (S4): a cluster runs level N and N-1 of one generation",
                            () -> (long) memberCompat.level())
                    .gauge("match_supported_min_wire_version",
                            "Lowest order-schema version this build decodes (the wire floor)",
                            () -> (long) MatchMemberCompat.WIRE_FLOOR)
                    .gauge("match_supported_max_wire_version",
                            "Highest order-schema version this build decodes",
                            () -> (long) engine.behaviors().maxOrderWire())
                    .gauge("match_engine_max_wire_version",
                            "Recorded wire ceiling (maxWireVersion) of the replicated EngineConfig; 0 when none is recorded",
                            engineConfigStateMachine::recordedMaxWireVersion)
                    .gauge("match_engine_me_epoch",
                            "Recorded ME epoch (the genesisId bound by the genesis FRESH); 0 when unbound. Compare as text (identity, not magnitude)",
                            () -> engine.meIdentity().meEpoch())
                    .gauge("match_engine_next_journal_seq",
                            "The next ME journalSeq this engine will allocate (0 while unbound); minus one is the last journalSeq allocated. Input of the core's rollback precheck",
                            () -> engine.meIdentity().nextJournalSeq())
                    .counter("match_journal_ring_backpressure_events_total",
                            "Journal entries that met a full settlement-journal ring at least once (the service thread then blocks); node-local",
                            () -> {
                                final com.match.infrastructure.journal.SettlementJournal j = settlementJournal;
                                return j == null ? 0L : j.backpressureEvents();
                            })
                    .counter("match_engine_config_stale_total",
                            "EngineConfig commands with configVersion <= the recorded one",
                            engineConfigStateMachine::staleCount)
                    .counter("match_engine_config_bumps_total",
                            "EngineConfig BUMP decisions: recorded configVersion and wire ceiling raised",
                            engineConfigStateMachine::bumpCount)
                    .counter("match_engine_config_switches_total",
                            "EngineConfig SWITCH decisions: the recorded behaviour went up by one",
                            engineConfigStateMachine::switchCount)
                    .counter("match_ingress_above_ceiling_invalid_total",
                            "DurableOrderCommand frames above the recorded wire ceiling, journaled as INVALID (record 3 result 8)",
                            sbeDemuxer::aboveCeilingInvalidCount)
                    .counter("match_ingress_above_ceiling_drops_total",
                            "Frames of any other template above the recorded wire ceiling (14 before a genesis), dropped without mutation or journal",
                            sbeDemuxer::aboveCeilingDropCount)
                    .counter("match_dark_engine_config_records_total",
                            "EngineConfig FRESH/BUMP decisions applied but not journaled because the settlement journal is off on this node",
                            eventPublisher::getDarkEngineConfigCount)
                    // #224: the EFFECTIVE engine-creation values: the recorded replicated config,
                    // the only source of them since S4. -1 = no effective values yet (before the
                    // first EngineConfig).
                    .gauge("match_engine_effective_book_capacity",
                            "Effective per-book order capacity of THIS node's engines (0 for impl=direct; -1 pre-config). Declared-vs-effective precheck input (#224)",
                            engineConfigStateMachine::effectiveBookCapacity)
                    .gauge("match_engine_effective_max_matches_per_order",
                            "Effective per-order match cap of THIS node's engines (-1 pre-config). Declared-vs-effective precheck input (#224)",
                            engineConfigStateMachine::effectiveMaxMatchesPerOrder)
                    .gauge("match_engine_effective_max_orders_per_level",
                            "Effective per-level order cap of THIS node's engines (0 for impl=array; -1 pre-config). Declared-vs-effective precheck input (#224)",
                            engineConfigStateMachine::effectiveMaxOrdersPerLevel)
                    .gauge("match_engine_effective_impl",
                            "Effective engine implementation of THIS node as the EngineImpl wire value (0 = array, 1 = direct; -1 pre-config). Declared-vs-effective precheck input (#224)",
                            engineConfigStateMachine::effectiveImplWire)
                    .gaugeUnsigned("match_engine_effective_config_hash",
                            "Canonical hash of THIS node's effective engine-creation config: SHA-256 of the canonical string (see EngineConfigState.canonicalString), first 8 bytes as unsigned 64-bit big-endian; 0 pre-config. Compare as text — identity, not magnitude (#224)",
                            engineConfigStateMachine::effectiveConfigHash)
                    .counter("match_config_status_writes_total",
                            "config-status.json files written in this member's cluster directory (after the genesis, a snapshot load or a config change)",
                            () -> { final ConfigStatusWriter w = configStatusWriter; return w == null ? 0L : w.writeCount(); })
                    .counter("match_config_status_write_failures_total",
                            "config-status.json writes that failed on this member (the writer not starting counts 1); nothing in the cluster depends on the file",
                            () -> { final ConfigStatusWriter w = configStatusWriter;
                                    return w == null ? (configStatusStartFailed ? 1L : 0L) : w.failureCount(); })
                    .counter("match_engine_config_duplicates_total",
                            "EngineConfig commands identical to the recorded config — idempotent no-op ACKs",
                            engineConfigStateMachine::duplicateCount)
                    .counter("match_engine_config_rejects_total",
                            "EngineConfig commands rejected: every REJECTED_* decision of the decision table, structurally invalid included",
                            engineConfigStateMachine::rejectCount)
                    .counter("match_engine_config_genesis_non_virgin_refusals_total",
                            "Genesis EngineConfigs refused INVALID because the engine already held state; should stay 0",
                            engineConfigStateMachine::nonVirginGenesisCount)
                    .counter("match_preconfig_order_rejects_total",
                            "DurableOrderCommand and ReleaseCommandIds frames refused before the genesis: no config recorded, no engine existed, nothing applied or journaled",
                            sbeDemuxer::preConfigOrderRejectCount)
                    .counter("match_engine_unconfigured_refusals_total",
                            "Engine entry points refused before the genesis (the engine belt behind the demuxer's refusal); should stay 0",
                            engine::unconfiguredRefusalCount)
                    .counter("match_orders_terminal_total", "Terminal order statuses published", eventPublisher::terminalStatusCount)
                    .counter("match_egress_disruptor_exceptions_total",
                            "OMS-lane Disruptor handler exceptions swallowed (event lost pre-statusSeq); should be ~zero",
                            eventPublisher::disruptorExceptionCount)
                    .counter("match_egress_oversize_drops_total",
                            "Egress frames larger than the session publication's max message length (term length / 8), lost for that session; should stay 0",
                            egressOversizeDrops::get)
                    .counter("match_durable_duplicates_suppressed_total",
                            "Equal-intent duplicates of a recorded durable command suppressed: nothing journaled, no journalSeq consumed",
                            engine::suppressedDuplicateCount)
                    // The ledger v2 gauges (0 before the genesis) and one plain series per cause (NodeMetricsServer has no labels).
                    // Volatile reads of service-thread writes.
                    .gauge("match_command_ledger_size",
                            "Inflight entries of the durable command ledger v2; the size record 3/4 report",
                            engine::ledgerSizeGauge)
                    .gauge("match_command_ledger_capacity",
                            "Recorded commandLedgerCapacity C of the ledger v2; 0 before the genesis",
                            engine::ledgerCapacityGauge)
                    .gauge("match_command_ledger_floors",
                            "UP_TO floors held by the ledger v2",
                            engine::ledgerFloorsGauge)
                    .gauge("match_command_ledger_tombstone_ranges",
                            "Merged ORDER tombstone ranges of the ledger v2; grows only with never-released ids",
                            engine::ledgerRangesGauge)
                    .counter("match_durable_released_total",
                            "Durable commands refused RELEASED (record 3 result 7): the id is under a floor or a tombstone",
                            engine::releasedCount)
                    .counter("match_durable_invalid_kind_bits_total",
                            "Behaviour-2 durable commands with (idLow & 3) != kind journaled INVALID",
                            engine::invalidKindBitsCount)
                    .counter("match_durable_invalid_owner_id_total",
                            "Behaviour-2 durable commands with omsOrderId != idHigh journaled INVALID",
                            engine::invalidOwnerIdCount)
                    .counter("match_durable_invalid_sign_total",
                            "Behaviour-2 durable commands with idHigh < 1 or idLow < 0 journaled INVALID",
                            engine::invalidSignCount)
                    .counter("match_durable_invalid_tif_total",
                            "Behaviour-2 durable commands with a timeInForce outside the allow-list journaled INVALID",
                            engine::invalidTifCount)
                    .counter("match_durable_invalid_amend_reference_total",
                            "Behaviour-2 UPDATEs with expectedOldRemaining 0 journaled INVALID",
                            engine::invalidAmendReferenceCount)
                    .counter("match_durable_invalid_amend_type_total",
                            "Behaviour-2 UPDATEs with orderType MARKET journaled INVALID",
                            engine::invalidAmendTypeCount)
                    .counter("match_durable_invalid_market_price_total",
                            "Behaviour-2 MARKET creates without a worst price journaled INVALID",
                            engine::invalidMarketPriceCount)
                    .counter("match_durable_invalid_execute_before_total",
                            "Durable commands with a negative time limit, or one on a command that is not a MARKET, IOC or FOK create, journaled INVALID",
                            engine::invalidExecuteBeforeCount)
                    .counter("match_too_late_total",
                            "MARKET, IOC and FOK creates refused TOO_LATE: applied after their time limit, nothing traded",
                            engine::tooLateCount)
                    .counter("match_immediate_without_limit_total",
                            "MARKET, IOC and FOK creates admitted without a time limit, each once (only a fired stop order is sent without one)",
                            engine::immediateWithoutLimitCount)
                    .counter("match_tif_ioc_total",
                            "Behaviour-2 IOC limit creates applied",
                            engine::iocCount)
                    .counter("match_tif_ioc_remainder_total",
                            "Behaviour-2 IOC limit creates that ended CANCELLED with a remainder",
                            engine::iocRemainderCount)
                    .counter("match_tif_fok_total",
                            "Behaviour-2 FOK limit creates applied",
                            engine::fokCount)
                    .counter("match_tif_fok_unfillable_total",
                            "Behaviour-2 FOK limit creates CANCELLED FOK_UNFILLABLE by the pre-walk",
                            engine::fokUnfillableCount)
                    .counter("match_market_budget_exhausted_total",
                            "Behaviour-2 market buys ended by the budget before the quantity bound",
                            engine::marketBudgetExhaustedCount)
                    .counter("match_amend_reduced_total",
                            "Behaviour-2 amends that placed a leg reduced by in-window fills",
                            engine::amendReducedCount)
                    .counter("match_amend_no_remainder_total",
                            "Behaviour-2 amends whose in-window fills reached the new quantity: leg cancelled, nothing placed",
                            engine::amendNoRemainderCount)
                    .counter("match_amend_remaining_mismatch_total",
                            "Behaviour-2 amends refused because the leg's remaining exceeds expectedOldRemaining",
                            engine::amendRemainingMismatchCount)
                    .counter("match_durable_capacity_total",
                            "Durable commands refused CAPACITY at the recorded C",
                            engine::capacityCount)
                    .counter("match_release_applied_total",
                            "ReleaseCommandIds entries APPLIED (a floor rise or a tombstone)",
                            engine::releaseAppliedCount)
                    .counter("match_release_noop_total",
                            "ReleaseCommandIds entries that changed no state",
                            engine::releaseNoopCount)
                    .counter("match_release_leg_live_total",
                            "ORDER releases refused LEG_LIVE: a leg naming the order still rests",
                            engine::releaseLegLiveCount)
                    .counter("match_release_noop_frames_total",
                            "ReleaseCommandIds frames whose entries were all NOOP: nothing journaled, no journalSeq",
                            engine::releaseNoopFrameCount)
                    .counter("match_dark_command_releases_total",
                            "Record 4 release frames applied but not journaled because the settlement journal is off on this node",
                            eventPublisher::getDarkCommandReleaseCount)
                    .counter("match_ingress_unknown_template_drops_total",
                            "Ingress frames of a template this build does not serve (retired ids 1-3 and 28, egress-only or unknown ids), dropped without mutation, journal or egress",
                            sbeDemuxer::unknownTemplateDropCount)
                    .counter("match_dark_command_outcomes_total",
                            "Durable command outcomes applied but not journaled because the settlement journal is off on this node; OMS cannot resolve them from this node",
                            eventPublisher::getDarkCommandOutcomeCount)
                    .counter("match_overflow_rejects_total", "Orders rejected for fixed-point overflow", engine::getOverflowRejectCount)
                    .counter("match_invalid_qty_rejects_total", "Orders rejected for non-positive quantity", engine::getInvalidQuantityRejectCount)
                    .counter("match_trades_total", "Trades executed (trade id high-water mark; engine-owned)", engine::getTradeIdGenerator)
                    .counter("match_dropped_market_msgs_total", "Lossy market-data egress drops", droppedMessages::get)
                    .counter("match_follower_egress_skipped_total", "Lossy market-data egress skipped on followers (no consumer)", followerSkipped::get)
                    .counter("match_dropped_oms_egress_total", "Reliable OMS egress drops (should stay 0)", droppedOmsEgress::get)
                    .counter("match_egress_offer_giveups_total", "Frames lost to exhausted backpressure retries at session.offer (should stay 0)", egressOfferGiveUps::get)
                    .counter("match_egress_drain_capped_total", "Egress drains that hit the per-cycle drain cap (EGRESS_DRAIN_MAX) with work still queued; backlog deferred to the next flush (no loss). Climbs during a leader takeover inheriting a deep queue", this::drainCappedTotal)
                    .counter("match_publisher_dropped_trade_total", "Reliable OMS trade-egress dropped by market publishers (buffer-full or flush error; should stay 0)", eventPublisher::droppedTradeEgressTotal)
                    .counter("match_publisher_dropped_status_total", "Reliable OMS status-egress dropped by market publishers (buffer-full or flush error; should stay 0)", eventPublisher::droppedStatusEgressTotal)
                    .counter("match_unknown_timers_total", "Fired cluster timers other than the flush timer (no other timer is ever scheduled)", () -> unknownTimerCount)
                    .counter("match_flush_timer_fires_total", "Egress flush timer fires while leading (per-term id)", () -> flushTimerFireCount)
                    .counter("match_epoch_hello_sent_total",
                            "ClusterHeartbeat epoch hellos sent to new sessions from the leader's flush timer",
                            () -> epochHelloSentCount)
                    .gauge("match_flush_timer_term",
                            "Leadership term of the last armed flush timer id (base + term * 1e6); -1 before any",
                            () -> flushTimerTerm)
                    .counter("match_ingress_unauthorized_total",
                            "Ingress frames refused by the session-class rows: no mutation, journal, journalSeq or egress",
                            sbeDemuxer::unauthorizedRejectCount)
                    .counter("match_aeron_errors_total",
                            "Aeron error handler invocations, without what clients sent and the member refused or could not read",
                            AeronCluster.AERON_ERROR_COUNT::get)
                    .counter("match_archive_refused_requests_total",
                            "Requests this member's archives refused and reported: not authorised, on another"
                                    + " connection's session, or on no session; and the control sessions they ended",
                            () -> AeronCluster.CLIENT_INPUT_ERRORS.count(ClientInputErrors.Kind.REFUSED_REQUEST))
                    .counter("match_malformed_client_frames_total",
                            "Frames of remote clients this member could not read (archive control, cluster ingress,"
                                    + " consensus), and connect requests with an invalid response channel",
                            () -> AeronCluster.CLIENT_INPUT_ERRORS.count(ClientInputErrors.Kind.MALFORMED_FRAME))
                    .counter("match_driver_refused_channels_total",
                            "Channels this member's media driver refused and streams a receiver refused (embedded driver)",
                            () -> AeronCluster.CLIENT_INPUT_ERRORS.count(ClientInputErrors.Kind.REFUSED_CHANNEL))
                    // Durability, scrapeable. These four are the whole answer to "is this cluster still writing restore
                    // points and still reclaiming disk" — the question that went
                    // unanswered for sixteen hours on 2026-07-25.
                    .gauge("match_log_bytes_since_snapshot",
                            "Cluster-log bytes written since the last snapshot; climbs to the "
                            + "SNAPSHOT_LOG_BYTES threshold and drops back to 0",
                            snapshotCadence::logBytesSinceSnapshot)
                    .counter("match_snapshot_requests_total",
                            "Snapshots this node requested while leading",
                            snapshotCadence::requestCount)
                    .counter("match_log_prunes_total",
                            "Archive purges run on this node after a snapshot",
                            () -> logPruner == null ? 0 : logPruner.prunesRun())
                    .counter("match_log_bytes_reclaimed_total",
                            "Cluster-log bytes reclaimed on this node; flat while the log grows "
                            + "means the disk is filling",
                            () -> logPruner == null ? 0 : logPruner.bytesReclaimed())
                    .gauge("match_egress_queue_oms", "Queued reliable OMS egress messages", omsEgressQueue::size)
                    .gauge("match_egress_queue_market", "Queued lossy market-data messages", marketDataQueue::size)
                    .gauge("match_egress_queue_oms_bytes", "Bytes queued for OMS egress", omsEgressBytes::get)
                    .gauge("match_egress_queue_market_bytes", "Bytes queued for market-data egress", marketDataBytes::get)
                    .gauge("match_client_sessions", "Connected cluster client sessions", () -> clientSessions.getAllSessions().size())
                    .gauge("match_last_egress_age_ms", "Milliseconds since the last egress send (leader only)",
                            () -> lastEgressSendMs == 0 ? -1 : System.currentTimeMillis() - lastEgressSendMs)
                    .gauge("match_settlement_sessions",
                            "Connected sessions that receive settlement egress (FORWARDER, ADMIN)",
                            () -> clientSessions.getSettlementSessions().size())
                    .gauge("match_last_settlement_egress_age_ms",
                            "Milliseconds since a settlement-entitled session (FORWARDER, ADMIN) last received "
                            + "settlement egress (leader only; -1 = never)",
                            () -> lastSettlementEgressMs == 0 ? -1 : System.currentTimeMillis() - lastSettlementEgressMs)
                    // match#140: per-session egress delivery observability. A session going dark
                    // (NOT_CONNECTED/CLOSED/MAX_POSITION_EXCEEDED) was an invisible `break`; these
                    // make a single-session blackout greppable + scrapeable. Aggregate + per-disposition.
                    .counter("match_egress_session_skips_total",
                            "Egress offers skipped for a non-backpressure disposition, all sessions (session went dark; match#140)",
                            egressSessionMetrics::totalSkips)
                    .counter("match_egress_skips_not_connected_total",
                            "Egress offers skipped because the session was NOT_CONNECTED (match#140)",
                            egressSessionMetrics::skipsNotConnected)
                    .counter("match_egress_skips_closed_total",
                            "Egress offers skipped because the session was CLOSED (match#140)",
                            egressSessionMetrics::skipsClosed)
                    .counter("match_egress_skips_max_position_total",
                            "Egress offers skipped for MAX_POSITION_EXCEEDED (match#140)",
                            egressSessionMetrics::skipsMaxPosition)
                    .counter("match_egress_skips_other_total",
                            "Egress offers skipped for any other non-positive disposition (match#140)",
                            egressSessionMetrics::skipsOther)
                    .counter("match_egress_frames_withheld_total",
                            "Egress frames not offered to a session that refused its earlier offers of the same flush"
                            + " (lost for that session only)", this::egressFramesWithheldTotal)
                    .counter("match_egress_stalled_session_closes_total",
                            "Sessions the leader asked the cluster to close because they accepted no egress for the"
                            + " session timeout", this::egressStallCloseTotal)
                    .gauge("match_egress_stalled_sessions",
                            "Sessions whose last egress offer was refused (leader only)", () -> egressStalledSessions)
                    .gauge("match_egress_session_last_offer_age_ms",
                            "Max ms since a successful per-session egress offer across sessions; climbs "
                            + "during a single-session blackout while match_last_egress_age_ms stays "
                            + "healthy (-1 = no session has delivered yet; match#140)",
                            () -> egressSessionMetrics.maxSessionOfferAgeMs(System.currentTimeMillis()));
            for (final com.openexchange.cluster.OffBoxWatermark.Gauge g
                    : com.openexchange.cluster.OffBoxWatermark.Gauge.values()) {
                metricsServer.gauge("match_" + g.metricName(), g.help(), () -> {
                    final com.openexchange.cluster.SnapshotLogPruner p = logPruner;
                    return g.read(p == null ? null : p.offBoxWatermark());
                });
            }
            // One port, three answers. The metrics registry stays where it is;
            // the endpoint just renders it alongside the probes.
            capabilities = MatchMemberCompat.capabilities(memberCompat,
                    com.match.infrastructure.TransportConfig.driverMode()
                            == com.match.infrastructure.TransportConfig.DriverMode.EXTERNAL ? "external" : "embedded");
            publishRecorded();
            nodeEndpoint = new com.openexchange.cluster.NodeEndpoint(this::probe, this::renderMetrics)
                    .withBuild(buildInfo != null ? buildInfo
                            : com.openexchange.cluster.BuildInfo.of(AppClusteredService.class))
                    .capabilities(capabilities);
            nodeEndpoint.start(port);
        } catch (Exception e) {
            // Metrics must never take a node down.
            System.err.println("METRICS: failed to start node metrics server: " + e.getMessage());
        }
        // Started, but NOT ready: the snapshot is loaded and the log replay may
        // still be running. Readiness waits for current consensus and application evidence,
        // which Aeron delivers once recovery is behind us.
        readiness.started();
    }

    // ---- P1.2 (match#31): open-order membership snapshot for OMS repair ----

    private static final int OPEN_ORDERS_CHUNK = 512;
    private final org.agrona.ExpandableArrayBuffer openOrdersBuffer = new org.agrona.ExpandableArrayBuffer(64 * 1024);
    private final MessageHeaderEncoder openOrdersHeaderEncoder = new MessageHeaderEncoder();
    private final com.match.infrastructure.generated.OpenOrdersSnapshotEncoder openOrdersEncoder =
            new com.match.infrastructure.generated.OpenOrdersSnapshotEncoder();

    /**
     * Emit the full open-order membership set (cluster orderId + omsOrderId when
     * known) as chunked OpenOrdersSnapshot egress. Runs on the service thread for
     * every replica (the command is logged/deterministic) but mutates no state,
     * and only the LEADER enqueues egress — followers have no sessions and must
     * not fill their egress byte budget with output nobody drains.
     *
     * snapshotMaxOrderId is the orderId generator at emission time: the OMS only
     * terminalizes absent orders BELOW this cutoff, so orders created after the
     * snapshot can never be misclassified.
     */
    private void emitOpenOrdersSnapshot(long requestId) {
        if (cluster == null || cluster.role() != Cluster.Role.LEADER) {
            return;
        }
        final long snapshotMaxOrderId = engine.getOrderIdGenerator();

        // Gather all resting orderIds (snapshot-codec enumeration: orderId is
        // tuple slot 0 of every 4-long record). Rare repair path — allocation OK.
        final java.util.ArrayList<long[]> sides = new java.util.ArrayList<>();
        final Int2ObjectHashMap<com.match.application.orderbook.MatchingEngine> engines = engine.getEngines();
        final Int2ObjectHashMap<com.match.application.orderbook.MatchingEngine>.ValueIterator it =
                engines.values().iterator();
        int total = 0;
        while (it.hasNext()) {
            final com.match.application.orderbook.MatchingEngine me = it.next();
            final long[] bids = me.getBidOrders();
            final long[] asks = me.getAskOrders();
            sides.add(bids);
            sides.add(asks);
            total += bids.length / 4 + asks.length / 4;
        }

        int chunkIndex = 0;
        int written = 0;
        long[] chunk = new long[OPEN_ORDERS_CHUNK];
        int inChunk = 0;
        for (long[] side : sides) {
            for (int i = 0; i < side.length; i += 4) {
                chunk[inChunk++] = side[i];
                written++;
                if (inChunk == OPEN_ORDERS_CHUNK) {
                    encodeAndSendOpenOrdersChunk(requestId, snapshotMaxOrderId, chunkIndex++,
                            written == total, chunk, inChunk);
                    inChunk = 0;
                }
            }
        }
        // Final (possibly empty) chunk always carries isLast so the OMS can
        // complete reconciliation even with zero open orders.
        if (inChunk > 0 || chunkIndex == 0) {
            encodeAndSendOpenOrdersChunk(requestId, snapshotMaxOrderId, chunkIndex++, true, chunk, inChunk);
        }
        System.out.println("[P1.2] OpenOrdersSnapshot emitted: requestId=" + requestId
                + " orders=" + total + " chunks=" + chunkIndex
                + " maxOrderId=" + snapshotMaxOrderId);
    }

    private void encodeAndSendOpenOrdersChunk(long requestId, long snapshotMaxOrderId,
                                              int chunkIndex, boolean isLast,
                                              long[] orderIds, int count) {
        openOrdersEncoder.wrapAndApplyHeader(openOrdersBuffer, 0, openOrdersHeaderEncoder);
        openOrdersHeaderEncoder.version(engine.versions().orderWire());
        openOrdersEncoder
                .requestId(requestId)
                .snapshotMaxOrderId(snapshotMaxOrderId)
                .chunkIndex(chunkIndex)
                .isLast((short) (isLast ? 1 : 0));
        final com.match.infrastructure.generated.OpenOrdersSnapshotEncoder.OrdersEncoder group =
                openOrdersEncoder.ordersCount(count);
        for (int i = 0; i < count; i++) {
            group.next()
                    .orderId(orderIds[i])
                    .omsOrderId(engine.getOmsOrderIdFor(orderIds[i]));
        }
        final int length = MessageHeaderEncoder.ENCODED_LENGTH + openOrdersEncoder.encodedLength();
        aeronBroadcaster.broadcastReliable(openOrdersBuffer, 0, length);
    }

    // ---- the journal head, asked through the log ----

    // Leader only: the answers no offer took yet, by asking session, {checkTerm, checkTimeUs, journalHead}. The head is
    // the one at the question's own log position, however late the answer leaves. A session's newer question replaces
    // its older one. Node-local egress: no replicated state, no journal record, nothing in the snapshot.
    private final org.agrona.collections.Long2ObjectHashMap<long[]> journalHeadPending =
            new org.agrona.collections.Long2ObjectHashMap<>();
    private final MessageHeaderEncoder journalHeadHeaderEncoder = new MessageHeaderEncoder();
    private final com.match.infrastructure.generated.JournalHeadEncoder journalHeadEncoder =
            new com.match.infrastructure.generated.JournalHeadEncoder();
    private final UnsafeBuffer journalHeadBuffer = new UnsafeBuffer(new byte[MessageHeaderEncoder.ENCODED_LENGTH
            + com.match.infrastructure.generated.JournalHeadEncoder.BLOCK_LENGTH]);

    /**
     * A RequestJournalHead at its log position. Every member applies it and changes nothing; the leader answers the
     * session that asked. The question came back through the log, so a majority of the members holds it: a leader cut
     * off from them never gets here, and every record this ME assigned before the question was asked is in the answer.
     */
    private void onJournalHeadRequest(final long clusterSessionId, final long checkTerm, final long checkTimeUs) {
        if (cluster == null || cluster.role() != Cluster.Role.LEADER) {
            return;
        }
        journalHeadPending.put(clusterSessionId,
                new long[] {checkTerm, checkTimeUs, engine.meIdentity().journalHead()});
        sendJournalHeads();
    }

    /** Offer every waiting answer once, to its own session only; one that is not taken waits for the next entry. */
    private void sendJournalHeads() {
        if (journalHeadPending.isEmpty()) {
            return;
        }
        final var it = journalHeadPending.entrySet().iterator();
        while (it.hasNext()) {
            it.next();
            final ClientSession session = cluster.getClientSession(it.getLongKey());
            if (session == null || session.isClosing()) {
                it.remove();
                continue;
            }
            final long[] answer = it.getValue();
            journalHeadEncoder.wrapAndApplyHeader(journalHeadBuffer, 0, journalHeadHeaderEncoder)
                    .checkTerm(answer[0])
                    .checkTimeUs(answer[1])
                    .journalHead(answer[2]);
            journalHeadHeaderEncoder.version(engine.versions().orderWire());
            if (session.offer(journalHeadBuffer, 0, journalHeadBuffer.capacity()) > 0) {
                it.remove();
                egressStalls.accepted(session.id());
                egressSessionMetrics.recordDelivered(session.id(), System.currentTimeMillis());
            }
        }
    }

    private boolean flushTimerScheduled = false;

    // Idle/trailing market-data flush + egress keep-warm cadence. Relaxed from 10ms
    // (100 Hz) to 250ms (4 Hz): every flush-timer reschedule is a replicated cluster
    // timer that enters the Raft log even when idle. This removes the timer's share of
    // idle churn (~2.8 KB/s of the old ~3.9 KB/s; measured idle growth 3.9 -> ~1.2 KB/s).
    // The remaining ~1.1 KB/s is a separate source (OMS still offers a logged
    // GatewayHeartbeat ~10/s — fixed separately in the OMS repo, mirroring loud-limits).
    // Active-trading latency is kept low by an unconditional opportunistic flush at the end of
    // onSessionMessage — egress is only legal from log-driven callbacks,
    // so a periodic timer is still required to cover idle markets, the trailing batch
    // after trading stops, and resnapshot delivery to a client on a quiet market.
    static final long MARKET_DATA_FLUSH_INTERVAL_MS = 250;

    // --- match#25 egress-wedge diagnostics (logging-only; NO behavior change) ---
    // These never touch replicated state, scheduling, or control flow — they only
    // emit System.out lines so we can pin the EXACT failing condition after repeated
    // switchovers (dead flush chain vs empty clientSessions vs queue overflow).
    private static final long EGRESS_DIAG_INTERVAL_MS = 5_000;   // leader-health heartbeat cadence
    private long lastEgressDiagMs = 0;
    private long lastEmptyFlushDiagMs = 0;
    private long flushTimerFireCount = 0;   // onFlushTimer fires observed while LEADER (chain-alive proxy)

    // Fixed, reserved correlationId for the single egress flush timer (match#25 fix). The flush
    // chain is the ONLY cluster timer in the system and it self-reschedules forever. Using a
    // CONSTANT id (recognized by value in onTimerEvent) instead of a monotonic counter means every
    // node recognizes this timer deterministically after recover/replay: a counter id desynced across
    // nodes, made a freshly-armed timer fire as "unknown" and silently killed the chain (the egress
    // wedge).
    //
    // The id is now PER LEADERSHIP TERM, base + term * 1e6
    // (TermTimerId, the core arithmetic). The consensus module counts every TimerEvent it consumes while no
    // timer with that id is pending and swallows that many later schedules of the id; a fixed id re-armed
    // by the leader only would therefore die on the first failover. A member can lead
    // only a later term, whose id no follower count has ever seen. Any id >= the base is the flush timer.
    static final long FLUSH_TIMER_BASE = 1_000_000_000_000L;

    // The leadership term of the last NewLeadershipTermEvent, live or replayed, in log order.
    private long leadershipTermId = -1;
    // The last armed flush id and its term (gauge), and the fires on this member.
    private volatile long lastArmedFlushTimerId = -1;
    private volatile long flushTimerTerm = -1;

    /** The id {@link #scheduleMarketDataFlush} arms in the current term. */
    long currentFlushTimerId() {
        return com.openexchange.cluster.TermTimerId.of(FLUSH_TIMER_BASE, leadershipTermId);
    }

    /** Test seam: the id of the last flush timer this service scheduled, -1 before any. */
    long lastArmedFlushTimerId() {
        return lastArmedFlushTimerId;
    }

    long flushTimerTerm() {
        return flushTimerTerm;
    }

    long flushTimerFireCount() {
        return flushTimerFireCount;
    }

    private void scheduleMarketDataFlush() {
        // Cluster time, not wall clock: the deadline is a replicated input of the timer.
        requireClusterTime("flush timer schedule");
        final long deadline = clusterTime.plus(cluster.time(), marketDataFlushInterval);
        final long id = currentFlushTimerId();
        // Schedule the flush timer DIRECTLY under its reserved id (no counter, no runnable map). Rescheduling the same
        // id replaces it: at most one pending flush timer per term, never a second chain.
        cluster.idleStrategy().reset();
        while (!cluster.scheduleTimer(id, deadline)) {
            cluster.idleStrategy().idle();
        }
        lastArmedFlushTimerId = id;
        flushTimerTerm = leadershipTermId;
    }

    @Override
    public void onNewLeadershipTermEvent(
            final long leadershipTermId,
            final long logPosition,
            final long timestamp,
            final long termBaseLogPosition,
            final int leaderMemberId,
            final int logSessionId,
            final java.util.concurrent.TimeUnit timeUnit,
            final int appVersion) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            bindClusterTime(timeUnit, "term " + leadershipTermId + " event");
            if (engine.onLeadershipTerm(logPosition, com.openexchange.cluster.MemberCompat.fromAppVersion(appVersion))) {
                applyOnNewLeadershipTermEvent(leadershipTermId, logTime(timestamp));
            } // else: a repeat of an event this member's state already holds
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    /**
     * Record the term and arm its flush id on EVERY member, live and on replay.
     * The leader's timer fires and its TimerEvent cancels the followers' pending copy; afterwards only the
     * leader re-arms. This replaces the inherited fixed-id copy a promoted member used to depend on, so a
     * new leader on an idle market keeps its flush, keep-warm and resnapshot without any ingress. The
     * service's role is set before the term's first entry is polled, so the role-change flag reset comes
     * first and this arm sets it.
     */
    private void applyOnNewLeadershipTermEvent(final long leadershipTermId, final long timestamp) {
        this.leadershipTermId = leadershipTermId;
        if (cluster != null) {
            scheduleMarketDataFlush();
            flushTimerScheduled = true;
            System.out.println("SERVICE: flush timer armed for leadership term " + leadershipTermId
                    + " (id=" + lastArmedFlushTimerId + ", role=" + cluster.role() + ")");
        }
    }

    private void onFlushTimer() {
        if (cluster != null && cluster.role() == Cluster.Role.LEADER) {
            aeronBroadcaster.flush();

            // The epoch hello, before the keep-warm (which a busy ME never sends).
            sendEpochHellos();
            sendJournalHeads();

            // Egress keep-warm: idle markets produce no market data, but the
            // gateway's stale-egress detection needs periodic egress traffic
            long now = System.currentTimeMillis();
            if (now - lastBroadcastEgressMs >= EGRESS_KEEP_WARM_INTERVAL_MS
                    && !clientSessions.getAllSessions().isEmpty()) {
                sendEgressKeepWarm();
                lastEgressSendMs = now;
                lastBroadcastEgressMs = now;
            }

            closeStalledSessions();

            // Periodic resnapshot (see PERIODIC_RESNAPSHOT_INTERVAL_MS): bounds how
            // long a consumer whose delta chain broke can stay stale. Egress-side
            // only (the generation counter never enters replicated state).
            if (now - lastPeriodicResnapshotMs >= PERIODIC_RESNAPSHOT_INTERVAL_MS
                    && !clientSessions.getAllSessions().isEmpty()) {
                aeronBroadcaster.requestResnapshot();
                lastPeriodicResnapshotMs = now;
            }

            // match#25 diag: leader-health heartbeat. The PRESENCE of this line confirms the
            // flush chain is alive on the leader; if these lines STOP while a node is leader, the
            // chain died (H1). sessions=0 with non-zero queues points at H2; climbing droppedOms/
            // droppedMkt is H3; climbing unknownTimers means a fired timer lost its runnable.
            flushTimerFireCount++;
            if (now - lastEgressDiagMs >= EGRESS_DIAG_INTERVAL_MS) {
                lastEgressDiagMs = now;
                System.out.println("EGRESS-DIAG leader-health: sessions=" + clientSessions.getAllSessions().size()
                        + " settlementSessions=" + clientSessions.getSettlementSessions().size()
                        + " omsQ=" + omsEgressQueue.size() + " mktQ=" + marketDataQueue.size()
                        + " droppedMkt=" + droppedMessages.get() + " droppedOms=" + droppedOmsEgress.get()
                        + " submitted=" + sbeDemuxer.createOrderCount()
                        + " terminal=" + eventPublisher.terminalStatusCount()
                        + " overflowRej=" + engine.getOverflowRejectCount()
                        + " invalidQtyRej=" + engine.getInvalidQuantityRejectCount()
                        + " unknownTimers=" + unknownTimerCount
                        + " flushFires=" + flushTimerFireCount
                        + " lastEgressAgeMs=" + (now - lastEgressSendMs)
                        + " flushTimerScheduled=" + flushTimerScheduled);
            }
            // Only the leader re-arms, always the CURRENT term's id (a reschedule,
            // never a second chain). A stale-term timer lands here once and moves the chain to
            // the current id. A follower schedules nothing: the leader's TimerEvents drive its copy.
            scheduleMarketDataFlush();
            flushTimerScheduled = true;
        }
        // match#33: publish plain-long metric writes to the scraper thread.
        nodeMetrics.publish();
    }

    /**
     * Ask the cluster to close every session that accepted no egress for {@link EgressStalls#CLOSE_AFTER_FIRES} fires.
     *
     * <p>Leader only, like the session timeout: a refused offer is seen on the leader alone (a follower's offer is
     * a no-op), and the consensus module of the leader answers the request by appending a SessionClose to the log.
     * Every member, this one included, drops the session when it applies that entry, at the same log position.
     * Nothing is changed here. A request the consensus module did not take is repeated at the next fire; one whose
     * entry was lost with the leadership ends with the term, and the new leader counts from zero.</p>
     */
    private void closeStalledSessions() {
        for (final ClientSession session : clientSessions.getAllSessions()) {
            if (session.isClosing() || !egressStalls.dueToClose(session.id())) {
                continue;
            }
            session.close();
            if (session.isClosing()) {
                egressStallCloses.incrementAndGet();
                System.err.println("CRITICAL: closing session " + session.id() + ": it accepted no egress for "
                        + EgressStalls.CLOSE_AFTER_FIRES + " flush timer fires (the session timeout); its client must"
                        + " reconnect");
            }
        }
        egressStalledSessions = egressStalls.stalledCount();
    }

    /**
     * Initialize LMAX Disruptor-based event publishing.
     * Market data is broadcast via Aeron egress to connected clients (gateway).
     * Gateway then relays to WebSocket clients.
     */
    private void initializeEventPublishing() {
        // Slice C: the market set comes from the replicated config. With no config recorded yet
        // (before the genesis) there is nothing to publish for: publishers come up in
        // onEnginesCreatedFromConfig the moment the logged EngineConfig is accepted.
        final com.match.application.engine.EngineConfigState recordedConfig = engine.getEngineConfig();
        if (recordedConfig != null) {
            initializeEventPublishingFromConfig(recordedConfig);
            return;
        }
        System.out.println("SERVICE: no EngineConfig recorded yet; egress publishers deferred until the"
                + " config arrives (order commands until then are refused, nothing changes)");
    }

    /**
     * Slice C: bring up per-market egress publishers for the CONFIG-created engine set, with the
     * market list (id + symbol) taken from the replicated config. Two callers, mutually exclusive by
     * the state machine: onStart after restoring a config-bearing snapshot, and
     * {@link #onEnginesCreatedFromConfig} when a fresh cluster accepts its logged EngineConfig.
     * Failure is the same fail-fast: an egress-less node loses orders silently, so it exits
     * before serving; the other nodes keep quorum.
     */
    private void initializeEventPublishingFromConfig(
            final com.match.application.engine.EngineConfigState config) {
        try {
            for (com.match.application.engine.EngineConfigState.MarketDef market : config.markets) {
                MarketPublisher publisher = new MarketPublisher(
                    market.marketId,
                    market.symbol,
                    subscriptionManager,
                    engine.versions()
                );
                publisher.setMatchingEngine(engine.getEngine(market.marketId));
                publisher.setBroadcaster(aeronBroadcaster);
                eventPublisher.initMarket(market.marketId, publisher);
                logger.info("Initialized publisher for {} (from EngineConfig)", market.symbol);
            }

            engine.setEventPublisher(eventPublisher);
            eventPublisher.start();

            logger.info("Event publishing initialized for {} markets from replicated EngineConfig",
                config.markets.length);
        } catch (Exception e) {
            // Fail-fast principle, config path: see the legacy catch above for the full reasoning.
            final String reason = e.getClass().getName() + ": " + e.getMessage();
            final String critical = "CRITICAL: event publishing failed to initialize from"
                    + " EngineConfig (" + reason + "); an egress-less node loses orders silently"
                    + " (OMS/core never see them). Exiting so this node never serves blind; the"
                    + " other nodes keep quorum.";
            logger.error(critical);
            System.err.println(critical);
            e.printStackTrace();
            failFast.run();
        }
    }

    /**
     * Slice C: state-machine callback — a FRESH cluster just accepted its logged EngineConfig and
     * created its engines from it. Runs on the service thread (live or replay). Publishers must
     * come up now: nothing else will start them in config mode.
     */
    private void onEnginesCreatedFromConfig(final com.match.application.engine.EngineConfigState config) {
        initializeEventPublishingFromConfig(config);
    }

    /**
     * Service thread: hand the recorded values to the /ready capability tokens (S4 R-B1). Runs after
     * every applied message and after a restore; allocates only when a value changed.
     */
    private void publishRecorded() {
        final com.openexchange.cluster.MemberCompat.Capabilities caps = capabilities;
        if (caps != null) {
            caps.publish(engineConfigStateMachine.recordedBehaviorVersion(),
                    engineConfigStateMachine.recordedMaxWireVersion(), engine.configured());
        }
    }

    /** The capability tokens /health and /ready carry; null before the node endpoint started. */
    com.openexchange.cluster.MemberCompat.Capabilities capabilities() {
        return capabilities;
    }

    /**
     * The state hash of a sealed image, for the metrics only: {@link SnapshotCodec#stateHash}, or
     * {@link com.match.infrastructure.metrics.NodeMetrics#UNKNOWN_HASH} when the bytes are not one sealed image.
     * Never throws: it runs inside the snapshot take and restore callbacks, where an exception fences the node,
     * and a metric must never take a node down. Package-private for tests.
     */
    static long telemetryStateHash(final org.agrona.DirectBuffer image, final int offset, final int length) {
        try {
            return SnapshotCodec.stateHash(image, offset, length);
        } catch (final IllegalArgumentException notAnImage) {
            System.err.println("WARN: snapshot state hash unknown, the series is omitted: " + notAnImage.getMessage());
            return com.match.infrastructure.metrics.NodeMetrics.UNKNOWN_HASH;
        }
    }

    /** The snapshot position and state hash this node reports; package-private for tests. */
    com.match.infrastructure.metrics.NodeMetrics.SnapshotState snapshotState() {
        return nodeMetrics.snapshotState();
    }

    /** The sessions the container restored before onStart; package-private for tests. */
    void registerRestoredSessions(final Cluster cluster) {
        final int[] restored = {0};
        cluster.forEachClientSession(session -> {
            requirePrincipal(session.encodedPrincipal(), "restored session", session.id(), cluster.logPosition());
            clientSessions.addSession(session);
            restored[0]++;
        });
        restoredSessionCount = restored[0];
        if (restored[0] > 0) {
            System.out.println("SERVICE: registered " + restored[0] + " restored client session(s) for egress");
        }
    }

    // Sessions registered from the container snapshot at the last onStart (tests). A restored
    // session gets no resnapshot request of its own; it receives the next periodic one (10 s) or one triggered by
    // another session open (the resnapshot on LEADER builds on this).
    private volatile int restoredSessionCount;

    int restoredSessionCount() {
        return restoredSessionCount;
    }

    /**
     * Read the snapshot image to END OF STREAM through the kit reader (an empty
     * first poll or a pause between chunks is not the end), then hand even a zero-byte payload to the codec,
     * which refuses it: an image without a snapshot is not an empty state. Every refusal (image closed before
     * end of stream, zero bytes, codec reject, the restore cross-check) fences the service, logs CRITICAL,
     * runs failFast and rethrows, as the core does. Package-private with a source seam for the loader tests.
     */
    long loadSnapshot(final com.openexchange.cluster.SnapshotImageReader.Source snapshotImage,
                      final org.agrona.concurrent.IdleStrategy idleStrategy) {
        System.out.println("[SNAPSHOT] loadSnapshot called, image position: " + snapshotImage.position());

        // The snapshot is offered as one OR MORE Aeron messages (chunked on the way out to
        // stay under maxMessageLength). FragmentAssembler reassembles each MESSAGE from its MTU
        // fragments; we then ACCUMULATE the reassembled messages, in arrival order, into one
        // contiguous payload and decode it ONCE. The snapshot is written by a single
        // ExclusivePublication → a single ordered image, so the concatenation is byte-identical to
        // SnapshotCodec.serialize's output. Decoding per-message (the old behaviour) silently
        // corrupted state the moment a snapshot spanned more than one chunk.
        final ExpandableArrayBuffer accum = new ExpandableArrayBuffer();
        final int[] accumLen = {0};
        final io.aeron.FragmentAssembler assembler = new io.aeron.FragmentAssembler(
            (buf, offset, length, header) -> {
                accum.putBytes(accumLen[0], buf, offset, length);
                accumLen[0] += length;
            }
        );

        boolean crossCheckFailedFast = false;
        try {
            final com.openexchange.cluster.SnapshotImageReader.Result read =
                    com.openexchange.cluster.SnapshotImageReader.readFully(snapshotImage, assembler, idleStrategy);
            System.out.println("[SNAPSHOT] Reassembled " + accumLen[0] + " byte(s) in " + read.polls()
                    + " poll(s), image position " + read.position());
            if (!processSnapshotPayload(accum, 0, accumLen[0])) {
                crossCheckFailedFast = true; // the state machine already ran failFast once
                throw new IllegalStateException("restore cross-check failed (see the CRITICAL lines above)");
            }
            // The image verified (the codec checked this CRC): its state hash is the one its writer stamped.
            return telemetryStateHash(accum, 0, accumLen[0]);
        } catch (final RuntimeException refused) {
            failApplicationCallback();
            System.err.println("CRITICAL: snapshot refused: " + refused.getMessage() + " (" + accumLen[0]
                    + " byte(s) reassembled); this node will not serve an unverified state");
            if (!crossCheckFailedFast) {
                failFast.run();
            }
            throw refused;
        }
    }

    /**
     * The onStart restore step: the bind of the cluster time unit the container read from the snapshot (a mismatch
     * halts here, R1.6), then {@link #loadSnapshot} (which refuses an image whose unit byte differs from the bound
     * unit, and restores every market's book version and book time from the image), then every configured market's
     * top of book is published past the dirty gate. Without the
     * republish a restored array engine publishes an empty top for every market without a command since the
     * restore, so its resnapshots send nothing for a quiet market. Egress only: no replicated state, no snapshot
     * bytes, no log entry. Not reached at genesis (no snapshot). Package-private for the restore tests.
     *
     * <p>A verified load stamps {@code snapshotPosition} and the image's state hash: the bytes some member wrote
     * at that position, so a restarted member keeps reporting the pair its peers report. The snapshot age is
     * not stamped; this member took no snapshot.</p>
     */
    void restoreSnapshot(final com.openexchange.cluster.SnapshotImageReader.Source snapshotImage,
                         final org.agrona.concurrent.IdleStrategy idleStrategy, final long snapshotPosition,
                         final java.util.concurrent.TimeUnit snapshotTimeUnit) {
        // The unit the container read from the snapshot: bound (or the member halts) before anything else runs.
        bindClusterTime(snapshotTimeUnit, "snapshot");
        final long stateHash = loadSnapshot(snapshotImage, idleStrategy);
        nodeMetrics.stampSnapshotState(snapshotPosition, stateHash);
        if (restoreRepublish) {
            final int markets = engine.republishRestoredBooks();
            System.out.println("[SNAPSHOT] republished the restored top of book of " + markets
                    + " market(s) with the book versions and times of the image at " + snapshotPosition);
        }
    }

    // Test seams, package-private, never written by main code: true in production.
    // RESTORE_REPUBLISH off = the restored-book republish is skipped.
    boolean restoreRepublish = true;
    // RESNAPSHOT_ON_LEADER off = no resnapshot request on a role change to LEADER.
    boolean resnapshotOnLeader = true;
    // RESNAPSHOT_BEFORE_IS_LEADER on = the withdrawn draft order (bump, then isLeader).
    boolean resnapshotBeforeIsLeader = false;
    // Runs between the isLeader write and the resnapshot request of a promotion (null in production), so a
    // test can interleave a publisher flush exactly there (generationBumpAfterIsLeaderNeverLosesTheSnapshot).
    Runnable roleChangeProbe;

    /**
     * Process a complete (reassembled) snapshot payload.
     * Separated from loadSnapshot for clarity — this expects the FULL snapshot
     * data, not individual fragments.
     */
    // Package-private for the restore tests (SnapshotIdentityBlockTest, EngineConfigCrossCheckTest).
    boolean processSnapshotPayload(final DirectBuffer buf, final int offset, final int length) {
        // The image's cluster time unit against the unit this member bound from the log, before anything is
        // decoded: an image of another unit is refused by name (Aeron's marker check covers Aeron's own snapshots,
        // not this image's bytes). The restore step binds the unit first.
        if (clusterTime == null) {
            throw new IllegalStateException("[SNAPSHOT] refused: no cluster time unit is bound before the restore");
        }
        final java.util.concurrent.TimeUnit imageUnit = SnapshotCodec.clusterTimeUnit(buf, offset, length);
        if (imageUnit != clusterTime.unit()) {
            throw new IllegalStateException("[SNAPSHOT] refused: the image's cluster time unit " + imageUnit
                    + " != bound " + clusterTime.unit() + " (" + clusterTimeSource + "); nothing was installed");
        }
        // Decode via the shared codec (same class that wrote the bytes in onTakeSnapshot).
        // The codec restores the engine's order books + order-id generator in place.
        final SnapshotCodec.Decoded decoded = SnapshotCodec.deserialize(buf, offset, length, engine);

        // The trade-id generator was restored into the engine in place by the codec.
        System.out.println("[SNAPSHOT] Restored OrderIdGenerator=" + decoded.orderIdGenerator
                + " TradeIdGenerator=" + decoded.tradeIdGenerator);

        // A config-bearing snapshot restored the recorded EngineConfig and rebuilt the engines from it,
        // identically to the original creation. The node-local check runs after every restore that
        // brought a recorded config: (a) supported behaviour, (b) wire ceiling within this jar; a
        // failure stops this node with exit 78 (a restart cannot fix the jar).
        if (decoded.engineConfigPresent) {
            System.out.println("[SNAPSHOT] Restored engineConfig: " + engine.getEngineConfig().describe()
                    + (decoded.identityPresent ? " identity=" + engine.meIdentity() : ""));
            if (!engineConfigStateMachine.checkAfterRestore()) {
                return false; // logged and failed fast by the state machine
            }
        }

        // A restore that dropped an order never serves. The codec already refuses such an image (R11) before it
        // installs anything, so this is a belt: a member that cannot hold the replicated books exits; it never
        // serves a different state. loadSnapshot turns the throw into the CRITICAL refusal, readiness 503 and
        // failFast. The one check that runs after the install is the node-local one above (checkAfterRestore): the
        // image is valid, this jar cannot run it.
        if (decoded.rejectedOrders > 0) {
            throw new IllegalStateException("[SNAPSHOT] " + decoded.rejectedOrders + " order(s) dropped during restore"
                    + " (geometry mismatch or no engineConfig block): state loss, refusing to serve");
        }

        System.out.println("[SNAPSHOT] Snapshot load complete. Consumed "
                + decoded.bytesConsumed + " bytes of " + length);
        publishRecorded();
        return true;
    }

    private void ensureApplicationHealthy() {
        if (applicationCallbackFailed) {
            throw new IllegalStateException("Application callback already failed; restart required");
        }
    }

    private void failApplicationCallback() {
        applicationCallbackFailed = true;
        // A named halt keeps its own reason: NodeReadiness keeps only the last one it was given.
        readiness.unavailable(namedHaltReason != null ? namedHaltReason : "application-callback-failed");
    }

    // The readiness reason of a named halt (cluster-time-unit) that the callback failure must not overwrite.
    private volatile String namedHaltReason;

    @Override
    public void onSessionOpen(final ClientSession session, final long timestamp) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnSessionOpen(session, timestamp);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnSessionOpen(final ClientSession session, final long timestamp) {
        requireClusterTime("session open");
        logTime(timestamp); // advances the engine's log time
        // A SessionOpen without a valid principal is history from before authentication (authentication is always on).
        requirePrincipal(session.encodedPrincipal(), "session open", session.id(),
                cluster == null ? -1L : cluster.logPosition());
        clientSessions.addSession(session);
        if (cluster != null && cluster.role() == Cluster.Role.LEADER) {
            epochHelloPending.add(session.id()); // Sent from the next leader flush
        }
        System.out.println("New client session connected: " + session.id()
                + " (total sessions=" + clientSessions.getAllSessions().size() + ")");   // match#25 diag: track session count

        // A new session (gateway/OMS) needs full book state — trigger resnapshot.
        // Session open is a logged cluster event, so this is deterministic across
        // replicas (unlike the previous heartbeat-driven detection).
        aeronBroadcaster.requestResnapshot();

        // Arm the market data flush timer chain. Same lazy pattern as
        // onSessionMessage: timers scheduled during replay are no-ops and the
        // flag is reset in onRoleChange, so live events must (re-)arm it.
        // Leader only; the term event already armed every member.
        if (!flushTimerScheduled && cluster != null && cluster.role() == Cluster.Role.LEADER) {
            scheduleMarketDataFlush();
            flushTimerScheduled = true;
            System.out.println("SERVICE: Market data flush timer scheduled (session open)");
        }
    }

    @Override
    public void onSessionClose(final ClientSession session, final long timestamp, final CloseReason closeReason) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnSessionClose(session, timestamp, closeReason);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnSessionClose(final ClientSession session, final long timestamp, final CloseReason closeReason) {
        requireClusterTime("session close");
        logTime(timestamp); // advances the engine's log time
        clientSessions.removeSession(session);
        epochHelloPending.remove(session.id());
        journalHeadPending.remove(session.id());
        // match#140: drop this session from per-session egress observability so a normally-closed
        // session can never freeze match_egress_session_last_offer_age_ms high (stale last-offer ms).
        egressSessionMetrics.removeSession(session.id());
        egressStalls.remove(session.id());
        System.out.println("Client session closed: " + session.id() + " reason=" + closeReason
                + " (total sessions=" + clientSessions.getAllSessions().size() + ")");   // match#25 diag: track session count
    }

    @Override
    public void onSessionMessage(
        final ClientSession session,
        final long timestamp,
        final DirectBuffer buffer,
        final int offset,
        final int length,
        final Header header) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnSessionMessage(session, timestamp, buffer, offset, length, header);
            publishRecorded();
        } catch (final PrincipalLessSessionException halted) {
            throw halted; // R0 already logged, fenced and ran failFast
        } catch (final ClusterTimeHalt halted) {
            failApplicationCallback(); // latched; the halt already logged and ran failFast
            throw halted;
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            System.err.println("FATAL command application failure: logPosition="
                    + engine.getCurrentLogPosition() + " type=" + failure.getClass().getName());
            // An apply fault may follow a financial/book mutation. Exit immediately through
            // the existing hookless stop seam; never wait for 200 identical errors or allow
            // another command/snapshot to certify partially applied state.
            failFast.run();
            throw failure; // Test hooks may return; production halt does not.
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnSessionMessage(
        final ClientSession session,
        final long timestamp,
        final DirectBuffer buffer,
        final int offset,
        final int length,
        final Header header) {

        requireClusterTime("session message");
        // Every use below takes the monotone log time, never the raw entry timestamp.
        final long logTime = logTime(timestamp);
        entryLogTime = logTime;

        // Book-version source for market data: the log position of this
        // message (deterministic across replicas, monotonic across leaders).
        engine.setCurrentLogPosition(header.position());

        // match#33: sampled latency (1-in-16) — two nanoTime calls only on
        // sampled messages; recording is plain-long writes on this thread.
        final boolean sampled = nodeMetrics.shouldSample();
        final long t0 = sampled ? System.nanoTime() : 0;
        // The class from the replicated principal Aeron hands with the session
        // (SessionOpen on every member, the container snapshot on a restored one), read in place with no
        // allocation. A null session (an id Aeron does not know) reads as class 0: R0 halts.
        final byte[] principal = session == null ? null : session.encodedPrincipal();
        final int classCode = com.openexchange.cluster.auth.ClusterPrincipal.classCodeOf(principal);
        if (classCode == 0) {
            requirePrincipal(principal, "ingress frame", session == null ? -1L : session.id(), header.position());
        }

        // Demuxer drops malformed wire input before application. Every escaping failure
        // is unexpected and must reach onSessionMessage's readiness/exit fence.
        sbeDemuxer.dispatch(classCode, session.id(), buffer, offset, length, logTime);
        if (sampled) {
            nodeMetrics.recordOrderLatency(System.nanoTime() - t0);
        }
        if (recordLogPosition) {
            nodeMetrics.recordLogPosition(header.position());
        }

        // Schedule the idle/keep-warm flush timer lazily (can't schedule from onStart —
        // cluster not ready).
        // cluster not ready). Leader only.
        if (!flushTimerScheduled && cluster != null && cluster.role() == Cluster.Role.LEADER) {
            scheduleMarketDataFlush();
            flushTimerScheduled = true;
            System.out.println("SERVICE: Market data flush timer scheduled (" + MARKET_DATA_FLUSH_INTERVAL_MS + "ms)");
            System.out.flush();
        }

        // Drain queued egress now that this message has been applied. Leader-only, pure egress
        // output, mutates no replicated state and adds no log entries.
        //
        // This used to be wall-clock gated to once per 10ms, which cost a uniform 0-10ms wait on
        // every client-visible order status (measured: 5.0ms at p50, and a p90 sitting exactly on
        // the gate's full period). The gate existed to bound flush overhead, and it no longer needs
        // to: MarketPublisher now assembles the OMS batches on its own Disruptor endOfBatch, so by
        // the time a batch reaches this queue it is already a batch. Draining it per message moves
        // bytes, it does not shrink batches.
        //
        // Draining unconditionally is also the correct shape for the constraint we are under:
        // ClientSession.offer is only legal from a log-driven callback, so this is the ONLY place a
        // leader can push egress at the rate work arrives.
        if (cluster != null && cluster.role() == Cluster.Role.LEADER) {
            aeronBroadcaster.flush();
            sendJournalHeads();
        }
    }

    /**
     * match#140: shared per-session skip accounting for a non-positive, non-backpressure egress
     * offer disposition (session went dark). Records the disposition counter + per-session tally in
     * {@link EgressSessionMetrics} and emits a rate-limited System.err line (first skip per session,
     * then every {@link EgressSessionMetrics#SKIP_LOG_INTERVAL}), mirroring the egressOfferGiveUps
     * log style so a live single-session blackout is greppable. Observability only.
     */
    private void recordEgressSkip(final long sessionId, final long result) {
        final long tally = egressSessionMetrics.recordSkip(sessionId, result);
        if (EgressSessionMetrics.shouldLog(tally)) {
            System.err.println("CRITICAL: egress session went dark — offer skipped (session=" + sessionId
                + ", disposition=" + EgressSessionMetrics.dispositionName(result)
                + ", sessionSkips=" + tally + ") — this session is receiving no egress; a single-session"
                + " blackout is in progress (match_last_egress_age_ms can still read healthy if other"
                + " sessions deliver — watch match_egress_session_last_offer_age_ms / _skips_total)");
        }
    }

    /**
     * One ClusterHeartbeat (the keep-warm encoding with the current meEpoch) to every session in
     * {@link #epochHelloPending}. On the first leader flush of a term (the term the flush timer was armed for, not
     * the role change) every present session is added first. A session leaves the set on a positive offer only.
     */
    private void sendEpochHellos() {
        if (epochHelloTerm != leadershipTermId) {
            epochHelloTerm = leadershipTermId;
            for (ClientSession session : clientSessions.getAllSessions()) {
                epochHelloPending.add(session.id());
            }
        }
        // A hello of meEpoch 0 tells a forwarder nothing (it ignores 0 and binds on the first non-zero epoch): while
        // the ME is unbound (config mode before its FRESH) every hello stays pending and goes out at the first
        // leader flush after the bind.
        if (epochHelloPending.isEmpty() || !engine.configured()) {
            return;
        }
        final int length = encodeKeepWarm(keepWarmBuffer, cluster.memberId(),
                org.agrona.concurrent.HighResolutionClock.epochMicros());
        final org.agrona.collections.LongHashSet.LongIterator it = epochHelloPending.iterator();
        while (it.hasNext()) {
            final long id = it.nextValue();
            final ClientSession session = cluster.getClientSession(id);
            if (session == null) {
                it.remove();
                continue;
            }
            if (session.isClosing()) {
                continue;
            }
            final long result = session.offer(keepWarmBuffer, 0, length);
            if (result > 0) {
                it.remove();
                epochHelloSentCount++;
                egressStalls.accepted(session.id());
                egressSessionMetrics.recordDelivered(session.id(), System.currentTimeMillis());
            }
        }
    }

    /** Test seam: hellos sent on this node, and sessions still waiting for one. */
    long epochHelloSentCount() {
        return epochHelloSentCount;
    }

    int epochHelloPendingCount() {
        return epochHelloPending.size();
    }

    /**
     * Send a ClusterHeartbeat keep-warm to all sessions. Called from the flush
     * timer when no egress has been sent for EGRESS_KEEP_WARM_INTERVAL_MS.
     * Egress-only side effect — does not touch replicated state.
     */
    private void sendEgressKeepWarm() {
        final int length = encodeKeepWarm(keepWarmBuffer, cluster.memberId(),
                org.agrona.concurrent.HighResolutionClock.epochMicros());

        for (ClientSession session : clientSessions.getAllSessions()) {
            // Best-effort send - don't block or retry. Behavior UNCHANGED; match#140 only observes
            // the result: a positive offer refreshes the session's last-offer age, and a dark
            // disposition (NOT_CONNECTED/CLOSED/MAX_POSITION_EXCEEDED) is fed through the same skip
            // accounting so a session that only ever sees failed heartbeats is still visible.
            // Transient BACK_PRESSURED/ADMIN_ACTION on a best-effort heartbeat is neither (matches
            // drainQueue's classification: those are the retry branch there, not a dark skip).
            if (session.isClosing()) {
                continue;
            }
            final long result = session.offer(keepWarmBuffer, 0, length);
            if (result > 0) {
                egressSessionMetrics.recordDelivered(session.id(), System.currentTimeMillis());
                egressStalls.accepted(session.id());
                continue;
            }
            egressStalls.refused(session.id());
            if (result != Publication.BACK_PRESSURED && result != Publication.ADMIN_ACTION) {
                recordEgressSkip(session.id(), result);
            }
        }
    }

    /**
     * Encode the ClusterHeartbeat keep-warm into {@code dst} and return its length. Package-private
     * for MeEpochIdentityTest. {@code meEpoch} (v12) is the recorded epoch from the engine's bound
     * identity, 0 while unbound. {@code nowUs} is the wall clock in epoch microseconds ({@code sentAtUs}).
     */
    int encodeKeepWarm(final org.agrona.MutableDirectBuffer dst, final int memberId, final long nowUs) {
        keepWarmEncoder.wrapAndApplyHeader(dst, 0, keepWarmHeaderEncoder);
        keepWarmHeaderEncoder.version(engine.versions().orderWire());
        keepWarmEncoder
            // v8: nodeId is uint8 on the wire (member ids are 0-2); SBE's Java codec
            // takes uint8 as short.
            .nodeId((short) memberId)
            .sentAtUs(nowUs)
            .meEpoch(engine.meIdentity().meEpoch());
        return MessageHeaderEncoder.ENCODED_LENGTH + keepWarmEncoder.encodedLength();
    }

    @Override
    public void onTimerEvent(final long correlationId, final long timestamp) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnTimerEvent(correlationId, timestamp);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnTimerEvent(final long correlationId, final long timestamp) {
        requireClusterTime("timer event");
        logTime(timestamp); // advances the engine's log time
        // Timer entries grow the log too: keep the live position gauge on the log, not only on commands.
        if (recordLogPosition && cluster != null) {
            nodeMetrics.recordLogPosition(cluster.logPosition());
        }
        // match#25 fix: the egress flush timer is recognized by its FIXED reserved id, so onFlushTimer fires
        // deterministically on EVERY node after any recover/replay and the chain cannot silently die.
        // Every id at or above the base is the flush timer, whatever its term.
        if (com.openexchange.cluster.TermTimerId.isKind(correlationId, FLUSH_TIMER_BASE)) {
            onFlushTimer();
            return;
        }
        // No other timer is ever scheduled: a stray id is counted and logged, nothing runs.
        final long n = ++unknownTimerCount;
        if (n == 1 || n % 100_000 == 0) {
            System.out.printf("Timer fired for unknown correlation id %d (total unknown: %d)%n", correlationId, n);
        }
    }

    @Override
    public void onTakeSnapshot(final ExclusivePublication snapshotPublication) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnTakeSnapshot(snapshotPublication);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    /**
     * The snapshot image of the engine, written at offset 0 of {@code buffer}; returns its length. The image records
     * the unit its times are in: the one bound from the log (a snapshot follows the term event that binds it).
     * Package-private for SnapshotUnitByteTest.
     */
    int encodeSnapshot(final org.agrona.MutableDirectBuffer buffer) {
        requireClusterTime("snapshot");
        return SnapshotCodec.serialize(engine, clusterTime.unit(), buffer);
    }

    private void applyOnTakeSnapshot(final ExclusivePublication snapshotPublication) {
        System.out.println("[SNAPSHOT] onTakeSnapshot called");

        // Serialize engine state via the shared codec. SnapshotCodec is the single source of
        // truth for the snapshot byte layout — the same class decodes it on recovery, so encode
        // and decode can never drift. Byte format is identical to the historical inline encoder.
        final ExpandableArrayBuffer buffer = new ExpandableArrayBuffer();
        final long orderId = engine.getOrderIdGenerator();
        final long tradeId = engine.getTradeIdGenerator();
        final long snapshotStartNs = System.nanoTime();
        final int pos = encodeSnapshot(buffer);
        final long serializedNs = System.nanoTime();

        System.out.println("[SNAPSHOT] OrderIdGenerator=" + orderId
                + " TradeIdGenerator=" + tradeId
                + " markets=" + engine.getEngines().size()
                + " clusterTimeUnit=" + clusterTime.unit()
                + " totalBytes=" + pos);

        // CHUNK the snapshot. A single offer() throws IllegalArgumentException the moment
        // the payload exceeds the publication's maxMessageLength (snapshot term / 8) — and the old
        // retry loop only caught NEGATIVE-return back-pressure, never the size-exceeded throw, so a
        // snapshot larger than maxMessageLength failed PERMANENTLY (log never pruned, tmpfs fills).
        // Splitting into maxMessageLength-sized messages keeps every offer legal; a payload that
        // already fits is sent as one message (byte-identical to the historical single-offer path).
        // The bounded 30s retry — a wedged publication used to spin forever — is preserved across
        // ALL chunks as one overall deadline. Byte format is unchanged; the receiver reassembles.
        final long startMs = System.currentTimeMillis();
        final int chunks = offerSnapshotChunked(snapshotPublication, buffer, pos, cluster.idleStrategy());
        System.out.println("[SNAPSHOT] Publication complete: " + pos + " byte(s) in " + chunks
                + " chunk(s) (maxMessageLength=" + snapshotPublication.maxMessageLength() + ") in "
                + (System.currentTimeMillis() - startMs) + "ms");

        // Block until the Aeron Archive has read all the bytes we offered into its on-disk
        // recording file. Without this, onTakeSnapshot returns while the recording is still in
        // flight; if the node is killed before Archive flushes the catalog stopPosition, the
        // recording is pruned on restart and recovery fails with `unknown recording id`.
        final long offeredNs = System.nanoTime();
        awaitSnapshotRecorded(snapshotPublication);
        final long recordedNs = System.nanoTime();
        nodeMetrics.stampSnapshot(System.currentTimeMillis()); // match#33: wall-clock stamp, metrics only
        // How long the service thread stood in each part of this snapshot (metrics only).
        nodeMetrics.stampSnapshotTimings(serializedNs - snapshotStartNs, offeredNs - serializedNs,
                recordedNs - offeredNs);
        // Position and hash of what was just recorded, as one value: a pure function of the replicated state at
        // this log position (the payload CRC32C serialize already computed), equal on every healthy member.
        nodeMetrics.stampSnapshotState(cluster.logPosition(), telemetryStateHash(buffer, 0, pos));
        // The baseline for the next snapshot, on EVERY member and whoever asked
        // for this one — a snapshot taken by ClusterTool has to reset the rhythm
        // exactly like one this node requested.
        snapshotCadence.snapshotTaken(cluster.logPosition(), System.nanoTime());
    }

    /**
     * Offer a serialized snapshot payload as one or more Aeron messages, each no larger than the
     * publication's {@code maxMessageLength} (the snapshot channel's term length / 8). Extracted
     * from {@link #onTakeSnapshot} so the multi-chunk transport path is unit-testable against a real
     * Aeron publication (see {@code SnapshotChunkingTransportTest}).
     *
     * <p>When {@code pos <= maxMessageLength} exactly one message is offered — byte-identical to the
     * historical single-offer snapshot, so no regression for the common case. The bounded 30s retry
     * is shared across every chunk (one overall deadline) so a wedged publication fails loudly
     * instead of spinning forever. Chunk COUNT is a purely local I/O detail — each node splits with
     * its own {@code maxMessageLength} and the receiver reassembles by raw byte concatenation, so
     * there is deliberately no cross-node framing or alignment.</p>
     *
     * @return the number of chunks (messages) offered.
     */
    static int offerSnapshotChunked(final ExclusivePublication snapshotPublication,
                                    final DirectBuffer buffer, final int pos,
                                    final org.agrona.concurrent.IdleStrategy idleStrategy) {
        final int maxLen = snapshotPublication.maxMessageLength();
        int sent = 0;
        int chunks = 0;
        long attempts = 0;
        final long deadlineMs = System.currentTimeMillis() + 30_000;
        while (sent < pos) {
            final int chunk = Math.min(maxLen, pos - sent);
            long result;
            while ((result = snapshotPublication.offer(buffer, sent, chunk)) < 0) {
                attempts++;
                if (System.currentTimeMillis() > deadlineMs) {
                    throw new IllegalStateException("Snapshot offer stuck after 30s: lastResult=" + result
                            + ", attempts=" + attempts + ", sent=" + sent + "/" + pos + " bytes");
                }
                idleStrategy.idle();
            }
            sent += chunk;
            chunks++;
        }
        return chunks;
    }

    /**
     * Wait for the Archive's recording subscription to ingest the snapshot we just published.
     * Blocks until {@code recordingPosition >= snapshotPublication.position()} or 10s elapses.
     */
    private void awaitSnapshotRecorded(final ExclusivePublication snapshotPublication) {
        final long writtenPosition = snapshotPublication.position();
        if (writtenPosition <= 0) {
            return;
        }

        if (snapshotArchive == null) {
            // Clone so we don't share lock state with the cluster's own archive client.
            snapshotArchive = AeronArchive.connect(cluster.context().archiveContext().clone());
        }

        final String channel = snapshotPublication.channel();
        final int streamId = snapshotPublication.streamId();
        final int sessionId = snapshotPublication.sessionId();
        final long startMs = System.currentTimeMillis();
        final long deadlineMs = startMs + 10_000;

        // 1) Wait for the Archive to register the recording for this publication's session.
        long recordingId;
        while ((recordingId = snapshotArchive.findLastMatchingRecording(0L, channel, streamId, sessionId))
                == Aeron.NULL_VALUE) {
            if (System.currentTimeMillis() > deadlineMs) {
                throw new IllegalStateException("Snapshot recording not registered within 10s "
                        + "(channel=" + channel + " stream=" + streamId + " session=" + sessionId + ")");
            }
            cluster.idleStrategy().idle();
        }

        // 2) Wait for the Archive to ingest every byte we offered.
        long observedPosition;
        while ((observedPosition = snapshotArchive.getRecordingPosition(recordingId)) < writtenPosition) {
            if (System.currentTimeMillis() > deadlineMs) {
                throw new IllegalStateException("Archive ingestion stalled: recordingId=" + recordingId
                        + " written=" + writtenPosition + " recorded=" + observedPosition);
            }
            cluster.idleStrategy().idle();
        }

        System.out.println("[SNAPSHOT] Archive ingested recordingId=" + recordingId
                + " position=" + observedPosition + " in "
                + (System.currentTimeMillis() - startMs) + "ms");
    }

    @Override
    public void onRoleChange(final Role newRole) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            applyOnRoleChange(newRole);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnRoleChange(final Role newRole) {
        // match#25 diag: snapshot egress state at EVERY role transition (flushTimerScheduled read
        // pre-reset). Lets us see, per switchover, whether sessions/queues/timer-state degrade.
        System.out.println("SERVICE onRoleChange: " + newRole
                + " [EGRESS-DIAG sessions=" + clientSessions.getAllSessions().size()
                + " flushTimerScheduled(pre-reset)=" + flushTimerScheduled
                + " omsQ=" + omsEgressQueue.size() + " mktQ=" + marketDataQueue.size()
                + " droppedMkt=" + droppedMessages.get() + " droppedOms=" + droppedOmsEgress.get()
                + " submitted=" + sbeDemuxer.createOrderCount()
                + " terminal=" + eventPublisher.terminalStatusCount()
                + " overflowRej=" + engine.getOverflowRejectCount()
                + " invalidQtyRej=" + engine.getInvalidQuantityRejectCount()
                + " unknownTimers=" + unknownTimerCount
                + " flushFires=" + flushTimerFireCount + "]");
        System.out.flush();
        nodeMetrics.setRole(newRole.code());
        final boolean promoted = newRole == Cluster.Role.LEADER;
        if (promoted && resnapshotOnLeader && resnapshotBeforeIsLeader) {
            aeronBroadcaster.requestResnapshot(); // test seam only: the withdrawn order
            runRoleChangeProbe();
        }
        isLeader = promoted;
        // A new leader resnapshots every market at once. Its publishers' chains
        // are their own (a follower encodes and advances while broadcast() discards), and the periodic
        // bump would wait up to 10 s on a node that led recently (lastPeriodicResnapshotMs is node-local).
        // The request comes AFTER the volatile isLeader write: a publisher flush that sees the
        // new generation also sees isLeader == true, so the snapshot it encodes is enqueued, never discarded.
        // Node-local egress state only: the generation is not in the snapshot or the log.
        if (promoted && resnapshotOnLeader && !resnapshotBeforeIsLeader) {
            runRoleChangeProbe();
            aeronBroadcaster.requestResnapshot();
        }
        // A live role is also the signal that recovery is behind us; CANDIDATE
        // withdraws readiness, which is exactly when a rolling restart must wait.
        readiness.roleChanged(newRole);
        // A member that is no longer leader drops any snapshot request it was
        // waiting on: the consensus module reads that toggle only while leading,
        // so a request left in flight would block this node's cadence forever.
        snapshotCadence.roleChanged(isLeader);
        // Reset the flush-chain flag on every role change. The role is set before the
        // new term's first entry is polled, so the NewLeadershipTermEvent that follows arms the term's
        // id on every member and sets the flag again; the leader-only lazy arm in onSessionOpen/
        // onSessionMessage is a reschedule of that same id, never a second chain.
        if (newRole != Cluster.Role.LEADER) {
            epochHelloPending.clear(); // Only the leader sends hellos
            journalHeadPending.clear(); // ... and answers
        }
        flushTimerScheduled = false;
        egressStalls.clear();
        egressStalledSessions = 0;
    }

    private void runRoleChangeProbe() {
        final Runnable probe = roleChangeProbe;
        if (probe != null) {
            probe.run();
        }
    }

    @Override
    public int doBackgroundWork(final long nowNs) {
        publishGenesisId();
        if (applicationCallbackDepth != 0 || applicationCallbackFailed) {
            readiness.tick();
            if (applicationCallbackFailed) { readiness.unavailable("application-callback-failed"); }
            return 0; // Never publish a partially applied event as completed.
        }
        // Called every duty cycle on every member, busy or idle. This is the
        // only signal that separates "quiet market" from "agent thread wedged",
        // and the wedged case is the one that used to report itself healthy for
        // hours. No work is done here beyond stamping the clock.
        if (consensusReadiness == null) {
            readiness.tick();
            readiness.roleChanged(cluster.role());
            readiness.unavailable("consensus-not-configured");
        } else {
            consensusReadiness.poll(cluster, nowNs);
        }
        // ...and deciding, at most once a second and only on the leader, whether
        // the cluster is due a snapshot. Everything past that gate is a long
        // compare; nothing is allocated and nothing blocks.
        return snapshotCadence.tick(nowNs, isLeader, cluster.logPosition());
    }

    @Override
    public void onTerminate(final Cluster cluster) {
        applicationCallbackDepth++;
        try {
            applyOnTerminate(cluster);
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    private void applyOnTerminate(final Cluster cluster) {
        readiness.stopping();
        if (consensusReadiness != null) { consensusReadiness.close(); }
        final com.openexchange.cluster.StallMetrics stall = stallMetrics;
        if (stall != null) {
            stallMetrics = null;
            stall.close();
        }
        if (logPruner != null) {
            logPruner.stop();
        }
        final com.openexchange.cluster.journal.JournalRetentionAgent retention = journalRetention;
        if (retention != null) {
            retention.stop();
        }
        final ConfigStatusWriter statusWriter = configStatusWriter;
        if (statusWriter != null) {
            configStatusWriter = null;
            statusWriter.close();
        }
        if (nodeEndpoint != null) {
            nodeEndpoint.stop();
        }
        if (metricsServer != null) {
            metricsServer.stop();
        }
        if (snapshotArchive != null) {
            CloseHelper.quietClose(snapshotArchive);
            snapshotArchive = null;
        }
        eventPublisher.shutdown();
        engine.close();
    }
}

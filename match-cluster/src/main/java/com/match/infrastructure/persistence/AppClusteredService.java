// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.LongWork;
import com.openexchange.cluster.auth.PrincipalGate;
import com.openexchange.cluster.auth.PrincipalLessSessionException;
import com.openexchange.cluster.shadow.ImageTime;

import com.match.application.engine.Engine;
import com.match.application.publisher.MatchEventPublisher;
import com.match.infrastructure.marketdata.MarketDataStreams;
import com.match.infrastructure.marketdata.MarketPublisher;
import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.status.RecordingPos;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.cluster.service.ClusteredService;
import io.aeron.cluster.service.Cluster.Role;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.logbuffer.Header;
// FragmentHandler replaced with FragmentAssembler for proper multi-fragment reassembly
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersReader;
import org.agrona.collections.Int2ObjectHashMap;
import com.match.infrastructure.Logger;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.ClusterHeartbeatEncoder;

import static com.match.infrastructure.InfrastructureConstants.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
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

    /** The snapshot mode of the process settings. */
    public AppClusteredService() {
        this(com.openexchange.cluster.member.SnapshotModeSettings.fromEnv());
    }

    /** @param snapshotMode the checked settings of the snapshot mode ({@link MatchBootGuard}) */
    AppClusteredService(final com.openexchange.cluster.member.SnapshotModeSettings snapshotMode) {
        this.shadow = new MatchShadowMode(snapshotMode, new ShadowMember(), applier,
                new MatchRestorableEngine(applier, engine, memberCompat), () -> settlementJournalArchive);
    }

    // Full snapshots, or stubs beside images the followers write.
    private final MatchShadowMode shadow;
    // A restore replays a part of the log: the engine moves, and nothing around it does. Service thread only.
    private boolean replayingToState;

    /** What the snapshot mode asks of this service. */
    private final class ShadowMember implements MatchShadowMode.Member {
        @Override
        public com.openexchange.cluster.NodeReadiness readiness() {
            return readiness;
        }

        @Override
        public com.openexchange.cluster.ConsensusReadiness consensusReadiness() {
            return consensusReadiness;
        }

        @Override
        public boolean isLeader() {
            return isLeader;
        }

        @Override
        public long leadershipTermId() {
            return leadershipTermId;
        }

        @Override
        public void leadershipTermId(final long term) {
            leadershipTermId = term;
        }

        @Override
        public long publishedGenesisId() {
            return publishedGenesisId;
        }

        @Override
        public void halt(final String text) {
            failApplicationCallback();
            System.err.println(text);
            failFast.run();
        }

        @Override
        public void bindClusterTime(final java.util.concurrent.TimeUnit reported, final String source) {
            AppClusteredService.this.bindClusterTime(reported, source);
        }
    }

    MatchShadowMode shadow() {
        return shadow;
    }

    private final ClientSessions clientSessions = new ClientSessions();
    // Fired timers other than the flush timer. Nothing else is ever scheduled, so each one is a stray.
    private long unknownTimerCount;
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
    private final long startedAtMs = System.currentTimeMillis();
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
        lineWindow = bound.millis(LineBudget.WINDOW_MS);
        sbeDemuxer.rejectLineWindow(lineWindow);
        engine.countLimitsFrom(bound.unit().convert(startedAtMs, java.util.concurrent.TimeUnit.MILLISECONDS));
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
                    (egressSeq, journalSeq, recorded, decision) -> {
                        if (!replayingToState) {
                            this.eventPublisher.publishEngineConfig(egressSeq, journalSeq, recorded, decision);
                        }
                    },
                    new com.match.application.engine.EngineConfigStateMachine.MarketAddedOutput() {
                        @Override
                        public void startPublisher(final com.match.application.engine.EngineConfigState.MarketDef market,
                                final com.match.application.engine.PreparedMarket prepared) {
                            startPublisherOfAddedMarket(market, prepared);
                        }

                        @Override
                        public void journalMarketAdded(final long egressSeq, final long journalSeq,
                                final long configVersion,
                                final com.match.application.engine.EngineConfigState.MarketDef market) {
                            if (!replayingToState) {
                                eventPublisher.publishMarketAdded(egressSeq, journalSeq, configVersion, market);
                            }
                        }
                    });

    // What one log entry does to the engine, for the live callbacks below and for a restore that replays the log.
    private final MatchLogApplier applier = new MatchLogApplier(engine, sbeDemuxer, engineConfigStateMachine,
            new MatchLogApplier.Host() {
                @Override
                public java.util.concurrent.TimeUnit clusterTimeUnit() {
                    return clusterTime == null ? null : clusterTime.unit();
                }

                @Override
                public String clusterTimeSource() {
                    return clusterTimeSource;
                }
            });

    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();

    // Egress keep-warm: a ClusterHeartbeat to every session this often, so stale-egress detection at the clients
    // stays healthy. No other frame goes to every session. Session liveness is handled by Aeron's
    // protocol-level keep-alive (never enters the Raft log) — NOT by this.
    private static final long EGRESS_KEEP_WARM_INTERVAL_MS = 1_000;

    // The epoch hello: a client binds the meEpoch before it does anything else, so a new session does not wait for
    // the next keep-warm. Every session opened on the leader, and every session present when the flush
    // timer first fires as leader in a new term, gets one ClusterHeartbeat (the keep-warm encoding, current
    // meEpoch) from the leader's flush branch; a session leaves the set only on a positive offer (kept on
    // NOT_CONNECTED or BACK_PRESSURED) or when it closes. Node-local egress only: no replicated state, no new
    // timer, no journal, nothing in the snapshot.
    private final org.agrona.collections.LongHashSet epochHelloPending = new org.agrona.collections.LongHashSet();
    private long epochHelloTerm = Long.MIN_VALUE; // the term whose first leader flush filled the set
    private long epochHelloSentCount = 0;
    // The last keep-warm to every session.
    private long lastKeepWarmMs = 0;
    private final MessageHeaderEncoder keepWarmHeaderEncoder = new MessageHeaderEncoder();
    private final ClusterHeartbeatEncoder keepWarmEncoder = new ClusterHeartbeatEncoder();
    private final UnsafeBuffer keepWarmBuffer = new UnsafeBuffer(
            new byte[MessageHeaderEncoder.ENCODED_LENGTH + ClusterHeartbeatEncoder.BLOCK_LENGTH]);

    // Event publishing infrastructure
    private final MatchEventPublisher eventPublisher = new MatchEventPublisher();

    // Market data: a stream of its own for every entitled session, opened by a thread of its own and written by the
    // market publishers. This thread only says who leads and which sessions are open. Node-local: no replicated
    // state, no log entry, no journal record, nothing in the snapshot.
    private final MarketDataStreams marketData = new MarketDataStreams();
    private final com.match.infrastructure.marketdata.MarketDataPublisher marketDataPublisher =
            new com.match.infrastructure.marketdata.MarketDataPublisher(marketData,
                    com.match.infrastructure.TransportConfig.idleMode());

    /** Service thread: the leadership in force, or null. A new object only when the term or the epoch changed. */
    private void publishMarketDataLead() {
        final MarketDataStreams.Lead before = marketData.lead();
        if (!isLeader || leadershipTermId != roleTerm) {
            if (before != null) {
                marketData.lead(null);
            }
            return;
        }
        final long meEpoch = engine.meIdentity().meEpoch();
        if (before == null || before.leadershipTermId() != leadershipTermId || before.meEpoch() != meEpoch) {
            marketData.lead(new MarketDataStreams.Lead(leadershipTermId, meEpoch));
        }
    }

    private void publishMarketDataSessions() {
        marketData.sessions(clientSessions.getMarketDataSessions().stream()
                .map(session -> new MarketDataStreams.Session(session.id(), session.responseChannel()))
                .toArray(MarketDataStreams.Session[]::new));
    }

    /** Test seam: the market data streams of this member. */
    MarketDataStreams marketDataStreams() {
        return marketData;
    }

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
    // why the log pruner did not start; null while it did or was not asked to
    private volatile String logPrunerStartFailure;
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

    /** Wired by {@code ClusterConfig.create}: what the snapshot mode opens a peer's archive with. */
    void peerArchives(final MatchShadowMode.PeerArchives archives) {
        shadow.peerArchives(archives);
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

    // The role, for any thread. Written with nodeMetrics.setRole() (onStart, onRoleChange).
    private volatile boolean isLeader = false;
    // The term this member leads: set by the term's own event, which follows the role change, so a role is never
    // paired with an older term. MIN_VALUE while it does not lead.
    private long roleTerm = Long.MIN_VALUE;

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
    /** The digest of this member's state at its next snapshot, on request; null: no node endpoint. */
    private com.openexchange.cluster.member.StateCheck stateCheck;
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
        shadow.consensusContext(context);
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

    /** How long a snapshot waits for its recording. See awaitSnapshotRecorded() for the full reasoning. */
    private static final long SNAPSHOT_RECORD_TIMEOUT_MS = 10_000;

    /** The id of the member's own archive, known once it is launched; {@code NULL_VALUE}: the session id decides. */
    private java.util.function.LongSupplier memberArchiveId = () -> Aeron.NULL_VALUE;

    // The skipped offers of each session, for the rate-limited log line.
    private final EgressSessionMetrics egressSessionMetrics = new EgressSessionMetrics();
    // A client that connects in a loop, or reads no egress in a loop of sessions, writes a bounded number of lines.
    private final LineBudget sessionLines = new LineBudget();
    private final LineBudget egressLines = new LineBudget();
    private long lineWindow; // LineBudget.WINDOW_MS in the unit of the cluster time, set when that is bound

    // How long a session that refuses its egress stays open.
    private final EgressStalls egressStalls = new EgressStalls();
    // Sessions this leader asked the cluster to close because they accepted no egress for the bound.
    private final AtomicLong egressStallCloses = new AtomicLong(0);

    long egressStallCloseTotal() { return egressStallCloses.get(); }

    @Override
    public void onStart(final Cluster cluster, final Image snapshotImage) {
        ensureApplicationHealthy();
        applicationCallbackDepth++;
        try {
            LongWork.serving(this::serveClient, () -> applyOnStart(cluster, snapshotImage));
        } catch (RuntimeException | Error failure) {
            failApplicationCallback();
            throw failure;
        } finally {
            applicationCallbackDepth--;
        }
    }

    /** This service's Aeron client has no thread of its own: a long image serves it on the way ({@link LongWork}). */
    private void serveClient() {
        final org.agrona.concurrent.AgentInvoker invoker = cluster.aeron().conductorAgentInvoker();
        if (invoker != null) {
            invoker.invoke();
        }
    }

    private void applyOnStart(final Cluster cluster, final Image snapshotImage) {
        this.cluster = cluster;
        if (consensusReadiness != null) { consensusReadiness.start(cluster.aeron()); }

        System.out.println("SERVICE onStart: role=" + cluster.role() + ", memberId=" + cluster.memberId());
        System.out.flush();

        // Load snapshot if available. cluster.logPosition() is the snapshot's position here (see
        // startDurability).
        if (snapshotImage != null) {
            // The container read the unit from the snapshot before onStart and the restore step binds it; without
            // a snapshot the first term event, which precedes every session message and timer, binds it.
            restoreSnapshot(com.openexchange.cluster.SnapshotImageReader.of(snapshotImage), cluster.idleStrategy(),
                    cluster.logPosition(), cluster.timeUnit());
        }
        restoredState(shadow.restoredAhead());
        shadow.started(snapshotImage != null);

        // The journal's writer opens its recording only now: its name says the number of its first record.
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        if (journal != null) {
            journal.startsAt(Math.max(1, engine.meIdentity().nextJournalSeq()), engine.meIdentity().meEpoch());
        }

        // The container restored the sessions open at the snapshot before onStart,
        // and they never see onSessionOpen. Register them for egress, or a leader restored from a snapshot
        // taken after a client's SessionOpen sends that client nothing (keep-warm included) until it
        // reconnects. Egress only, no replicated state. The R0 halt applies to each restored principal.
        registerRestoredSessions(cluster);
        marketData.start(cluster.context().aeronDirectoryName(),
                MarketDataStreams.reserveBytes(settlementJournal != null));
        marketDataPublisher.start();

        // Initialize event publishing for all markets
        initializeEventPublishing();

        // P1.2 (match#31): OMS-requested open-order membership snapshot

        sbeDemuxer.setJournalHeadRequestHandler(this::onJournalHeadRequest);

        // Slice C: EngineConfig commands route to the decision table. Order commands before the
        // genesis are refused by the demuxer (counted, nothing changes).
        sbeDemuxer.setEngineConfigHandler(this::applyEngineConfig);
        sbeDemuxer.setAddMarketHandler(this::applyAddMarket);
        sbeDemuxer.setPrepareMarketHandler(engineConfigStateMachine::onPrepareMarket);
        engineConfigStateMachine.setPreparer(marketPreparer);
        nodeMetrics.preparation(marketPreparer::state);
        marketPreparer.start();

        nodeMetrics.engineConfig(engine.getEngineConfig(), engine.ledgerV2()); // a restored config, before the endpoint answers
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
                        clusterId,
                        readiness::ready), cluster, () -> isLeader)
                        // The off-box bound: one more minimum on top of the retention floor (RETENTION_OFFBOX,
                        // required; off: no bound). Under required it needs a recorded genesis id (a config).
                        .offBoxWatermark(offBoxWatermark(cluster.context().clusterDir(), clusterId));
                shadow.wire(logPruner, cluster, settlementJournal == null
                        ? com.openexchange.cluster.journal.WriterRecording.withoutWriter()
                        : settlementJournal.writerRecording());
                logPruner.start();
            } else {
                logPrunerStartFailure = com.openexchange.cluster.SnapshotLogPruner.DISABLED;
                System.out.println("[PRUNE] disabled by SNAPSHOT_PRUNE_ENABLED=false — "
                        + "this node's cluster log will grow until something else purges it");
            }
        } catch (final Exception e) {
            if (shadow.enabled() || shadow.restoredFromStub()) {
                // A snapshot of this member is a stub: without the floor nothing knows which log it still needs.
                logPrunerStartFailure = "did not start: " + e;
                failApplicationCallback();
                System.err.println("CRITICAL: the log pruner did not start and this member's snapshots are stubs: " + e
                        + "; it does not serve");
                failFast.run();
                throw new IllegalStateException("the log pruner did not start", e);
            }
            // Loud, and NOT fatal: a node that cannot arm its own durability is
            // still a node that must serve orders. But it is exactly the failure
            // that used to be invisible, so it is reported as what it is, on /health too.
            logPrunerStartFailure = "did not start: " + e;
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
     * bound is the member's {@code RETENTION_OFFBOX} mode, its watermark file and the limit of the hold, as the log pruner
     * reads them, applied to a record's {@code egressSeq}.
     */
    private void startJournalRetention(final Cluster cluster) {
        final java.util.function.Supplier<AeronArchive.Context> journalArchive = settlementJournalArchive;
        if (journalArchive == null || !journalRetentionEnabled) {
            return; // the journal is dark on this node: no recording, nothing to retain
        }
        try {
            final int clusterId = cluster.context().clusterId();
            final com.openexchange.cluster.OffBoxWatermark.Mode offBoxMode = offBoxModeOverride != null
                    ? offBoxModeOverride : com.openexchange.cluster.OffBoxWatermark.modeSetting();
            final long offBoxMaxHold = com.openexchange.cluster.OffBoxWatermark.maxHoldBytesSetting(offBoxMode);
            final com.openexchange.cluster.journal.JournalRetentionAgent agent =
                    new com.openexchange.cluster.journal.JournalRetentionAgent(cluster.context().clusterDir(),
                            journalArchive.get(),
                            com.openexchange.cluster.journal.JournalReaders.ENGINE_MATCH, clusterId,
                            () -> publishedGenesisId,
                            // the same check as the boot's (the money reader rule included): a refusal here
                            // starts no agent, so nothing is purged
                            com.match.infrastructure.journal.MatchJournalProfiles.checkBoot(true),
                            com.match.infrastructure.journal.MatchJournalProfiles.ALL)
                            .offBox(offBoxMode, offBoxMaxHold);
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
        final LogRecordingWatchdog recording = logRecording;
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        final java.util.function.Supplier<String> auth = authMetrics;
        final java.util.function.Supplier<String> archiveAuth = archiveAuthMetrics;
        final String registry = metricsServer.render() + renderStallMetrics() + (auth == null ? "" : auth.get())
                + (boot == null ? "" : boot.metrics()) + droppedEntriesMetrics()
                + (recording == null ? "" : recording.metrics())
                + (journal == null ? "" : journal.recordingMetrics())
                + (archiveAuth == null ? "" : archiveAuth.get());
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

    /** An error of this member that keeps coming back; live and ready are unchanged. */
    private static com.openexchange.cluster.NodeReadiness.Probe withErrorLoop(
            final com.openexchange.cluster.NodeReadiness.Probe base) {
        final String loop = AeronCluster.ERROR_LOOP.healthText();
        return loop == null ? base : new com.openexchange.cluster.NodeReadiness.Probe(base.live(), base.ready(),
                base.detail() + " " + loop);
    }

    /**
     * The probe the endpoint serves: the kit's readiness with the journal retention's hold in the detail line (a
     * journal in mode {@code readers} that is held, or a pass that fails) and what is wrong with the log pruner (a
     * thread that ended or no longer wakes, a pass that fails, a hold or a gap of the off-box copy). Live and ready
     * are unchanged: a member that keeps its journal or its log serves.
     */
    com.openexchange.cluster.NodeReadiness.Probe probe() {
        final com.openexchange.cluster.NodeReadiness.Probe base = withErrorLoop(readiness.probe());
        final com.openexchange.cluster.journal.JournalRetentionAgent retention = journalRetention;
        final String error = retention == null ? journalRetentionStartFailure : retention.lastError();
        final MatchArchiveBoot boot = archiveBoot;
        // a pending host-restart loss flag: a degraded marker, never a readiness gate (the member is ready once caught
        // up), read from the flag file on every probe so an acknowledgement clears it without a restart
        final String loss = boot == null ? null : boot.healthText();
        final com.openexchange.cluster.SnapshotLogPruner pruner = logPruner;
        final String prunerProblem = logPrunerStartFailure != null || pruner == null ? logPrunerStartFailure
                : pruner.healthProblem();
        if (error == null && loss == null && prunerProblem == null) {
            return base;
        }
        return new com.openexchange.cluster.NodeReadiness.Probe(base.live(), base.ready(), base.detail()
                + (error == null ? "" : " journal-retention: " + error)
                + (prunerProblem == null ? "" : " log-pruner: " + prunerProblem) + (loss == null ? "" : " " + loss));
    }

    /** Set with the configuration: where the id of this member's own archive is read once it is launched. */
    void memberArchiveId(final java.util.function.LongSupplier archiveId) {
        this.memberArchiveId = archiveId;
    }

    /** The id the wait for a snapshot's recording asks for. */
    long memberArchiveId() {
        return memberArchiveId.getAsLong();
    }

    /**
     * Set by the launcher before launch: the archive boot of this member, whose counters and loss flags /metrics and
     * /health carry. Null in a rig that launches no archive through it.
     */
    void archiveBoot(final MatchArchiveBoot boot) {
        this.archiveBoot = boot;
    }

    /** The log recording watchdog of this member (its /metrics series); null until it runs and in a rig without one. */
    private volatile LogRecordingWatchdog logRecording;

    /** What the leader last said is committed, on a member that follows one; else -1. Any thread. */
    long leaderCommitPosition() {
        final com.openexchange.cluster.ConsensusReadiness readinessNow = consensusReadiness;
        final com.openexchange.cluster.ConsensusReadiness.LeaderCheckpoint leader =
                readinessNow == null ? null : readinessNow.leader();
        return leader == null ? -1 : leader.position();
    }

    /** Set by the launcher once the archive and the consensus module run. */
    void logRecording(final LogRecordingWatchdog watchdog) {
        this.logRecording = watchdog;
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
                                com.openexchange.cluster.OffBoxWatermark.MAX_STALE_MS),
                        com.openexchange.cluster.OffBoxWatermark.maxHoldBytesSetting(offBoxModeOverride));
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
        publishMarketDataLead(); // the genesis binds the epoch
        submitChangedConfigStatus();
    }

    /** The AddMarket handler: the listing table, then the config status when the market was added. */
    private void applyAddMarket(final long genesisId, final long expectedConfigVersion,
                                final com.match.application.engine.EngineConfigState.MarketDef market) {
        engineConfigStateMachine.onAddMarket(genesisId, expectedConfigVersion, market);
        submitChangedConfigStatus();
    }

    private void submitChangedConfigStatus() {
        if (engine.getEngineConfig() != configStatusSubmitted) {
            marketPreparer.configChanged(engine.getEngineConfig());
            nodeMetrics.engineConfig(engine.getEngineConfig(), engine.ledgerV2(), addedMarketBuiltAtMs >= 0
                    ? addedMarketBuiltAtMs : com.match.infrastructure.metrics.ListingRoom.uptimeMs());
            addedMarketBuiltAtMs = -1;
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
                            "Frames of any other template above the recorded wire ceiling (15 before a genesis), dropped without mutation or journal",
                            sbeDemuxer::aboveCeilingDropCount)
                    .counter("match_add_market_accepted_total",
                            "AddMarket commands accepted: a market and its book were added",
                            engineConfigStateMachine::listingAcceptedCount)
                    .counter("match_add_market_duplicates_total",
                            "AddMarket commands naming a market recorded with the same row, no-op",
                            engineConfigStateMachine::listingDuplicateCount)
                    .counter("match_add_market_stale_total",
                            "AddMarket commands whose expectedConfigVersion is not the recorded one",
                            engineConfigStateMachine::listingStaleCount)
                    .counter("match_add_market_rejects_total",
                            "AddMarket commands refused: no genesis, another genesis, or a row that may not be listed",
                            engineConfigStateMachine::listingRejectCount)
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
                    .counter("match_durable_duplicates_suppressed_total",
                            "Equal-intent duplicates of a recorded durable command suppressed: nothing journaled, no journalSeq consumed",
                            engine::suppressedDuplicateCount)
                    // One plain series per cause (NodeMetricsServer has no labels). Volatile reads of service-thread writes.
                    // What the recorded config and the ledger say is not registered here: a scrape takes both from one
                    // published view (NodeMetrics.RecordedConfig).
                    .gauge("match_resting_orders",
                            "Orders resting on all books together",
                            engine::restingOrdersGauge)
                    .gauge("match_fullest_book_side_orders",
                            "Orders resting on the fullest side of any book. A side is full at match_engine_effective_book_capacity: its market then takes no resting order on that side",
                            engine::fullestBookSideOrders)
                    .gauge("match_fullest_book_side_market",
                            "The marketId of match_fullest_book_side_orders; 0 while no order rests",
                            engine::fullestBookSideMarket)
                    .counter("match_resting_orders_limit_rejects_total",
                            "Creates that could not rest because match_resting_orders was at its limit; they end with BOOK_FULL, as at a single full book, which is not counted here. 0 at a start; a replayed command from before the start is not counted",
                            engine::restingLimitCount)
                    .counter("match_order_match_limit_total",
                            "Orders and amends ended at the most matches one order may make (maxMatchesPerOrder of the EngineConfig) with liquidity left at their price: the rest is cancelled with MATCH_LIMIT. 0 at a start; a replayed command from before the start is not counted",
                            engine::matchLimitCount)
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
                    .counter("match_ingress_unknown_template_drops_total",
                            "Ingress frames of a template this build does not serve (retired ids 1-3, 7 and 28, egress-only or unknown ids), dropped without mutation, journal or egress",
                            sbeDemuxer::unknownTemplateDropCount)
                    .counter("match_overflow_rejects_total", "Orders rejected for fixed-point overflow", engine::getOverflowRejectCount)
                    .counter("match_invalid_qty_rejects_total", "Orders rejected for non-positive quantity", engine::getInvalidQuantityRejectCount)
                    .counter("match_trades_total", "Trades executed (trade id high-water mark; engine-owned)", engine::getTradeIdGenerator)
                    .counter("match_market_data_frames_total", "Market data frames the readers' streams took (stream 1103)",
                            marketData.counters().framesSent::get)
                    .counter("match_market_data_bytes_total", "Bytes of the frames of match_market_data_frames_total",
                            marketData.counters().bytesSent::get)
                    .counter("match_market_data_failed_offers_total",
                            "Market data frames a reader's stream did not take (full window or connection lost); that"
                            + " reader gets a full snapshot of the market next",
                            marketData.counters().failedOffers::get)
                    .counter("match_market_data_forced_snapshots_total",
                            "Full snapshots sent because an earlier frame did not reach the reader",
                            marketData.counters().forcedSnapshots::get)
                    .counter("match_market_data_flush_errors_total",
                            "Market data flushes that threw; the market's readers get full snapshots (should stay 0)",
                            marketData.counters().flushErrors::get)
                    .counter("match_market_data_open_failures_total",
                            "Failed attempts to open a reader's stream (too little room in the media driver's directory"
                            + " among them), a session without a usable response address, and errors of the streams'"
                            + " Aeron client",
                            marketData::openFailures)
                    .gauge("match_market_data_readers", "Market data streams open on this member (leader only)",
                            () -> marketData.readers().length)
                    .gauge("match_market_data_readers_connected", "Market data streams somebody receives (leader only)",
                            marketData::readersConnected)
                    .counter("match_market_data_publisher_restarts_total",
                            "Times the market data publisher's thread failed and went on after a pause (should stay 0)",
                            marketData.counters().publisherRestarts::get)
                    .gauge("match_market_data_failing_markets",
                            "Markets whose last attempt to send market data threw; the log names them",
                            marketDataPublisher::failingMarkets)
                    .gauge("match_market_data_oldest_unsent_ms",
                            "For how long the longest waiting market owes a connected reader a frame, in milliseconds; 0 when"
                            + " none does or this member does not lead",
                            marketDataPublisher::oldestUnsentMs)
                    .counter("match_ingress_unauthorized_total",
                            "Ingress frames refused by the session-class rows: no mutation, journal, journalSeq or egress",
                            sbeDemuxer::unauthorizedRejectCount)
                    .counter("match_aeron_errors_total",
                            "Aeron error handler invocations, without what clients sent and the member refused or could not read",
                            AeronCluster.AERON_ERROR_COUNT::get)
                    .gauge("match_aeron_error_loop",
                            "1 while one kind of Aeron error keeps coming back on this member (the log names it), else 0",
                            () -> AeronCluster.ERROR_LOOP.active() ? 1 : 0)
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
                    .gauge("match_client_sessions",
                            "Open cluster client sessions, those restored from a snapshot included",
                            () -> clientSessions.getAllSessions().size())
                    .counter("match_egress_stalled_session_closes_total",
                            "Sessions the leader asked the cluster to close because they accepted no egress for the"
                            + " session timeout", this::egressStallCloseTotal);
            for (final com.openexchange.cluster.OffBoxWatermark.Gauge g
                    : com.openexchange.cluster.OffBoxWatermark.Gauge.values()) {
                metricsServer.gauge("match_" + g.metricName(), g.help(), () -> {
                    final com.openexchange.cluster.SnapshotLogPruner p = logPruner;
                    return g.read(p == null ? null : p.offBoxWatermark());
                });
            }
            shadow.metrics(metricsServer);
            // One port, three answers. The metrics registry stays where it is;
            // the endpoint just renders it alongside the probes.
            capabilities = MatchMemberCompat.capabilities(memberCompat,
                    com.match.infrastructure.TransportConfig.driverMode()
                            == com.match.infrastructure.TransportConfig.DriverMode.EXTERNAL ? "external" : "embedded");
            publishRecorded();
            final com.openexchange.cluster.BuildInfo build = buildInfo != null ? buildInfo
                    : com.openexchange.cluster.BuildInfo.of(AppClusteredService.class);
            stateCheck = new com.openexchange.cluster.member.StateCheck(cluster.context().clusterDir(),
                    () -> publishedGenesisId, build);
            shadow.stateCheck(stateCheck);
            if (droppedEntries != null) {
                stateCheck.droppedEntries(droppedEntries.guard());
            }
            nodeEndpoint = new com.openexchange.cluster.NodeEndpoint(this::probe, this::renderMetrics)
                    .withBuild(build)
                    .capabilities(capabilities)
                    .jsonRoute(com.openexchange.cluster.member.StateCheck.ROUTE, stateCheck);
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
            }
        }
    }

    private boolean flushTimerScheduled = false;

    // The leader's housekeeping timer: heartbeats, epoch hellos, journal heads, stalled
    // sessions. Cluster egress is only legal from log-driven callbacks, so an idle cluster
    // needs one; every reschedule is an entry in the log, hence four a second and not more. Market data does not
    // depend on it.
    static final long MARKET_DATA_FLUSH_INTERVAL_MS = 250;

    private long flushTimerFireCount = 0;   // fires seen while leading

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
        if (droppedEntries != null) {
            droppedEntries.guard().newTerm(leadershipTermId, termBaseLogPosition, logPosition);
        }
        applicationCallbackDepth++;
        try {
            bindClusterTime(timeUnit, "term " + leadershipTermId + " event");
            final boolean stateAhead = shadow.inSkipWindow();
            shadow.skips(com.openexchange.cluster.log.FrameKind.NEW_LEADERSHIP_TERM, logPosition);
            final boolean fresh = engine.onLeadershipTerm(logPosition,
                    com.openexchange.cluster.MemberCompat.fromAppVersion(appVersion));
            if (fresh) {
                logTime(timestamp);
            }
            // else a repeat of an event this member's state already holds. Restored ahead of its snapshot, the state
            // holds it, but this service has not seen it: the term and its timer are then still to be set.
            if (fresh || stateAhead) {
                applyOnNewLeadershipTermEvent(leadershipTermId, leaderMemberId);
                shadow.onNewLeadershipTermEvent(leadershipTermId, termBaseLogPosition, leaderMemberId);
            }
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
     * new leader on an idle market keeps its heartbeats without any ingress. The
     * service's role is set before the term's first entry is polled, so the role-change flag reset comes
     * first and this arm sets it.
     */
    private void applyOnNewLeadershipTermEvent(final long leadershipTermId, final int leaderMemberId) {
        this.leadershipTermId = leadershipTermId;
        roleTerm = isLeader && leaderMemberId == cluster.memberId() ? leadershipTermId : Long.MIN_VALUE;
        publishMarketDataLead();
        if (cluster != null) {
            scheduleMarketDataFlush();
            flushTimerScheduled = true;
            System.out.println("SERVICE: flush timer armed for leadership term " + leadershipTermId
                    + " (id=" + lastArmedFlushTimerId + ", role=" + cluster.role() + ")");
        }
    }

    private void onFlushTimer() {
        if (cluster != null && cluster.role() == Cluster.Role.LEADER) {
            // The epoch hello, before the keep-warm.
            sendEpochHellos();
            sendJournalHeads();

            // Egress keep-warm: the clients' stale-egress detection needs periodic egress traffic
            long now = System.currentTimeMillis();
            if (now - lastKeepWarmMs >= EGRESS_KEEP_WARM_INTERVAL_MS
                    && !clientSessions.getAllSessions().isEmpty()) {
                sendEgressKeepWarm();
                lastKeepWarmMs = now;
            }

            closeStalledSessions();

            flushTimerFireCount++;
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
                if (egressLines.take(engine.logTime(), lineWindow)) {
                    System.err.println("CRITICAL: closing session " + session.id() + ": it accepted no egress for "
                            + EgressStalls.CLOSE_AFTER_FIRES + " flush timer fires (the session timeout); its client must"
                            + " reconnect" + egressLines.leftOut());
                }
            }
        }
    }

    /** Bring up the market data of a restored member. */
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
            for (final com.match.application.engine.EngineConfigState.MarketDef market : config.markets) {
                addMarketPublisher(market);
            }

            engine.setEventPublisher(eventPublisher);

            logger.info("Event publishing initialized for {} markets from replicated EngineConfig",
                config.markets.length);
        } catch (Exception e) {
            stopWithoutPublisher("from EngineConfig", e);
        }
    }

    /** The market data of one market over its book in the engine. */
    private void addMarketPublisher(final com.match.application.engine.EngineConfigState.MarketDef market) {
        final MarketPublisher publisher = new MarketPublisher(market.marketId, engine.getEngine(market.marketId),
                engine.versions(), marketData);
        eventPublisher.add(publisher.view());
        marketDataPublisher.add(publisher);
    }

    // Builds the book of the next market ahead of its AddMarket.
    private final MarketPreparer marketPreparer = new MarketPreparer(() -> this.nodeMetrics.listingRoomBytes());
    // Service thread: when the market of the AddMarket being applied was built ahead, in JVM uptime; else -1.
    private long addedMarketBuiltAtMs = -1;

    /** The publisher of a market an AddMarket command just added, live or on replay. */
    private void startPublisherOfAddedMarket(final com.match.application.engine.EngineConfigState.MarketDef market,
                                             final com.match.application.engine.PreparedMarket prepared) {
        if (replayingToState) {
            return; // onStart starts the publishers of the restored config
        }
        try {
            addMarketPublisher(market);
            if (prepared != null) {
                addedMarketBuiltAtMs = prepared.builtAtMs();
            }
            logger.info("Started the publisher of the added market {}", market.symbol);
        } catch (Exception e) {
            stopWithoutPublisher("for the added market " + market.symbol, e);
        }
    }

    private void stopWithoutPublisher(final String what, final Exception e) {
        final String critical = "CRITICAL: event publishing failed to initialize " + what + " ("
                + e.getClass().getName() + ": " + e.getMessage() + "); an egress-less node loses orders silently"
                + " (OMS/core never see them). Exiting so this node never serves blind; the other nodes keep quorum.";
        logger.error(critical);
        System.err.println(critical);
        e.printStackTrace();
        failFast.run();
    }

    /**
     * Slice C: state-machine callback — a FRESH cluster just accepted its logged EngineConfig and
     * created its engines from it. Runs on the service thread (live or replay). Publishers must
     * come up now: nothing else will start them in config mode.
     */
    private void onEnginesCreatedFromConfig(final com.match.application.engine.EngineConfigState config) {
        if (!replayingToState) { // else onStart starts the publishers of the restored config
            initializeEventPublishingFromConfig(config);
        }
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
        final java.util.Map<Long, Integer> classes = new java.util.HashMap<>();
        cluster.forEachClientSession(session -> {
            requirePrincipal(session.encodedPrincipal(), "restored session", session.id(), cluster.logPosition());
            clientSessions.addSession(session);
            classes.put(session.id(), com.openexchange.cluster.auth.ClusterPrincipal
                    .classCodeOf(session.encodedPrincipal()));
            restored[0]++;
        });
        if (shadow.restoredFromStub()) {
            shadow.checkSessions(classes); // the restored state brought its own table
        } else {
            classes.forEach(applier::sessionOpened);
        }
        publishMarketDataSessions();
        restoredSessionCount = restored[0];
        if (restored[0] > 0) {
            System.out.println("SERVICE: registered " + restored[0] + " restored client session(s) for egress");
        }
    }

    // Sessions registered from the container snapshot at the last onStart (tests).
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

        boolean failedFast = false;
        try {
            final com.openexchange.cluster.SnapshotImageReader.Result read =
                    com.openexchange.cluster.SnapshotImageReader.readFully(snapshotImage, assembler, idleStrategy);
            System.out.println("[SNAPSHOT] Reassembled " + accumLen[0] + " byte(s) in " + read.polls()
                    + " poll(s), image position " + read.position());
            if (com.openexchange.cluster.SnapshotEnvelope.isEnveloped(accum, accumLen[0])) {
                restoreFromStub(accum, accumLen[0]);
                // the hash of a state restored from a stub is not known: a stub carries no state
                return com.match.infrastructure.metrics.NodeMetrics.UNKNOWN_HASH;
            }
            if (!processSnapshotPayload(accum, 0, accumLen[0])) {
                failedFast = true; // the state machine already ran failFast once
                throw new IllegalStateException("restore cross-check failed (see the CRITICAL lines above)");
            }
            // The image verified (the codec checked this CRC): its state hash is the one its writer stamped.
            return telemetryStateHash(accum, 0, accumLen[0]);
        } catch (final ClusterTimeHalt halted) {
            failApplicationCallback(); // latched; the halt already logged and ran failFast
            throw halted;
        } catch (final RuntimeException refused) {
            failApplicationCallback();
            System.err.println("CRITICAL: snapshot refused: " + refused.getMessage() + " (" + accumLen[0]
                    + " byte(s) reassembled); this node will not serve an unverified state");
            if (!failedFast) {
                failFast.run();
            }
            throw refused;
        }
    }

    /**
     * The snapshot holds no state, only where it stood: restore it from the images and the log. The demuxer goes
     * straight to the config's state machine meanwhile; onStart sets the live handlers and starts the publishers.
     */
    private void restoreFromStub(final DirectBuffer image, final int length) {
        final com.openexchange.cluster.member.ShadowRestore.Peek peek =
                com.openexchange.cluster.member.ShadowRestore.peek(image, length);
        if (!peek.stub()) {
            throw new IllegalStateException("the snapshot is sealed as a stub but carries tag " + peek.tag());
        }
        sbeDemuxer.setEngineConfigHandler(engineConfigStateMachine::onEngineConfig);
        sbeDemuxer.setAddMarketHandler(engineConfigStateMachine::onAddMarket);
        sbeDemuxer.setPrepareMarketHandler(engineConfigStateMachine::onPrepareMarket);
        replayingToState = true;
        try {
            shadow.restoreFromStub(cluster, image, peek);
        } finally {
            replayingToState = false;
        }
        publishRecorded();
    }

    /**
     * The onStart restore step: the bind of the cluster time unit the container read from the snapshot (a mismatch
     * halts here, R1.6), then {@link #loadSnapshot} (which refuses an image whose unit byte differs from the bound
     * unit, and restores every market's book version and book time from the image). Not reached at genesis (no
     * snapshot). Package-private for the restore tests.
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
        if (cluster != null && !shadow.restoredFromStub()) {
            shadow.restoredFull(cluster, snapshotPosition);
        }
    }

    /**
     * Process a complete (reassembled) snapshot payload.
     * Separated from loadSnapshot for clarity — this expects the FULL snapshot
     * data, not individual fragments.
     */
    // Package-private for the restore tests (SnapshotIdentityBlockTest, EngineConfigCrossCheckTest).
    boolean processSnapshotPayload(final DirectBuffer buf, final int offset, final int length) {
        if (!applier.restoreImage(buf, offset, length)) {
            return false;
        }
        publishRecorded();
        return true;
    }

    /** What this member holds that the cluster dropped; null in a rig that was not given one. */
    private com.openexchange.cluster.MemberDroppedEntries droppedEntries;

    /**
     * Set by the launcher before the archive boot: from the first entry on, and before a snapshot, an image or an answer
     * of the state check, this member asks whether its state holds entries that are not in the cluster's log.
     */
    com.openexchange.cluster.MemberDroppedEntries watchDroppedEntries(final java.util.function.Function<
            com.openexchange.cluster.NodeReadiness, com.openexchange.cluster.MemberDroppedEntries> of) {
        droppedEntries = of.apply(readiness);
        shadow.droppedEntries(droppedEntries.guard());
        return droppedEntries;
    }

    private String droppedEntriesMetrics() {
        final com.openexchange.cluster.MemberDroppedEntries dropped = droppedEntries;
        return dropped == null ? "" : dropped.metrics("match");
    }

    /** Before an entry is applied. */
    private void beforeEntry() {
        ensureApplicationHealthy();
        if (droppedEntries != null) {
            droppedEntries.guard().entry(cluster.logPosition());
        }
    }

    /** At a change of role, and before and after a snapshot is written: a snapshot this refuses is never one. */
    private void checkDroppedEntries() {
        if (droppedEntries != null) {
            droppedEntries.guard().check();
        }
    }

    /** @param ahead the image above the snapshot that this state came from, or null */
    private void restoredState(final com.openexchange.cluster.shadow.ShadowHeader ahead) {
        if (droppedEntries == null) {
            return;
        }
        if (ahead == null) {
            droppedEntries.guard().startedAt(cluster.logPosition());
        } else {
            droppedEntries.guard().startedAt(ahead.leadershipTermId(), ahead.logPosition());
        }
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
        beforeEntry();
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
        final boolean held = cluster != null
                && shadow.skips(com.openexchange.cluster.log.FrameKind.SESSION_OPEN, cluster.logPosition());
        if (!held) {
            logTime(timestamp); // advances the engine's log time
        }
        // A SessionOpen without a valid principal is history from before authentication (authentication is always on).
        requirePrincipal(session.encodedPrincipal(), "session open", session.id(),
                cluster == null ? -1L : cluster.logPosition());
        if (!held) {
            applier.sessionOpened(session.id(), com.openexchange.cluster.auth.ClusterPrincipal
                    .classCodeOf(session.encodedPrincipal()));
        }
        clientSessions.addSession(session);
        if (cluster != null && cluster.role() == Cluster.Role.LEADER) {
            epochHelloPending.add(session.id()); // Sent from the next leader flush
        }
        if (sessionLines.take(engine.logTime(), lineWindow)) {
            System.out.println("New client session connected: " + session.id()
                    + " (total sessions=" + clientSessions.getAllSessions().size() + ")" + sessionLines.leftOut());
        }

        publishMarketDataSessions();

        // Arm the flush timer chain. Same lazy pattern as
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
        beforeEntry();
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
        if (cluster == null || !shadow.skips(com.openexchange.cluster.log.FrameKind.SESSION_CLOSE, cluster.logPosition())) {
            logTime(timestamp); // advances the engine's log time
            applier.sessionClosed(session.id());
        }
        clientSessions.removeSession(session);
        publishMarketDataSessions();
        epochHelloPending.remove(session.id());
        journalHeadPending.remove(session.id());
        egressSessionMetrics.removeSession(session.id());
        egressStalls.remove(session.id());
        if (sessionLines.take(engine.logTime(), lineWindow)) {
            System.out.println("Client session closed: " + session.id() + " reason=" + closeReason
                    + " (total sessions=" + clientSessions.getAllSessions().size() + ")" + sessionLines.leftOut());
        }
    }

    @Override
    public void onSessionMessage(
        final ClientSession session,
        final long timestamp,
        final DirectBuffer buffer,
        final int offset,
        final int length,
        final Header header) {
        beforeEntry();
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
        if (shadow.skips(com.openexchange.cluster.log.FrameKind.SESSION_MESSAGE, header.position())) {
            if (recordLogPosition) {
                nodeMetrics.recordLogPosition(header.position());
            }
            armFlushTimerIfLeading();
            return;
        }
        // Every use below takes the monotone log time, never the raw entry timestamp.
        final long logTime = logTime(timestamp);
        entryLogTime = logTime;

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
        applier.applyMessage(classCode, session.id(), header.position(), logTime, buffer, offset, length);
        if (sampled) {
            nodeMetrics.recordOrderLatency(System.nanoTime() - t0);
        }
        if (recordLogPosition) {
            nodeMetrics.recordLogPosition(header.position());
        }

        armFlushTimerIfLeading();

        // ClientSession.offer is only legal from a log-driven callback, so what waits for one goes out here too.
        if (cluster != null && cluster.role() == Cluster.Role.LEADER) {
            sendJournalHeads();
        }
    }

    /** Schedule the idle/keep-warm flush timer lazily (can't schedule from onStart, cluster not ready). Leader only. */
    private void armFlushTimerIfLeading() {
        if (!flushTimerScheduled && cluster != null && cluster.role() == Cluster.Role.LEADER) {
            scheduleMarketDataFlush();
            flushTimerScheduled = true;
            System.out.println("SERVICE: Market data flush timer scheduled (" + MARKET_DATA_FLUSH_INTERVAL_MS + "ms)");
            System.out.flush();
        }
    }

    /**
     * An offer refused for another reason than backpressure: the session went dark. One log line at the first skip of a
     * session, then every {@link EgressSessionMetrics#SKIP_LOG_INTERVAL}.
     */
    private void recordEgressSkip(final long sessionId, final long result) {
        final long tally = egressSessionMetrics.recordSkip(sessionId);
        if (EgressSessionMetrics.shouldLog(tally) && egressLines.take(engine.logTime(), lineWindow)) {
            System.err.println("CRITICAL: egress session went dark — offer skipped (session=" + sessionId
                + ", disposition=" + EgressSessionMetrics.dispositionName(result)
                + ", sessionSkips=" + tally + ") — this session is receiving no egress; the other"
                + " sessions may still be served" + egressLines.leftOut());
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
     * timer every EGRESS_KEEP_WARM_INTERVAL_MS.
     * Egress-only side effect — does not touch replicated state.
     */
    private void sendEgressKeepWarm() {
        final int length = encodeKeepWarm(keepWarmBuffer, cluster.memberId(),
                org.agrona.concurrent.HighResolutionClock.epochMicros());

        for (ClientSession session : clientSessions.getAllSessions()) {
            // Best-effort send - don't block or retry. A dark disposition (NOT_CONNECTED, CLOSED,
            // MAX_POSITION_EXCEEDED) is logged; BACK_PRESSURED and ADMIN_ACTION are transient.
            if (session.isClosing()) {
                continue;
            }
            final long result = session.offer(keepWarmBuffer, 0, length);
            if (result > 0) {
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
        beforeEntry();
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
        if (cluster == null || !shadow.skips(com.openexchange.cluster.log.FrameKind.TIMER_EVENT, cluster.logPosition())) {
            logTime(timestamp); // advances the engine's log time
        }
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
        checkDroppedEntries();
        applicationCallbackDepth++;
        try {
            LongWork.serving(this::serveClient, () -> applyOnTakeSnapshot(snapshotPublication));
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
        return applier.encodeImage(buffer);
    }

    /**
     * Before anything of the snapshot is written, and in a replay too: this member's journal archive has recorded every
     * record appended before it. A restart replays the log from the snapshot on, so a record missing here could never be
     * written again. Member-local: how long it takes reaches a metric, never the image. A writer that is stuck ends the
     * member and this throws; Aeron then acknowledges the snapshot without a recording, which the consensus module
     * refuses, so the recording log never names it.
     */
    private long awaitJournalRecorded() {
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        final long waitedNs = journal == null ? 0
                : journal.awaitRecorded(engine.meIdentity().nextJournalSeq() - 1);
        nodeMetrics.stampSnapshotJournalWait(waitedNs);
        return waitedNs;
    }

    private void applyOnTakeSnapshot(final ExclusivePublication snapshotPublication) {
        final long journalWaitNs = awaitJournalRecorded();
        System.out.println("[SNAPSHOT] onTakeSnapshot called, the journal was recorded after "
                + (journalWaitNs / 1_000) + " us");

        // Serialize engine state via the shared codec. SnapshotCodec is the single source of
        // truth for the snapshot byte layout — the same class decodes it on recovery, so encode
        // and decode can never drift. Byte format is identical to the historical inline encoder.
        final MatchShadowMode.Payload payload = shadow.payloadAt(cluster.logPosition());
        final boolean stub = payload == MatchShadowMode.Payload.STUB;
        final ExpandableArrayBuffer buffer = new ExpandableArrayBuffer();
        final long orderId = engine.getOrderIdGenerator();
        final long tradeId = engine.getTradeIdGenerator();
        final long snapshotStartNs = System.nanoTime();
        final int pos = stub ? shadow.encodeStub(cluster, buffer) : encodeSnapshot(buffer);
        final long serializedNs = System.nanoTime();

        System.out.println("[SNAPSHOT] OrderIdGenerator=" + orderId
                + " TradeIdGenerator=" + tradeId
                + " markets=" + engine.getEngines().size()
                + " clusterTimeUnit=" + clusterTime.unit()
                + " totalBytes=" + pos + (stub ? " (a stub: the state is in the followers' images)" : ""));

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
        // Aeron waits for the recording itself after this callback, which is enough for the few bytes of a stub; the
        // image beside it is what the follower's time goes to.
        final long offeredNs = System.nanoTime();
        if (!stub) {
            awaitSnapshotRecorded(snapshotPublication);
        }
        final long recordedNs = System.nanoTime();
        nodeMetrics.stampSnapshot(System.currentTimeMillis()); // match#33: wall-clock stamp, metrics only
        // How long the service thread stood in each part of this snapshot (metrics only).
        nodeMetrics.stampSnapshotTimings(serializedNs - snapshotStartNs, offeredNs - serializedNs,
                recordedNs - offeredNs);
        // Position and hash of what was just recorded, as one value: a pure function of the replicated state at
        // this log position (the payload CRC32C serialize already computed), equal on every healthy member.
        publishGenesisId(); // the image's reader on the pruner thread checks it
        final long imageHash = writeShadow(payload, buffer, pos, serializedNs - snapshotStartNs);
        // Beside a stub only the member that wrote an image knows the hash.
        nodeMetrics.stampSnapshotState(cluster.logPosition(),
                stub ? imageHash : telemetryStateHash(buffer, 0, pos));
        checkDroppedEntries();
        // The baseline for the next snapshot, on EVERY member and whoever asked
        // for this one — a snapshot taken by ClusterTool has to reset the rhythm
        // exactly like one this node requested.
        snapshotCadence.snapshotTaken(cluster.logPosition(), System.nanoTime());
    }

    /**
     * This member's image beside its snapshot, on a follower in shadow mode: serialized now, at this position, and
     * written by a thread of its own. An image already encoded for a full snapshot is copied, not encoded again.
     *
     * @return the state hash of the image, or unknown when this member wrote none
     */
    private long writeShadow(final MatchShadowMode.Payload payload, final ExpandableArrayBuffer snapshot,
                             final int length, final long encodedInNs) {
        final long startNs = System.nanoTime();
        final String result;
        final boolean copied = payload == MatchShadowMode.Payload.FULL_WITH_SHADOW;
        if (copied) {
            applier.imageAtHand(snapshot, length);
        }
        try {
            result = shadow.writeShadow(cluster, payload, applicationCallbackDepth, copied ? encodedInNs : 0);
        } finally {
            applier.clearImageAtHand();
        }
        if (shadow.enabled()) {
            System.out.println("[SNAPSHOT] payload=" + payload + " shadow=" + result + " in "
                    + ((System.nanoTime() - startNs) / 1_000) + " us at " + cluster.logPosition());
        }
        return "aligned".equals(result) ? applier.lastImageHash()
                : com.match.infrastructure.metrics.NodeMetrics.UNKNOWN_HASH;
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
        final long allowedMs = ImageTime.allowedMs(30_000, pos);
        final long deadlineMs = System.currentTimeMillis() + allowedMs;
        while (sent < pos) {
            final int chunk = Math.min(maxLen, pos - sent);
            long result;
            while ((result = snapshotPublication.offer(buffer, sent, chunk)) < 0) {
                attempts++;
                if (System.currentTimeMillis() > deadlineMs) {
                    throw new IllegalStateException("Snapshot offer stuck after " + allowedMs + "ms: lastResult=" + result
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
     * Blocks until the recording position reaches {@code snapshotPublication.position()} or 10 s and the time
     * its bytes need are over.
     *
     * <p>Aeron's service agent waits for the same position right after this callback. What this wait adds is its
     * bound of 10 s and an error that says what was missing. It reads the archive's recording position counter, as
     * the agent does, and holds no archive session: the archive ends a session whose answers nobody reads, and a
     * client kept from one snapshot to the next then failed the next one on every member at once.</p>
     */
    private void awaitSnapshotRecorded(final ExclusivePublication snapshotPublication) {
        final long writtenPosition = snapshotPublication.position();
        if (writtenPosition <= 0) {
            return;
        }

        final CountersReader counters = cluster.aeron().countersReader();
        final int sessionId = snapshotPublication.sessionId();
        // the member's own archive: another archive on this driver counts its recordings in the same file
        final long archiveId = memberArchiveId();
        final long startMs = System.currentTimeMillis();
        final long allowedMs = ImageTime.allowedMs(SNAPSHOT_RECORD_TIMEOUT_MS, writtenPosition);
        final long deadlineMs = startMs + allowedMs;

        // 1) Wait for the Archive to register the recording for this publication's session.
        int counterId;
        while ((counterId = RecordingPos.findCounterIdBySession(counters, sessionId, archiveId))
                == CountersReader.NULL_COUNTER_ID) {
            if (System.currentTimeMillis() > deadlineMs) {
                throw new IllegalStateException("Snapshot recording not registered within " + allowedMs + "ms "
                        + "(channel=" + snapshotPublication.channel() + " stream=" + snapshotPublication.streamId()
                        + " session=" + sessionId + ")");
            }
            cluster.idleStrategy().idle();
        }
        final long recordingId = RecordingPos.getRecordingId(counters, counterId);

        // 2) Wait for the Archive to ingest every byte we offered. The value counts only when the counter still
        // belongs to this recording after it was read: a freed counter is given to someone else.
        long observedPosition;
        while (true) {
            observedPosition = counters.getCounterValue(counterId);
            if (!RecordingPos.isActive(counters, counterId, recordingId)) {
                throw new IllegalStateException("Snapshot recording stopped before it was complete: recordingId="
                        + recordingId + " written=" + writtenPosition);
            }
            if (observedPosition >= writtenPosition) {
                break;
            }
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
        checkDroppedEntries();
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
        System.out.println("SERVICE onRoleChange: " + newRole);
        System.out.flush();
        nodeMetrics.setRole(newRole.code());
        isLeader = newRole == Cluster.Role.LEADER;
        // The new term is not known yet, its event comes next: until then this member leads no term.
        roleTerm = Long.MIN_VALUE;
        publishMarketDataLead();
        // A live role is also the signal that recovery is behind us; CANDIDATE
        // withdraws readiness, which is exactly when a rolling restart must wait.
        readiness.roleChanged(newRole);
        // A member that is no longer leader drops any snapshot request it was
        // waiting on: the consensus module reads that toggle only while leading,
        // so a request left in flight would block this node's cadence forever.
        snapshotCadence.roleChanged(isLeader);
        shadow.onRoleChange(isLeader);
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
    }

    /** How often the error loop hears that this member is ready; the readiness takes a sample no more often. */
    private static final long READY_SAMPLE_NS = com.openexchange.cluster.ConsensusReadiness.SAMPLE_INTERVAL_NS;
    private long readySampledNs;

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
        if (nowNs - readySampledNs >= READY_SAMPLE_NS) {
            readySampledNs = nowNs;
            if (readiness.ready()) {
                AeronCluster.ERROR_LOOP.memberReady();
            }
        }
        shadow.onBackgroundWork(nowNs, cluster.logPosition(), cluster.memberId());
        // ...and deciding, at most once a second and only on the leader, whether
        // the cluster is due a snapshot. Everything past that gate is a long
        // compare; nothing is allocated and nothing blocks.
        final int work = snapshotCadence.tick(nowNs, isLeader, cluster.logPosition());
        // ...and copying the top of one book for the market data publisher when it asked for one.
        return work + marketDataPublisher.fillOne();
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
        shadow.close();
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
        if (stateCheck != null) {
            stateCheck.close();
        }
        if (metricsServer != null) {
            metricsServer.stop();
        }
        marketPreparer.close();
        marketDataPublisher.close();
        marketData.close();
        engine.close();
    }
}

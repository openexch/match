// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.ConsensusReadiness;
import com.openexchange.cluster.NodeReadiness;
import com.openexchange.cluster.SnapshotLogPruner;
import com.openexchange.cluster.journal.TailReadBudget;
import com.openexchange.cluster.journal.WriterRecording;
import com.openexchange.cluster.log.FrameKind;
import com.openexchange.cluster.log.SkipWindow;
import com.openexchange.cluster.member.FullImageFallback;
import com.openexchange.cluster.member.MemberMetrics;
import com.openexchange.cluster.member.MemberShadowFaults;
import com.openexchange.cluster.member.MemberShadowHousekeeping;
import com.openexchange.cluster.member.MemberShadowProducer;
import com.openexchange.cluster.member.ShadowRestore;
import com.openexchange.cluster.member.SnapshotMode;
import com.openexchange.cluster.member.SnapshotModeCounters;
import com.openexchange.cluster.member.SnapshotModeSettings;
import com.openexchange.cluster.member.StateCheck;
import com.openexchange.cluster.shadow.ShadowCounters;
import com.openexchange.cluster.shadow.ShadowEntry;
import com.openexchange.cluster.shadow.ShadowFloor;
import com.openexchange.cluster.shadow.ShadowHousekeeping;
import com.openexchange.cluster.shadow.ShadowKind;
import com.openexchange.cluster.shadow.ShadowPullSettings;
import com.openexchange.cluster.shadow.ShadowPuller;
import com.openexchange.cluster.shadow.ShadowStub;
import com.openexchange.cluster.shadow.ShadowVerdicts;
import com.openexchange.cluster.shadow.ShadowWriter;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.Counter;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterMember;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.service.Cluster;
import org.agrona.DirectBuffer;
import org.agrona.ErrorHandler;
import org.agrona.MutableDirectBuffer;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The snapshot mode of one member ({@code SNAPSHOT_MODE}). In mode off, the default, a snapshot is the full image, as
 * ever. In mode shadow a snapshot is a small stub: every member writes one, the leader goes on, and each follower writes
 * the image into its own archive beside it. Two followers that wrote equal images verify one, and only behind a verified
 * image does a member free its log ({@link ShadowFloor}).
 *
 * <p>This class holds what the kit needs around the service and nothing that is replicated: which member writes an
 * image, when, and whether its snapshot is a stub changes no state and no byte any other member sees. The state is the
 * {@link MatchLogApplier}'s.</p>
 *
 * <p>A member in mode off that restarts on a stub, because the mode was switched back, restores from its images and
 * keeps the floor until the restart after its next full snapshot.</p>
 *
 * <p>Service thread, except the metrics and what the pruner thread runs through the housekeeping.</p>
 */
final class MatchShadowMode {

    /** What opens a peer's archive for the images: built by {@code ClusterConfig} around the member's credential. */
    interface PeerArchives {
        MemberShadowHousekeeping housekeeping(MatchMemberShadowEngine engine, File clusterDir,
                                              AeronArchive.Context archiveContext, int clusterId,
                                              SnapshotModeSettings settings, SnapshotModeCounters snapshotCounters,
                                              ShadowCounters shadowCounters, ShadowVerdicts verdicts,
                                              LongSupplier genesisId, ErrorHandler fatalErrors,
                                              ShadowPullSettings pullSettings, String responseHost,
                                              BooleanSupplier leaderNow, String pullerThreadName);

        ShadowRestore.StartupPull startupPull(ShadowPullSettings pullSettings, String responseHost,
                                              BooleanSupplier leaderNow, Consumer<String> status,
                                              Consumer<ShadowPuller> created);
    }

    /** The service around this mode. */
    interface Member {
        NodeReadiness readiness();

        ConsensusReadiness consensusReadiness();

        boolean isLeader();

        long leadershipTermId();

        void leadershipTermId(long term);

        /** The recorded genesis id as any thread may read it; 0 before the genesis. */
        long publishedGenesisId();

        /** Fence the callbacks, print the text and stop the process. */
        void halt(String text);

        void bindClusterTime(java.util.concurrent.TimeUnit reported, String source);
    }

    private final SnapshotModeSettings settings;
    private final Member member;
    private final MatchLogApplier applier;
    private final MatchMemberShadowEngine engine;
    private final MatchRestorableEngine restorable;
    private final SnapshotModeCounters counters = new SnapshotModeCounters();
    private final ShadowCounters shadowCounters = new ShadowCounters();
    private final ShadowVerdicts verdicts = new ShadowVerdicts();
    private final TailReadBudget tailReadBudget;
    private final MemberShadowProducer producer;

    /** Test seams; production: none. */
    volatile MemberShadowFaults faults = MemberShadowFaults.NONE;
    MemberShadowHousekeeping.WriterFactory writerFactory = MemberShadowHousekeeping.WriterFactory.PRODUCTION;

    private volatile ConsensusModule.Context consensusContext;
    private volatile PeerArchives peerArchives;
    private volatile MemberShadowHousekeeping housekeeping;
    private volatile ShadowPuller startupPuller;
    private volatile FullImageFallback fallback;
    private volatile Thread closer;
    private volatile boolean restoredFromStub;
    /** While a restore runs: the position of the snapshot it starts from; else -1. */
    private volatile long restoringAt = -1L;

    private SkipWindow skipWindow;
    /** The image above the snapshot this member started from; null: it started from the snapshot's position. */
    private com.openexchange.cluster.shadow.ShadowHeader restoredAhead;
    private long termBaseLogPosition = -1L;
    /**
     * Readiness and leader of the last background poll before a snapshot: while the consensus module takes one it
     * withdraws readiness on every member and may name no leader, so the producer reads the poll before.
     */
    private volatile boolean readyOutsideSnapshot;
    private ConsensusReadiness.LeaderCheckpoint leaderOutsideSnapshot;

    MatchShadowMode(final SnapshotModeSettings settings, final Member member, final MatchLogApplier applier,
                    final MatchRestorableEngine restorable,
                    final Supplier<Supplier<AeronArchive.Context>> journalArchive) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.member = Objects.requireNonNull(member, "member");
        this.applier = Objects.requireNonNull(applier, "applier");
        this.restorable = Objects.requireNonNull(restorable, "restorable");
        this.engine = new MatchMemberShadowEngine(journalArchive, this::snapshotPosition);
        this.tailReadBudget = settings.newTailReadBudget();
        this.producer = new MemberShadowProducer(new MemberShadowProducer.Host(settings.mode(),
                settings.producerSettings(), member.readiness(), () -> readyOutsideSnapshot, member::consensusReadiness,
                () -> leaderOutsideSnapshot, member::isLeader, member::leadershipTermId, () -> termBaseLogPosition,
                this::inSkipWindow, () -> housekeeping, () -> faults, settings.witnessAlarmMs()));
    }

    boolean enabled() {
        return settings.mode() == SnapshotMode.SHADOW;
    }

    /** Wired before the launch by {@code ClusterConfig}. */
    void consensusContext(final ConsensusModule.Context context) {
        this.consensusContext = context;
        if (enabled()) {
            // from the first snapshot on, and before the metrics registry asks for it
            fallback = new FullImageFallback("Match", context.clusterMemberId(),
                    FullImageFallback.of(() -> housekeeping), System::currentTimeMillis);
        }
    }

    com.openexchange.cluster.shadow.ShadowHeader restoredAhead() {
        return restoredAhead;
    }

    void droppedEntries(final com.openexchange.cluster.DroppedEntries guard) {
        producer.droppedEntries(guard);
    }

    /** Before the first snapshot, in either mode: with full snapshots its answer is that the digest is not known. */
    void stateCheck(final StateCheck check) {
        producer.stateCheck(check);
    }

    void peerArchives(final PeerArchives archives) {
        this.peerArchives = Objects.requireNonNull(archives, "archives");
    }

    // ------------------------------------------------------------------------------------------------ restore

    /** The restore of a member whose snapshot was the full image. */
    void restoredFull(final Cluster cluster, final long recoveryPosition) {
        counters.set(SnapshotModeCounters.C.RESTORE_PATH, SnapshotModeCounters.PATH_FULL);
        if (!enabled()) {
            return;
        }
        // Aeron tells the service the term only at the next election; a stub has to name it, so it is read from the
        // recording log's entry of the snapshot this member started from. Without it the next snapshot is a full image.
        final File clusterDir = cluster.context().clusterDir();
        final long term = termOfSnapshot(clusterDir, recoveryPosition);
        if (term >= 0) {
            member.leadershipTermId(term);
            termBaseLogPosition = ShadowRestore.termBase(clusterDir, term);
        }
    }

    /**
     * Once, after the restore and before the first snapshot: what this member started from. After a full snapshot the
     * next ones are full too, until pairs of images arrive: the log below the one it started from may be gone.
     */
    void started(final boolean fromSnapshot) {
        final FullImageFallback f = fallback;
        if (f != null) {
            f.startedFrom(!fromSnapshot ? FullImageFallback.Start.NOTHING
                    : restoredFromStub ? FullImageFallback.Start.STUB : FullImageFallback.Start.FULL);
        }
    }

    static long termOfSnapshot(final File clusterDir, final long position) {
        try (RecordingLog log = new RecordingLog(clusterDir, false)) {
            for (final RecordingLog.Entry e : log.entries()) {
                if (e.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && e.isValid && e.logPosition == position) {
                    return e.leadershipTermId;
                }
            }
        } catch (final RuntimeException unreadable) {
            System.err.println("[SNAPSHOT] CRITICAL: the term of the snapshot at " + position + " is unreadable: "
                    + unreadable);
        }
        return -1L;
    }

    /**
     * The snapshot is a stub: this member is restored from the images and the log on its disk, or from an image it
     * fetches from a peer, or it stops with a message. The engine's position is then the snapshot's, or ahead of it
     * inside a skip window.
     */
    void restoreFromStub(final Cluster cluster, final DirectBuffer image, final ShadowRestore.Peek peek) {
        final ShadowStub stub = ShadowRestore.decodeStub(image, peek.payloadOffset(), peek.payloadLength(),
                engine.engineId(), cluster.context().clusterId(), cluster.logPosition());
        System.out.println("[SNAPSHOT] stub position=" + stub.logPosition() + " term=" + stub.leadershipTermId()
                + " genesisId=" + stub.genesisId() + " (SNAPSHOT_MODE=" + settings.mode().text() + ")");
        restoredFromStub = true;
        final File clusterDir = cluster.context().clusterDir();
        restoringAt = stub.logPosition();
        final ShadowRestore.Outcome outcome = new ShadowRestore(
                new ShadowRestore.Inputs(clusterDir, cluster.context().archiveContext(),
                        cluster.context().clusterId(), cluster.logPosition()),
                engine, restorable, settings, counters, shadowCounters, verdicts, faults, member::leadershipTermId,
                member::halt, startupPull())
                .tailReadBudget(tailReadBudget)
                .clusterTimeUnit(member::bindClusterTime)
                .run(stub);
        restoringAt = -1L;
        member.leadershipTermId(outcome.leadershipTermId());
        termBaseLogPosition = ShadowRestore.termBase(clusterDir, outcome.leadershipTermId());
        skipWindow = outcome.window();
        restoredAhead = outcome.window() == null ? null : outcome.header();
    }

    /**
     * The newest snapshot of this member: the one a restore starts from while it runs, later the newest that both the
     * consensus module and the service have in the recording log. An older answer only makes the journal's tail refuse a
     * skip that a newer one allows.
     */
    private long snapshotPosition() {
        final long restoring = restoringAt;
        if (restoring >= 0) {
            return restoring;
        }
        long newest = -1L;
        try (RecordingLog log = new RecordingLog(consensusContext.clusterDir(), false)) {
            for (final RecordingLog.Entry service : log.entries()) {
                if (service.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && service.isValid && service.serviceId == 0
                        && service.logPosition > newest && log.entries().stream().anyMatch(module ->
                        module.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && module.isValid
                                && module.serviceId == ConsensusModule.Configuration.SERVICE_ID
                                && module.logPosition == service.logPosition)) {
                    newest = service.logPosition;
                }
            }
        }
        return newest;
    }

    private ShadowRestore.StartupPull startupPull() {
        final ShadowPullSettings pull;
        try {
            pull = pullSettings();
        } catch (final IllegalArgumentException refused) {
            throw new ShadowRestore.Halt("FATAL shadow restore: " + refused.getMessage(), refused);
        }
        if (!pull.enabled()) {
            return ShadowRestore.StartupPull.disabled();
        }
        final PeerArchives archives = peerArchives;
        if (archives == null) {
            throw new ShadowRestore.Halt("FATAL shadow restore: SHADOW_PULL_SOURCES is set but this service was given no"
                    + " peer archives (ClusterConfig.create sets them)");
        }
        return archives.startupPull(pull, ownHost(), member::isLeader, member.readiness()::unavailable,
                p -> startupPuller = p);
    }

    /**
     * After the container handed over its sessions: they and the applier's table are the same function of the log, so at
     * one position they are equal. Inside a skip window they stand at two positions and are not compared.
     */
    void checkSessions(final Map<Long, Integer> container) {
        if (!restoredFromStub || skipWindow != null) {
            return;
        }
        final Map<Long, Integer> table = new HashMap<>();
        for (final long id : applier.sessionIds()) {
            table.put(id, applier.classOf(id));
        }
        if (!table.equals(container)) {
            throw new IllegalStateException("shadow restore: the open sessions of the restored state " + table
                    + " are not the cluster's " + container);
        }
    }

    boolean restoredFromStub() {
        return restoredFromStub;
    }

    // ------------------------------------------------------------------------------------------------ the skip window

    boolean inSkipWindow() {
        return skipWindow != null;
    }

    /**
     * True when the restored engine already holds the entry that ends at {@code frameEnd}: the service then leaves the
     * engine alone and does only what the entry means for its connections and timers. The first entry past the window
     * closes it.
     */
    boolean skips(final FrameKind kind, final long frameEnd) {
        final SkipWindow window = skipWindow;
        if (window == null) {
            return false;
        }
        if (window.drops(kind, frameEnd)) {
            counters.drop(kind);
            return true;
        }
        if (frameEnd > window.skipThrough()) {
            skipWindow = null;
            counters.increment(SnapshotModeCounters.C.SKIP_WINDOW_CLOSED_TOTAL);
            System.out.println("[shadow restore] skip window up to " + window.skipThrough() + " closed at " + kind + "@"
                    + frameEnd);
        }
        return false;
    }

    // ------------------------------------------------------------------------------------------------ the pruner

    /**
     * Before the pruner starts: its floor and the thread work of the images. In mode off only on a member that
     * restarted on a stub; every other member in mode off keeps the pruner it always had.
     *
     * @param journalWriter whether the archive lists the recording this member's settlement journal is written to
     */
    void wire(final SnapshotLogPruner pruner, final Cluster cluster, final WriterRecording journalWriter) {
        final ConsensusModule.Context context = consensusContext;
        if (context != null) {
            producer.members(context.clusterMembers());
            producer.receiverWindow(receiverWindow(context.logChannel()));
        }
        if (!enabled() && !restoredFromStub) {
            return;
        }
        final PeerArchives archives = Objects.requireNonNull(peerArchives,
                "peerArchives: set by ClusterConfig.create; a peer's archive admits no session without the credential");
        final int memberId = Objects.requireNonNull(context, "consensusContext").clusterMemberId();
        final MemberShadowHousekeeping hk = archives.housekeeping(engine, cluster.context().clusterDir(),
                        cluster.context().archiveContext().clone(), cluster.context().clusterId(), settings, counters,
                        shadowCounters, verdicts, member::publishedGenesisId, cluster.context().errorHandler(),
                        pullSettings(), ownHost(), member::isLeader, "shadow-puller-match-" + memberId)
                .leaderArchiveEndpoint(producer::leaderArchiveEndpoint)
                .tailReadBudget(tailReadBudget)
                .journalWriter(journalWriter);
        final Map<String, Integer> memberOfArchive = new HashMap<>();
        for (final ClusterMember m : ClusterMember.parse(context.clusterMembers())) {
            memberOfArchive.put(m.archiveEndpoint(), m.id());
        }
        hk.members(memberId, memberOfArchive);
        if (enabled()) {
            hk.leaderRemoteFloor(memberId);
            hk.producer(new MemberShadowHousekeeping.ProducerWiring(memberId, memberOfArchive.size(),
                    producer::onWriteResult, writerFactory, false, false));
            hk.fullImageFallback();
        }
        final ShadowFloor floor = hk.floor();
        pruner.watermark(floor).wake(floor::purgeRequested).onWake(hk);
        housekeeping = hk;
        System.out.println("[PRUNE] SNAPSHOT_MODE=" + settings.mode().text() + ": the log is freed behind verified images"
                + " (margin " + settings.floorMargin().text() + "), or up to a full snapshot");
    }

    /**
     * The service stops: a write or a fetch in flight is given up. Not waited for, the member's stop has a time limit;
     * what an ended process leaves half written is never used, and the next start removes it.
     */
    void close() {
        final MemberShadowHousekeeping hk = housekeeping;
        if (hk != null && closer == null) {
            final Thread t = new Thread(hk::close, "match-shadow-close");
            t.setDaemon(true);
            closer = t;
            t.start();
        }
    }

    /** Test rigs restart a member in one JVM: they wait until the one before let go of its archive. */
    void awaitClosed(final long timeoutMs) throws InterruptedException {
        final Thread t = closer;
        if (t != null) {
            t.join(timeoutMs);
        }
    }

    // ------------------------------------------------------------------------------------------------ live callbacks

    void onNewLeadershipTermEvent(final long leadershipTermId, final long termBase, final int leaderMemberId) {
        termBaseLogPosition = termBase;
        producer.onNewLeadershipTermEvent(leadershipTermId, leaderMemberId);
    }

    void onRoleChange(final boolean leader) {
        producer.onRoleChange(leader);
    }

    void onBackgroundWork(final long nowNs, final long logPosition, final int memberId) {
        if (enabled() && !consensusModuleInSnapshot()) {
            final ConsensusReadiness consensus = member.consensusReadiness();
            readyOutsideSnapshot = member.readiness().ready();
            leaderOutsideSnapshot = consensus == null ? null : consensus.leader();
        }
        producer.onBackgroundWork(nowNs, logPosition, memberId);
    }

    private boolean consensusModuleInSnapshot() {
        final ConsensusModule.Context context = consensusContext;
        final Counter state = context == null ? null : context.moduleStateCounter();
        return state != null && !state.isClosed() && state.get() == ConsensusModule.State.SNAPSHOT.code();
    }

    // ------------------------------------------------------------------------------------------------ the snapshot

    /** What this member writes as its snapshot. */
    enum Payload { FULL, FULL_WITH_SHADOW, STUB }

    /** Decide the payload of the snapshot at {@code position}; called once per snapshot, before it is written. */
    Payload payloadAt(final long position) {
        skips(FrameKind.CLUSTER_ACTION, position); // closes a window that ends before this position
        final boolean inWindow = inSkipWindow();
        final FullImageFallback f = fallback;
        // asked at every snapshot, whatever this one becomes: it counts them
        final boolean full = f != null && f.onSnapshot(position, inWindow);
        if (inWindow) {
            counters.increment(SnapshotModeCounters.C.SNAPSHOT_IN_SKIP_WINDOW_TOTAL);
            return Payload.STUB; // the engine is ahead of this position: its image would be of another one
        }
        if (!enabled()) {
            return Payload.FULL;
        }
        if (member.leadershipTermId() < 0) {
            counters.increment(SnapshotModeCounters.C.SNAPSHOT_FULL_TERM_UNKNOWN_TOTAL);
            System.err.println("[SNAPSHOT] CRITICAL: SNAPSHOT_MODE=shadow but this member does not know the leadership"
                    + " term, so it writes a full image at " + position);
            return Payload.FULL;
        }
        return full ? Payload.FULL_WITH_SHADOW : Payload.STUB;
    }

    /** The stub at offset 0 of {@code dst}: where the state stands, not the state. */
    int encodeStub(final Cluster cluster, final MutableDirectBuffer dst) {
        final long hint = shadowCounters.get(ShadowCounters.Counter.NEWEST_VERIFIED_POSITION);
        return new ShadowStub(engine.engineId(), cluster.context().clusterId(), applier.genesisId(),
                member.leadershipTermId(), cluster.logPosition(), hint >= 0 ? hint : -1L, -1L)
                .encodeEnveloped(ShadowRestore.envelope(), dst);
    }

    /**
     * After the snapshot was offered: this follower's image, written beside it. Returns what became of it.
     *
     * @param encodedInNs how long the image took to encode when the full snapshot's bytes are copied, 0 when the image
     *                    is encoded here
     */
    String writeShadow(final Cluster cluster, final Payload payload, final int callbackDepth, final long encodedInNs) {
        counters.increment(payload == Payload.STUB ? SnapshotModeCounters.C.SNAPSHOT_STUB_TOTAL
                : SnapshotModeCounters.C.SNAPSHOT_FULL_TOTAL);
        if (payload == Payload.STUB) {
            counters.increment(SnapshotModeCounters.C.AWAIT_RECORDED_SKIPPED_TOTAL);
        }
        // a stamp in the image's header, in the log's unit: nothing is counted from it
        final long stampedTime = cluster.time();
        return producer.onClusterAction(cluster.logPosition(), payload != Payload.FULL, inSkipWindow(),
                cluster.memberId(), stampedTime, callbackDepth, encodedInNs, applier, applier);
    }

    // ------------------------------------------------------------------------------------------------ settings

    /** The pull settings of this member; a source that names this member's own archive is refused. */
    private ShadowPullSettings pullSettings() {
        final ShadowPullSettings pull = settings.pullSettings();
        if (!pull.enabled()) {
            return pull;
        }
        final String own = ownArchiveEndpoint();
        if (own == null) {
            throw new IllegalArgumentException("SHADOW_PULL_SOURCES is set but no members table names this member's"
                    + " archive");
        }
        return settings.pullSettingsFor(own);
    }

    private String ownArchiveEndpoint() {
        final ConsensusModule.Context context = consensusContext;
        return context == null ? null : com.openexchange.cluster.member.MemberShadowBoot
                .memberArchiveEndpoints(context.clusterMembers()).get(context.clusterMemberId());
    }

    private String ownHost() {
        final String own = ownArchiveEndpoint();
        final int colon = own == null ? -1 : own.lastIndexOf(':');
        return colon <= 0 ? "localhost" : own.substring(0, colon);
    }

    /** The receiver window of a log channel: its {@code rcv-wnd}, at most half its term. */
    static long receiverWindow(final String logChannel) {
        final ChannelUri uri = ChannelUri.parse(logChannel);
        final String term = uri.get(CommonContext.TERM_LENGTH_PARAM_NAME);
        final long half = (term == null ? 16L << 20 : org.agrona.SystemUtil.parseSize("term-length", term)) / 2;
        final String window = uri.get(CommonContext.RECEIVER_WINDOW_LENGTH_PARAM_NAME);
        // no rcv-wnd: the driver's own window, which this process cannot read from an external driver; 4m in both of ours
        return Math.min(half, window == null ? 4L << 20 : org.agrona.SystemUtil.parseSize("rcv-wnd", window));
    }

    // ------------------------------------------------------------------------------------------------ metrics, tests

    MemberShadowHousekeeping housekeeping() {
        return housekeeping;
    }

    SnapshotModeCounters counters() {
        return counters;
    }

    ShadowCounters shadowCounters() {
        return shadowCounters;
    }

    FullImageFallback fallback() {
        return fallback;
    }

    /** The series of the snapshot mode, the restore, the images and the floor; mode off exports the mode alone. */
    void metrics(final MemberMetrics body) {
        body.gauge("match_snapshot_mode_shadow", "1 when SNAPSHOT_MODE=shadow, 0 when off", () -> enabled() ? 1 : 0);
        if (!enabled() && !restoredFromStub) {
            return;
        }
        for (final SnapshotModeCounters.C c : SnapshotModeCounters.C.values()) {
            final String name = c.metricName(engine.name());
            if (name.endsWith("_total")) {
                body.counter(name, "Snapshot mode and restore from a stub: " + name, () -> counters.get(c));
            } else {
                body.gauge(name, "Snapshot mode and restore from a stub: " + name, () -> counters.get(c));
            }
        }
        labelled(body, "match_restore_candidates_refused_total", "Images a restore refused before it touched the engine,"
                + " by reason", "reason", SnapshotModeCounters.Refusal.values(), Enum::name, counters::refused);
        labelled(body, "match_restore_conflict_total", "Images of one position that disagree, met by a restore", "path",
                SnapshotModeCounters.ConflictAt.values(), Enum::name, counters::conflicts);
        labelled(body, "match_skip_dropped_total", "Log entries a restored engine already held, by kind", "kind",
                SnapshotModeCounters.DROPPABLE, Enum::name, counters::dropped);
        body.counter("match_journal_tail_budget_bytes_total", "Bytes the journal tail reads asked the archive to replay",
                tailReadBudget::grantedBytesTotal);
        body.counter("match_journal_tail_budget_wait_ms_total", "Time the journal tail reads waited for their budget",
                tailReadBudget::waitedMsTotal);
        for (final ShadowHousekeeping.Counter c : ShadowHousekeeping.Counter.values()) {
            body.gauge(c.metricName(), "Shadow floor, retention and housekeeping (-1 while the floor is not wired)",
                    () -> {
                        final MemberShadowHousekeeping hk = housekeeping;
                        return hk == null ? -1 : hk.counters().get(c);
                    });
        }
        labelled(body, "shadow_retention_skipped_non_usable", "Images retention never purges, by state", "state",
                ShadowEntry.State.values(), Enum::name, state -> {
                    final MemberShadowHousekeeping hk = housekeeping;
                    return hk == null ? 0 : hk.counters().skippedNonUsable(state);
                });
        for (final ShadowCounters.Counter c : ShadowCounters.Counter.values()) {
            body.gauge(c.metricName(), "Shadow catalog and loader on this member", () -> shadowCounters.get(c));
        }
        labelled(body, "shadow_write_total", "Images this member wrote, by kind", "kind", ShadowKind.values(), Enum::name,
                shadowCounters::writeTotal);
        labelled(body, "shadow_write_failed_total", "Image writes refused or failed, by reason", "reason",
                ShadowWriter.Reason.values(), Enum::name, shadowCounters::writeFailed);
        pullMetrics(body);
        producer.metrics(body);
        final FullImageFallback f = fallback;
        if (f != null) {
            f.metrics(body);
        }
    }

    private void pullMetrics(final MemberMetrics body) {
        for (final ShadowPuller.Counter c : ShadowPuller.Counter.values()) {
            // these two describe now: only the running puller has them
            final boolean gauge = c == ShadowPuller.Counter.INFLIGHT || c == ShadowPuller.Counter.PURGE_PENDING;
            final LongSupplier value = () -> pullers().stream().skip(gauge ? 1 : 0).filter(Objects::nonNull)
                    .mapToLong(p -> p.counters().get(c)).sum();
            if (gauge) {
                body.gauge(c.metricName(), "Fetching images from the other members", value);
            } else {
                body.counter(c.metricName(), "Fetching images from the other members", value);
            }
        }
        final List<String> reasons = new ArrayList<>(List.of("GENERIC", "MAX_RECORDINGS",
                "REPLICATION_CONNECTION_FAILURE", "STORAGE_SPACE", "INCOMPLETE", "TIMEOUT", "CORRUPT"));
        for (final ShadowEntry.State state : ShadowEntry.State.values()) {
            if (!reasons.contains(state.name())) {
                reasons.add(state.name());
            }
        }
        labelled(body, "shadow_pull_refused_total", "Images not fetched, by reason", "reason",
                reasons.toArray(new String[0]), r -> r, reason -> pullers().stream().filter(Objects::nonNull)
                        .mapToLong(p -> p.counters().refused(reason)).sum());
    }

    /** The puller of the restore, then the running one; either may be null. */
    private List<ShadowPuller> pullers() {
        final MemberShadowHousekeeping hk = housekeeping;
        return java.util.Arrays.asList(startupPuller, hk == null ? null : hk.puller());
    }

    private static <T> void labelled(final MemberMetrics body, final String name, final String help, final String label,
                                     final T[] values, final java.util.function.Function<T, String> text,
                                     final java.util.function.ToLongFunction<T> read) {
        final String[] names = new String[values.length];
        final LongSupplier[] suppliers = new LongSupplier[values.length];
        for (int i = 0; i < values.length; i++) {
            final T value = values[i];
            names[i] = text.apply(value);
            suppliers[i] = () -> read.applyAsLong(value);
        }
        body.labelledGauge(name, help, label, names, suppliers);
    }
}

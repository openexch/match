// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.journal.SettlementJournalRuntime;
import com.openexchange.cluster.ArchiveBoot;
import com.openexchange.cluster.ArchiveDurability;
import com.openexchange.cluster.ArchiveLossAck;
import com.openexchange.cluster.ArchiveRole;
import com.openexchange.cluster.BuildInfo;
import com.openexchange.cluster.LogExtent;
import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterMember;
import io.aeron.cluster.ConsensusModule;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * The archive boot of a match member: every archive the member launches passes the kit's {@link ArchiveBoot} before
 * any launch, the cluster archive (role {@code match}) and, when the settlement journal is on, the journal archive
 * (role {@code match-journal}, file sync level never below 1). After a hard stop an archive then boots with what it
 * durably holds, or the start is refused with a named reason (exit 78) before anything is written. After a host
 * restart at file sync level 0 the member archive may cut its log at the first lost write; the member then rejoins
 * and stays flagged until an operator acknowledges ({@link ArchiveLossAck}).
 *
 * <p>The profile's level ({@link ArchiveDurability}) is also set on the consensus module before launch and checked
 * after it concluded. The reports hold each archive's lock for the life of the process: {@link #close} only after the
 * archives closed.</p>
 */
public final class MatchArchiveBoot implements AutoCloseable {

    /** The metric prefix of this engine's archive series. */
    public static final String METRIC_PREFIX = "match";

    /**
     * The journal kinds whose continuity after a host-restart cut a passing test shows. None yet: a cut of the
     * settlement journal after a host restart is refused ({@code HOST_RESTART_CUT_UNSUPPORTED_KIND}), never made.
     */
    public static final Set<String> CONTINUITY_PROVEN = Set.of();

    private final ArchiveDurability durability;
    private final ArchiveBoot.TailReport member;
    private final ArchiveBoot.TailReport journal;

    private MatchArchiveBoot(final ArchiveDurability durability, final ArchiveBoot.TailReport member,
                             final ArchiveBoot.TailReport journal) {
        this.durability = durability;
        this.member = member;
        this.journal = journal;
    }

    /**
     * Prepare the member archive of {@code cfg} and, when {@code journalRuntime} is not null, the settlement journal
     * archive, then set the profile's level on the consensus module. Call before any launch.
     *
     * @param peers          the peers' log start positions for the host-restart check, or null when they cannot be read now
     * @param embeddedDriver this process launches the media driver of {@code cfg}: its files need room too
     * @throws ArchiveBoot.Refused a named refusal (exit 78; 1 when the disk has too little room); nothing on disk was
     *                             changed
     * @throws com.match.infrastructure.journal.JournalPairing.Refused the settlement journal was not written beside
     *                             this member archive (exit 78)
     */
    public static MatchArchiveBoot prepare(final ClusterConfig cfg, final SettlementJournalRuntime journalRuntime,
                                           final ArchiveDurability durability, final BuildInfo build,
                                           final Consumer<String> log, final ArchiveBoot.PeerLogStarts peers,
                                           final boolean embeddedDriver) {
        final ConsensusModule.Context cm = cfg.consensusModuleContext();
        ArchiveBoot.Options options = ArchiveBoot.Options.defaults()
                .withClusterDir(cm.clusterDir())
                .withContinuityProven(CONTINUITY_PROVEN);
        if (peers != null) {
            options = options.withPeerLogStarts(peers);
        }
        if (embeddedDriver) {
            options = options.withEmbeddedDriver(cfg.mediaDriverContext());
        }
        // the journal archive first: a loss flag it raises is its own, never the member archive's, so a refusal of the
        // member archive after it leaves nothing but the journal's completed repairs and its flag behind, and a refusal
        // of the journal changes no file at all
        final ArchiveBoot.TailReport journal = journalRuntime == null ? null
                : journalRuntime.prepareArchive(durability, build, log, CONTINUITY_PROVEN);
        if (journal != null) {
            options = options.withSecondArchive(journalRuntime.archiveContext());
        }
        final ArchiveBoot.TailReport member;
        try {
            member = ArchiveBoot.prepare(cfg.archiveContext(), ArchiveRole.MATCH, durability, METRIC_PREFIX, build,
                    log, options);
        } catch (final RuntimeException | Error e) {
            if (journal != null) {
                journal.close();
            }
            throw e;
        }
        if (journal != null) {
            // now that both are prepared: every recording of the journal has its stop position
            try {
                com.match.infrastructure.journal.JournalPairing.check(cm.clusterMemberId(), member.archiveDir(),
                        journal.archiveDir(), log);
            } catch (final RuntimeException | Error e) {
                member.close();
                journal.close();
                throw e;
            }
        }
        durability.apply(cm);
        return new MatchArchiveBoot(durability, member, journal);
    }

    /** As above beside a driver of its own process. */
    public static MatchArchiveBoot prepare(final ClusterConfig cfg, final SettlementJournalRuntime journalRuntime,
                                           final ArchiveDurability durability, final BuildInfo build,
                                           final Consumer<String> log, final ArchiveBoot.PeerLogStarts peers) {
        return prepare(cfg, journalRuntime, durability, build, log, peers, false);
    }

    /**
     * After the member archive and the consensus module launched: the archive kept the record checksum and the
     * profile's level, every recording the boot acted on has the stop it computed, and the concluded consensus module
     * runs at the profile's level. A mismatch is an engine fault (exit 1).
     */
    public void verifyAfterLaunch(final ClusterConfig cfg) {
        member.verifyAfterLaunch(cfg.archiveContext(), durability.archiveLevel(ArchiveRole.MATCH));
        durability.checkApplied(cfg.consensusModuleContext());
    }

    /** The member archive's directory (its loss flag is the one the catch-up watchdog reads). */
    public File archiveDir() {
        return member.archiveDir();
    }

    /**
     * The archive series of this boot ({@code match_archive_tail_*}, {@code match_archive_host_restart_*}, for both
     * archives) and the loss gauge of each archive, read from its flag file on every call (one {@code stat}), so an
     * acknowledgement clears it without a restart. Lines of one metric are kept together.
     */
    public String metrics() {
        final List<String> lines = new ArrayList<>();
        addLines(lines, member.metrics(METRIC_PREFIX));
        addLines(lines, ArchiveLossAck.metricsLines(member.archiveDir(), METRIC_PREFIX, ArchiveRole.MATCH));
        if (journal != null) {
            addLines(lines, journal.metrics(METRIC_PREFIX));
            addLines(lines, ArchiveLossAck.metricsLines(journal.archiveDir(), METRIC_PREFIX, ArchiveRole.MATCH_JOURNAL));
        }
        final TreeMap<String, List<String>> byName = new TreeMap<>();
        for (final String line : lines) {
            final int brace = line.indexOf('{');
            final int space = line.indexOf(' ');
            final String name = line.substring(0, brace >= 0 && brace < space ? brace : space);
            byName.computeIfAbsent(name, k -> new ArrayList<>()).add(line);
        }
        final StringBuilder sb = new StringBuilder();
        for (final var e : byName.entrySet()) {
            sb.append("# TYPE ").append(e.getKey()).append(e.getKey().endsWith("_total") ? " counter" : " gauge")
                    .append('\n');
            for (final String line : e.getValue()) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static void addLines(final List<String> out, final String text) {
        for (final String line : text.split("\n")) {
            if (!line.isBlank()) {
                out.add(line);
            }
        }
    }

    /**
     * The health text of a pending loss flag ({@code archive_host_restart_loss: <text>}, per archive), or null when
     * nothing is pending.
     */
    public String healthText() {
        final StringBuilder sb = new StringBuilder();
        final String m = ArchiveLossAck.status(member.archiveDir()).healthText();
        if (m != null) {
            sb.append("archive_host_restart_loss: ").append(m);
        }
        if (journal != null) {
            final String j = ArchiveLossAck.status(journal.archiveDir()).healthText();
            if (j != null) {
                sb.append(sb.length() == 0 ? "" : " ").append("archive_host_restart_loss[")
                        .append(ArchiveRole.MATCH_JOURNAL.text()).append("]: ").append(j);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** Release the member archive's lock (the journal runtime releases its own). */
    @Override
    public void close() {
        member.close();
    }

    /**
     * The peers' log start positions, read before launch through the external media driver at
     * {@code aeronDirectoryName}: for each other member, the start of the log recording its archive holds. Null when
     * the driver is not up, or any peer does not answer or holds no log (the boot then cannot refuse on the peers, and
     * the catch-up watchdog decides at runtime).
     */
    public static ArchiveBoot.PeerLogStarts externalDriverPeers(final ClusterConfig cfg,
                                                                final String aeronDirectoryName,
                                                                final Consumer<String> log) {
        return () -> {
            if (!CommonContext.isDriverActive(new File(aeronDirectoryName), 1_000, s -> { })) {
                log.accept("[ARCHIVE-TAIL] peer log starts not read: no media driver at " + aeronDirectoryName);
                return null;
            }
            final ConsensusModule.Context cm = cfg.consensusModuleContext();
            final ClusterMember[] members = ClusterMember.parse(cm.clusterMembers());
            ClusterMember self = null;
            for (final ClusterMember m : members) {
                if (m.id() == cm.clusterMemberId()) {
                    self = m;
                }
            }
            if (self == null) {
                return null;
            }
            final long timeoutMs = LogExtent.probeTimeoutMs();
            final List<Long> starts = new ArrayList<>();
            try (Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDirectoryName)
                    .errorHandler(t -> log.accept("[ARCHIVE-TAIL] peer log start read: " + t)))) {
                for (final ClusterMember peer : members) {
                    if (peer == self) {
                        continue;
                    }
                    // a peer's archive admits this member as a REPLICA reader (its catalog and replay, nothing else)
                    try (AeronArchive archive = AeronArchive.connect(LogExtent.remoteContext(aeron, null,
                            peer.archiveEndpoint(), LogExtent.hostOf(self.archiveEndpoint()), timeoutMs,
                            cfg.peerCredentials().archiveSupplier(),
                            t -> log.accept("[ARCHIVE-TAIL] peer " + peer.id() + " archive: " + t)))) {
                        final LogExtent extent = LogExtent.byStream(archive, cm.logStreamId());
                        if (extent == null) {
                            log.accept("[ARCHIVE-TAIL] peer log starts not read: member " + peer.id()
                                    + " holds no log recording");
                            return null;
                        }
                        starts.add(extent.startPosition);
                    }
                }
            } catch (final RuntimeException e) {
                log.accept("[ARCHIVE-TAIL] peer log starts not read: " + e);
                return null;
            }
            final long[] out = new long[starts.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = starts.get(i);
            }
            log.accept("[ARCHIVE-TAIL] peer log starts " + starts);
            return out;
        };
    }
}

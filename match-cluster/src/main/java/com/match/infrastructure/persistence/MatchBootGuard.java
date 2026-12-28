// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig;
import com.openexchange.cluster.EngineLifecycle;
import com.openexchange.cluster.SocketBufferProbe;
import com.openexchange.cluster.member.MemberShadowBoot;
import com.openexchange.cluster.member.SnapshotMode;
import com.openexchange.cluster.member.SnapshotModeSettings;
import com.openexchange.cluster.shadow.ShadowFloor;
import com.openexchange.cluster.shadow.ShadowProducerSettings;
import com.openexchange.cluster.shadow.ShadowPullSettings;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The boot checks of the snapshot mode and of the log channel, before the service is built and before any Aeron
 * component launches. A setting that is refused ends the process with 78, which the units never restart; a host whose
 * kernel does not grant the log's socket buffers ends it with 1.
 *
 * <p>In shadow mode a snapshot frees no log by itself: two followers have to write the same image, and each member has
 * to be able to fetch the other's. So shadow mode is refused where that can never happen, or where a rule that protects
 * the log is switched off.</p>
 */
final class MatchBootGuard {

    /** A leader and two followers that check each other's image. */
    static final int MIN_MEMBERS = 3;
    /** The leader holds no image of its own: both followers say that they hold it before the leader frees its log. */
    static final int MIN_REMOTE_HOLDERS = 2;

    private MatchBootGuard() {
    }

    /**
     * The snapshot mode's settings, checked against the size of the cluster.
     *
     * @throws ClusterConfig.SettingRefusedException the boot is refused, with the text
     */
    static SnapshotModeSettings snapshotMode(final SnapshotModeSettings.Source source, final boolean pruneEnabled,
                                             final int members) {
        final SnapshotModeSettings settings;
        try {
            settings = MemberShadowBoot.settings(source, pruneEnabled);
        } catch (final IllegalArgumentException refused) {
            throw new ClusterConfig.SettingRefusedException(refused.getMessage());
        }
        if (settings.mode() != SnapshotMode.SHADOW) {
            return settings;
        }
        if (members < MIN_MEMBERS) {
            throw refused(members + " member(s): it needs " + MIN_MEMBERS + ", because two followers check each other's"
                    + " image. Set SNAPSHOT_MODE=off");
        }
        if (!pruneEnabled) {
            throw refused("SNAPSHOT_PRUNE_ENABLED=false: the images are written, fetched and checked by the thread that"
                    + " setting switches off");
        }
        if (settings.producerSettings().mode() != ShadowProducerSettings.Mode.EVERY_FOLLOWER) {
            throw refused("SHADOW_PRODUCER=" + settings.producerSettings().mode().text() + ": it must be "
                    + ShadowProducerSettings.Mode.EVERY_FOLLOWER.text() + ", the matching engine has no replica that"
                    + " writes the second image");
        }
        if (settings.anchorRule() != ShadowFloor.AnchorRule.TWO_PRODUCERS) {
            throw refused("SHADOW_ANCHOR_RULE: it must be two-producers, one image nobody compared frees no log");
        }
        if (!settings.leaderRemoteFloor() || settings.leaderRemoteHolders() < MIN_REMOTE_HOLDERS) {
            throw refused("SHADOW_LEADER_REMOTE_FLOOR=" + settings.leaderRemoteFloor()
                    + " SHADOW_LEADER_REMOTE_HOLDERS=" + settings.leaderRemoteHolders() + ": a leader holds no image and"
                    + " frees its log only when both followers hold one (true and at least " + MIN_REMOTE_HOLDERS
                    + ")");
        }
        if (settings.leaderRemoteHolders() > members - 1) {
            throw refused("SHADOW_LEADER_REMOTE_HOLDERS=" + settings.leaderRemoteHolders() + ": this cluster has "
                    + (members - 1) + " other members, so a leader could never free its log (at most " + (members - 1)
                    + ")");
        }
        final int sources = settings.pullSettings().enabled() ? settings.pullSettings().sources().size() : 0;
        if (sources != members - 1) {
            throw refused("SHADOW_PULL_SOURCES names " + sources + " archive(s): it must name the archive of each of the "
                    + (members - 1) + " other members");
        }
        return settings;
    }

    private static ClusterConfig.SettingRefusedException refused(final String why) {
        return new ClusterConfig.SettingRefusedException("SNAPSHOT_MODE=shadow with " + why);
    }

    /**
     * The pull sources against the members table, once the cluster configuration named it: exactly the archives of the
     * other members. An image can only be fetched from a member that writes one.
     */
    static void pullSources(final SnapshotModeSettings settings, final String ownArchiveChannel,
                            final String clusterMembers) {
        final Map<Integer, String> table = MemberShadowBoot.memberArchiveEndpoints(clusterMembers);
        final String own = MemberShadowBoot.endpointOf(ownArchiveChannel);
        try {
            MemberShadowBoot.pullSources(settings, own, table);
        } catch (final IllegalArgumentException refused) {
            throw new ClusterConfig.SettingRefusedException(refused.getMessage());
        }
        if (settings.mode() != SnapshotMode.SHADOW) {
            return;
        }
        final Set<String> others = new TreeSet<>(table.values());
        others.remove(own);
        final List<String> sources = settings.pullSettings().sources().stream()
                .map(ShadowPullSettings.Endpoint::text).toList();
        if (sources.size() != others.size() || !others.equals(new TreeSet<>(sources))) {
            throw refused("SHADOW_PULL_SOURCES=" + String.join(",", sources) + ": it must name the archives of the other"
                    + " members, each once and spelled as in the members table: " + String.join(",", others));
        }
    }

    /**
     * The peer window against the leader heartbeat timeout: the consensus module itself leaves a join without an image
     * after that timeout, and the rejoin watchdog must not be faster. The kit checks it as well, but only once the
     * consensus module runs, and a member refused there would be started again and again.
     */
    static void rejoinPeerWindow(final long windowMs, final long leaderHeartbeatTimeoutMs) {
        if (windowMs <= leaderHeartbeatTimeoutMs) {
            throw new ClusterConfig.SettingRefusedException(EngineLifecycle.REJOIN_PEER_WINDOW_ENV + "=" + windowMs
                    + ": it must be larger than the leader heartbeat timeout (" + leaderHeartbeatTimeoutMs + " ms)");
        }
    }

    /** The log channel of this process's settings, on this host's kernel. */
    static TransportConfig.LogTransport logTransport() {
        return logTransport(TransportConfig::settingFromEnv, SocketBufferProbe.SYSTEM);
    }

    /**
     * The log channel's settings, then a scratch socket that asks the kernel for both buffers. The kernel cuts a
     * request above {@code net.core.rmem_max} or {@code wmem_max} without an error, and the log would then lose frames
     * at the first burst. The limits are the kernel's own, so this also holds for the socket of an external driver on
     * this host.
     *
     * @throws ClusterConfig.SettingRefusedException a setting is refused
     * @throws IllegalStateException                 the kernel grants less than asked, or the probe could not run
     */
    static TransportConfig.LogTransport logTransport(final Function<String, String> env,
                                                     final SocketBufferProbe.Kernel kernel) {
        final TransportConfig.LogTransport log;
        try {
            log = TransportConfig.LogTransport.parse(env);
        } catch (final IllegalArgumentException refused) {
            throw new ClusterConfig.SettingRefusedException(refused.getMessage());
        }
        final SocketBufferProbe.Result rcv;
        final SocketBufferProbe.Result snd;
        try {
            rcv = granted(SocketBufferProbe.rcvbuf(kernel, new SocketBufferProbe.Request(TransportConfig.LOG_SO_RCVBUF,
                    log.soRcvbufText(), log.soRcvbuf(), SocketBufferProbe.RMEM_MAX, TransportConfig.LOG_RCV_WINDOW)));
            snd = granted(SocketBufferProbe.sndbuf(kernel, new SocketBufferProbe.Request(TransportConfig.LOG_SO_SNDBUF,
                    log.soSndbufText(), log.soSndbuf(), SocketBufferProbe.WMEM_MAX, null)));
        } catch (final java.io.IOException unverifiable) {
            throw new IllegalStateException("the log socket buffer probe could not open a scratch UDP socket: "
                    + unverifiable, unverifiable);
        }
        System.out.println("[BOOT-GUARD] log channel " + log.uri() + " " + log.windowLine() + ": " + rcv.line() + "; "
                + snd.line());
        return log;
    }

    private static SocketBufferProbe.Result granted(final SocketBufferProbe.Result result) {
        if (result.refused()) {
            throw new IllegalStateException(result.refusalText());
        }
        return result;
    }
}

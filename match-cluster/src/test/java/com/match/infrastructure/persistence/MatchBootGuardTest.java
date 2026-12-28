// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig;
import com.openexchange.cluster.SocketBufferProbe;
import com.openexchange.cluster.member.SnapshotMode;
import com.openexchange.cluster.member.SnapshotModeSettings;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** What a member refuses before it launches anything: a snapshot mode that could never free its log, and a log channel. */
public class MatchBootGuardTest {

    // ---------------------------------------------------------------------------------------- the snapshot mode

    private static final String TWO_OTHERS = "m1:9001,m2:9001";

    /** Shadow mode as three members run it, then {@code pairs}. */
    private static SnapshotModeSettings.Source shadow(final String... pairs) {
        final Map<String, String> m = new HashMap<>(Map.of("SNAPSHOT_MODE", "shadow", "SHADOW_PRODUCER",
                "every-follower", "SHADOW_LEADER_REMOTE_HOLDERS", "2", "SHADOW_PULL_SOURCES", TWO_OTHERS));
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return (env, property) -> m.get(env);
    }

    private static void refused(final String text, final SnapshotModeSettings.Source source, final boolean prune,
                                final int members) {
        final String message = assertThrows(ClusterConfig.SettingRefusedException.class,
                () -> MatchBootGuard.snapshotMode(source, prune, members)).getMessage();
        assertTrue(message, message.contains(text));
    }

    @Test
    public void unsetIsFullSnapshotsOnAnyCluster() {
        assertEquals(SnapshotMode.OFF, MatchBootGuard.snapshotMode((env, property) -> null, true, 1).mode());
        assertEquals(SnapshotMode.OFF, MatchBootGuard.snapshotMode((env, property) -> null, false, 3).mode());
        assertEquals(SnapshotMode.SHADOW, MatchBootGuard.snapshotMode(shadow(), true, 3).mode());
    }

    @Test
    public void shadowModeIsRefusedWhereNoPairCanEverVerifyOrARuleIsOff() {
        refused("it needs 3", shadow(), true, 1);
        refused("it needs 3", shadow(), true, 2);
        refused("SNAPSHOT_PRUNE_ENABLED=false", shadow(), false, 3);
        refused("SHADOW_PRODUCER=designated-follower", shadow("SHADOW_PRODUCER", "designated-follower"), true, 3);
        refused("two-producers", shadow("SHADOW_ANCHOR_RULE", "any-verified"), true, 3);
        refused("SHADOW_LEADER_REMOTE_HOLDERS=1", shadow("SHADOW_LEADER_REMOTE_HOLDERS", "1"), true, 3);
        refused("SHADOW_LEADER_REMOTE_HOLDERS=3: this cluster has 2 other members", shadow("SHADOW_LEADER_REMOTE_HOLDERS",
                "3"), true, 3);
        refused("SHADOW_LEADER_REMOTE_FLOOR=false", shadow("SHADOW_LEADER_REMOTE_FLOOR", "false"), true, 3);
        refused("names 0 archive(s)", shadow("SHADOW_PULL_SOURCES", ""), true, 3);
        refused("names 1 archive(s)", shadow("SHADOW_PULL_SOURCES", "m1:9001"), true, 3);
        refused("ShadowFloor", shadow("SHADOW_FLOOR_ENABLED", "false"), true, 3);
        refused("SNAPSHOT_MODE", shadow("SNAPSHOT_MODE", "stub"), true, 3);
    }

    /** A Match-only host's table: each member's archive is the fifth endpoint. */
    private static final String MEMBERS = "0,m0:1,m0:2,m0:3,m0:4,m0:9001|1,m1:1,m1:2,m1:3,m1:4,m1:9001"
            + "|2,m2:1,m2:2,m2:3,m2:4,m2:9001";

    private static void sources(final String sources) {
        MatchBootGuard.pullSources(MatchBootGuard.snapshotMode(shadow("SHADOW_PULL_SOURCES", sources), true, 3),
                "aeron:udp?endpoint=m0:9001", MEMBERS);
    }

    @Test
    public void thePullSourcesAreExactlyTheOtherMembers() {
        sources(TWO_OTHERS);
        sources("m2:9001,m1:9001");
        for (final String wrong : new String[] {"m1:9001,m3:9001", "m1:9001,m2:9002", "m1:9001,M2:9001"}) {
            final String message = assertThrows(wrong, ClusterConfig.SettingRefusedException.class,
                    () -> sources(wrong)).getMessage();
            assertTrue(message, message.contains("as in the members table: m1:9001,m2:9001"));
        }
        assertThrows("itself", ClusterConfig.SettingRefusedException.class, () -> sources("m0:9001,m1:9001"));
        assertThrows("one twice", ClusterConfig.SettingRefusedException.class, () -> sources("m1:9001,m1:9001"));
        MatchBootGuard.pullSources(MatchBootGuard.snapshotMode((env, property) -> null, true, 1),
                "aeron:udp?endpoint=m0:9001", null); // full snapshots fetch nothing
    }

    // ---------------------------------------------------------------------------------------- the log channel

    private static Function<String, String> env(final String... pairs) {
        final Map<String, String> m = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return m::get;
    }

    /** A kernel that grants {@code min(request, max)} for both buffers. */
    private record FakeKernel(long rmemMax, long wmemMax) implements SocketBufferProbe.Kernel {
        @Override
        public long grantedRcvbuf(final long requested) {
            return Math.min(requested, rmemMax);
        }

        @Override
        public long grantedSndbuf(final long requested) {
            return Math.min(requested, wmemMax);
        }

        @Override
        public String sysctl(final String name) {
            return Long.toString(SocketBufferProbe.RMEM_MAX.equals(name) ? rmemMax : wmemMax);
        }
    }

    @Test
    public void theLogChannelCarriesItsWindowAndTheProducerReadsItBack() {
        final TransportConfig.LogTransport log = MatchBootGuard.logTransport(env(),
                new FakeKernel(16L << 20, 16L << 20));
        assertEquals("aeron:udp?term-length=64m|rcv-wnd=16m|so-rcvbuf=16m|so-sndbuf=16m", log.uri());
        assertEquals(16L << 20, MatchShadowMode.receiverWindow(log.uri()));
        assertEquals("half the term at most", 512L * 1024,
                MatchShadowMode.receiverWindow("aeron:udp?term-length=1m"));
        assertEquals("the driver's own window", 4L << 20,
                MatchShadowMode.receiverWindow("aeron:udp?term-length=64m"));
    }

    @Test
    public void aHostThatCutsABufferIsRefusedByNameAndNotAsASetting() {
        for (final boolean receive : new boolean[] {true, false}) {
            final RuntimeException refused = assertThrows(IllegalStateException.class,
                    () -> MatchBootGuard.logTransport(env(), receive ? new FakeKernel(212_992, 16L << 20)
                            : new FakeKernel(16L << 20, 212_992)));
            assertTrue(refused.getMessage(), refused.getMessage().contains(
                    receive ? SocketBufferProbe.RMEM_MAX : SocketBufferProbe.WMEM_MAX));
            assertTrue("exit 1, the host is at fault", !(refused instanceof ClusterConfig.SettingRefusedException));
        }
        assertThrows(ClusterConfig.SettingRefusedException.class, () -> MatchBootGuard.logTransport(
                env("TRANSPORT_LOG_RCV_WINDOW", "64m"), new FakeKernel(16L << 20, 16L << 20)));
    }

    @Test
    public void windowAndBufferRefusals() {
        assertEquals("TRANSPORT_LOG_RCV_WINDOW 64m above TRANSPORT_LOG_TERM_LENGTH/2 (64m/2): Aeron would clamp it"
                + " silently", assertThrows(IllegalArgumentException.class, () -> TransportConfig.LogTransport.parse(
                env("TRANSPORT_LOG_RCV_WINDOW", "64m", "TRANSPORT_LOG_SO_RCVBUF", "64m"))).getMessage());
        // term/2 exactly is accepted
        assertEquals(32L * 1024 * 1024, TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_RCV_WINDOW", "32m",
                "TRANSPORT_LOG_SO_RCVBUF", "32m")).rcvWindow());
        assertEquals("TRANSPORT_LOG_SO_RCVBUF 8m below TRANSPORT_LOG_RCV_WINDOW 16m: Aeron refuses this inside the"
                + " follower's election (SubscriptionParams); set so-rcvbuf >= rcv-wnd", assertThrows(
                IllegalArgumentException.class, () -> TransportConfig.LogTransport.parse(env(
                        "TRANSPORT_LOG_SO_RCVBUF", "8m"))).getMessage());
        assertEquals("TRANSPORT_LOG_RCV_WINDOW 32k below 64k (65536 B)", assertThrows(IllegalArgumentException.class,
                () -> TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_RCV_WINDOW", "32k"))).getMessage());
        assertEquals(64L * 1024, TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_RCV_WINDOW", "64k"))
                .rcvWindow());
        assertEquals("TRANSPORT_LOG_SO_SNDBUF 32k outside [64k, 1g]", assertThrows(IllegalArgumentException.class,
                () -> TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_SO_SNDBUF", "32k"))).getMessage());
        assertEquals("TRANSPORT_LOG_SO_SNDBUF 2g outside [64k, 1g]", assertThrows(IllegalArgumentException.class,
                () -> TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_SO_SNDBUF", "2g"))).getMessage());
        assertEquals(1024L * 1024 * 1024, TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_SO_SNDBUF", "1g"))
                .soSndbuf());
        assertEquals("TRANSPORT_LOG_SO_RCVBUF '16 MB' is not a size (expected <n>, <n>k, <n>m or <n>g)", assertThrows(
                IllegalArgumentException.class, () -> TransportConfig.LogTransport.parse(env(
                        "TRANSPORT_LOG_SO_RCVBUF", "16 MB"))).getMessage());
    }

    /**
     * An unset window derives {@code min(16m, term / 2)}: a 16m term (what a small development host sets, with
     * no window) boots with 8m. Before the derivation the unset window was a fixed 16m and refused every 16m term.
     */
    @Test
    public void aSixteenMegTermWithNoWindowBoots() {
        final TransportConfig.LogTransport t = TransportConfig.LogTransport.parse(env(
                "TRANSPORT_LOG_TERM_LENGTH", "16m"));
        assertEquals(8L * 1024 * 1024, t.rcvWindow());
        assertEquals("8m", t.rcvWindowText());
        assertEquals("aeron:udp?term-length=16m|rcv-wnd=8m|so-rcvbuf=16m|so-sndbuf=16m", t.uri());
        // a blank value is unset
        assertEquals(8L * 1024 * 1024, TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_TERM_LENGTH", "16m",
                "TRANSPORT_LOG_RCV_WINDOW", " ")).rcvWindow());
    }

    /** The fixture's members run a 1m term: half is 512k, rendered as Aeron accepts it. */
    @Test
    public void aOneMegTermDerivesHalf() {
        final TransportConfig.LogTransport t = TransportConfig.LogTransport.parse(env(
                "TRANSPORT_LOG_TERM_LENGTH", "1m"));
        assertEquals(512L * 1024, t.rcvWindow());
        assertEquals("512k", t.rcvWindowText());
        assertEquals("aeron:udp?term-length=1m|rcv-wnd=512k|so-rcvbuf=16m|so-sndbuf=16m", t.uri());
        // 32m and 64m terms derive the 16m cap, the value they had before the derivation
        assertEquals(16L * 1024 * 1024, TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_TERM_LENGTH", "32m"))
                .rcvWindow());
        assertEquals("16m", TransportConfig.LogTransport.parse(env()).rcvWindowText());
        // half a size that is not a multiple of 2k renders in bytes (the driver refuses such a term later; the
        // rendering stays exact)
        final TransportConfig.LogTransport odd = TransportConfig.LogTransport.parse(env(
                "TRANSPORT_LOG_TERM_LENGTH", "200001"));
        assertEquals(100_000L, odd.rcvWindow());
        assertEquals("100000", odd.rcvWindowText());
        // a term below 128k cannot derive a legal window
        assertEquals("TRANSPORT_LOG_TERM_LENGTH 64k too small for a 64k receive window", assertThrows(
                IllegalArgumentException.class, () -> TransportConfig.LogTransport.parse(env(
                        "TRANSPORT_LOG_TERM_LENGTH", "64k"))).getMessage());
        assertEquals(64L * 1024, TransportConfig.LogTransport.parse(env("TRANSPORT_LOG_TERM_LENGTH", "128k"))
                .rcvWindow());
        // an explicit value is taken as given
        final TransportConfig.LogTransport set = TransportConfig.LogTransport.parse(env(
                "TRANSPORT_LOG_TERM_LENGTH", "1m", "TRANSPORT_LOG_RCV_WINDOW", "256k"));
        assertEquals(256L * 1024, set.rcvWindow());
        assertEquals("256k", set.rcvWindowText());
    }
}

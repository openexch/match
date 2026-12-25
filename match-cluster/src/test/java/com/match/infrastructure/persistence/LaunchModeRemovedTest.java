// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * S4 T8 (R-C1..R-C3): the match launch mode is gone. The old settings refuse the boot with exit 78 and one line: the
 * implementation and capacity settings by name, the old switch {@code MATCH_ENGINE_FROM_CONFIG} (any value, {@code true}
 * included) as an unknown setting; no member has engines before the first EngineConfig, and an order before it is
 * rejected on every member alike.
 */
public class LaunchModeRemovedTest {

    private static String refusal(final Map<String, String> set) {
        return ClusterConfig.removedSettingsRefusal(set::get);
    }

    @Test
    public void theOldSwitchIsAnUnknownSettingWhateverItsValue() {
        for (final String name : new String[] {"MATCH_ENGINE_FROM_CONFIG", "match.engine.from.config"}) {
            assertFalse(name + " is not an accepted name", com.match.MatchSettingNames.accepted().contains(name));
        }
        final String line = com.openexchange.cluster.UnknownSettings.refusal("match-cluster.jar",
                com.match.MatchSettingNames.ENV_PREFIXES, com.match.MatchSettingNames.PROPERTY_PREFIXES,
                com.match.MatchSettingNames.accepted(), List.of("MATCH_ENGINE_FROM_CONFIG"),
                List.of("match.engine.from.config"));
        assertTrue(line, line.contains("the environment variable MATCH_ENGINE_FROM_CONFIG and the system property"
                + " match.engine.from.config are not a setting of this process"));
        assertNull("nothing set", refusal(Map.of()));
    }

    @Test
    public void theImplementationAndCapacitySettingsAreRefusedWhenSet() {
        for (final String name : new String[] {"MATCH_ENGINE_IMPL", "match.engine.impl", "MATCH_ENGINE_BOOK_CAPACITY",
                "match.engine.book.capacity"}) {
            for (final String value : new String[] {"array", "direct", "4096", ""}) {
                assertEquals(name + "=" + value, name + " is no longer read: the implementation and the capacity come"
                        + " from the replicated EngineConfig; unset it", refusal(Map.of(name, value)));
            }
        }
    }

    /**
     * The send address of client sessions is no setting: a session carries it to the next leader, which does not hold
     * the old leader's address.
     */
    @Test
    public void aSendAddressSettingIsRefusedWhenSet() {
        for (final String name : new String[] {"TRANSPORT_INTERFACE", "transport.interface"}) {
            for (final String value : new String[] {"10.0.0.1", "10.0.0.0/24", ""}) {
                final String line = refusal(Map.of(name, value));
                assertTrue(name + "=" + value + ": " + line, line != null
                        && line.startsWith(name + " is no longer read: ") && line.contains("unset it"));
            }
        }
    }

    @Test
    public void clusterConfigCreateRefusesBeforeAnyAeronComponent() {
        System.setProperty("match.engine.impl", "direct");
        try {
            final ClusterConfig.SettingRefusedException e = assertThrows(ClusterConfig.SettingRefusedException.class,
                    () -> ClusterConfig.create(TestAuth.memberEnv(), 0, List.of("localhost"), 29_900, new AppClusteredService()));
            assertTrue(e.getMessage(), e.getMessage().startsWith("match.engine.impl is no longer read"));
        } finally {
            System.clearProperty("match.engine.impl");
        }
    }

    /** A free port whose stride-0 member block (the child's port base is this minus the endpoint offset) is free too. */
    private static int freePort() {
        return com.match.TestPorts.base() + com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET;
    }

    private static void assertProcessRefuses(final MemberProcess.Driver mode, final String name, final String value,
                                             final String text) throws Exception {
        assertProcessRefusesWithLine(mode, name, value, "Match Engine node FATAL (exit 78): " + text);
    }

    private static void assertProcessRefusesWithLine(final MemberProcess.Driver mode, final String name,
                                                     final String value, final String line) throws Exception {
        final Path work = Files.createTempDirectory("s4-t8-" + mode + "-");
        final Map<String, String> env = new HashMap<>(MemberProcess.standaloneEnv(work,
                freePort() - com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET));
        env.put(name, value);
        try (MemberProcess p = MemberProcess.launch(work, mode, MatchMemberCompat.MEMBER_COMPAT, env, List.of())) {
            final MemberProcess.Exit exit = p.awaitExit(60_000);
            final String log = p.log();
            assertEquals(mode + " " + name + "=" + value + " exit: " + log, 78, exit.code());
            assertTrue(log, log.contains(line));
            assertFalse("refused before any Aeron component: " + log, log.contains("Driver mode"));
        } finally {
            org.agrona.IoUtil.delete(work.toFile(), true);
        }
    }

    @Test
    public void aMemberProcessWithAnOldSettingExits78InBothDriverModes() throws Exception {
        for (final MemberProcess.Driver mode : MemberProcess.Driver.values()) {
            assertProcessRefusesWithLine(mode, "MATCH_ENGINE_FROM_CONFIG", "true", "FATAL: match-cluster.jar refused to"
                    + " start: the environment variable MATCH_ENGINE_FROM_CONFIG is not a setting of this process");
            assertProcessRefuses(mode, "MATCH_ENGINE_IMPL", "direct", "MATCH_ENGINE_IMPL is no longer read: the"
                    + " implementation and the capacity come from the replicated EngineConfig; unset it");
            assertProcessRefuses(mode, "TRANSPORT_INTERFACE", "127.0.0.1", "TRANSPORT_INTERFACE is no longer read: ");
        }
    }

    @Test
    public void noMemberHasEnginesBeforeTheFirstEngineConfigAndAnOrderBeforeItIsRejectedOnEveryMember()
            throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(26_800, "launch-mode-removed")) {
            h.startAll();
            h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                for (final MeClusterHarness.Member m : h.members) {
                    assertTrue("member " + m.id + " has no engines at boot", m.engine().getEngines().isEmpty());
                }
                assertTrue(MeClusterHarness.offer(forwarder, create(30_001, 0, 101, 0, 59_000, 1), 10_000) > 0);
                assertTrue("every member rejected the pre-config order", MeClusterHarness.await(forwarder,
                        () -> java.util.Arrays.stream(h.members).allMatch(m -> m.demuxer().preConfigOrderRejectCount() == 1),
                        20_000));
                for (final MeClusterHarness.Member m : h.members) {
                    assertTrue("member " + m.id + " still has no engines", m.engine().getEngines().isEmpty());
                }
                assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, 14, 1_000), 10_000) > 0);
                assertTrue(MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
                for (final MeClusterHarness.Member m : h.members) {
                    assertFalse("member " + m.id + " created its engines from the config", m.engine().getEngines().isEmpty());
                    assertEquals("member " + m.id + " rejected exactly the one order", 1,
                            m.demuxer().preConfigOrderRejectCount());
                }
            }
        }
    }

    /** The member version this test's members carry is the build's. */
    @Test
    public void theBuildsMemberVersionIsGenerationSevenLevelZero() {
        assertEquals(MemberCompat.of(7, 0), MatchMemberCompat.MEMBER_COMPAT);
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * The strict reader of CLUSTER_NODE, CLUSTER_ADDRESSES, CLUSTER_PORT_BASE and BASE_DIR: no default, no silent pick
 * between env and property.
 */
public class ClusterMembershipTest {

    /** Reads {@code env} with a valid port base and state directory unless the row gives its own. */
    private static ClusterMembership read(final Map<String, String> env, final Map<String, String> props) {
        final Map<String, String> e = new HashMap<>(env);
        if (!props.containsKey("port.base")) {
            e.putIfAbsent("CLUSTER_PORT_BASE", "9300");
        }
        e.putIfAbsent("BASE_DIR", "/var/lib/openexchange/core");
        return ClusterMembership.from(e::get, props::get);
    }

    /** Reads exactly {@code env}, nothing added. */
    private static String bareRefusal(final Map<String, String> env) {
        try {
            ClusterMembership.from(env::get, k -> null);
        } catch (final IllegalArgumentException e) {
            return e.getMessage();
        }
        fail("expected a refusal");
        return null;
    }

    private static Map<String, String> map(final String... kv) {
        final Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String refusal(final Map<String, String> env, final Map<String, String> props) {
        try {
            read(env, props);
        } catch (final IllegalArgumentException e) {
            return e.getMessage();
        }
        fail("expected a refusal");
        return null;
    }

    @Test
    public void theEnvironmentGivesTheIdAndTheHosts() {
        final ClusterMembership m = read(map("CLUSTER_NODE", "1", "CLUSTER_ADDRESSES", "10.0.0.1, 10.0.0.2,10.0.0.3"), map());
        assertEquals(1, m.nodeId());
        assertEquals(List.of("10.0.0.1", "10.0.0.2", "10.0.0.3"), m.hosts());
    }

    @Test
    public void thePropertiesAloneAreAccepted() {
        final ClusterMembership m = read(map(), map("node.id", "0", "cluster.addresses", "localhost"));
        assertEquals(0, m.nodeId());
        assertEquals(List.of("localhost"), m.hosts());
    }

    @Test
    public void anAgreeingEnvAndPropertyAreAccepted() {
        assertEquals(2, read(map("CLUSTER_NODE", "2", "CLUSTER_ADDRESSES", "a,b,c"), map("node.id", " 2 ")).nodeId());
    }

    @Test
    public void aMissingNodeIsRefusedNotDefaulted() {
        assertEquals("CLUSTER_NODE is required (this member's id)", refusal(map("CLUSTER_ADDRESSES", "localhost"), map()));
        assertEquals("CLUSTER_NODE is required (this member's id)",
                refusal(map("CLUSTER_ADDRESSES", "localhost", "CLUSTER_NODE", " "), map()));
    }

    @Test
    public void missingAddressesAreRefusedNotDefaulted() {
        assertEquals("CLUSTER_ADDRESSES is required (one host per member)", refusal(map("CLUSTER_NODE", "0"), map()));
    }

    @Test
    public void anEnvAndPropertyThatDisagreeAreRefused() {
        assertEquals("CLUSTER_NODE='0' and -Dnode.id='1' disagree; set one",
                refusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a,b"), map("node.id", "1")));
        assertEquals("CLUSTER_ADDRESSES='a,b' and -Dcluster.addresses='a,c' disagree; set one",
                refusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a,b"), map("cluster.addresses", "a,c")));
    }

    @Test
    public void aNodeThatIsNotAMemberIdIsRefused() {
        assertEquals("CLUSTER_NODE 'x' is not a member id (a non-negative integer)",
                refusal(map("CLUSTER_NODE", "x", "CLUSTER_ADDRESSES", "a"), map()));
        assertEquals("CLUSTER_NODE '-1' is not a member id (a non-negative integer)",
                refusal(map("CLUSTER_NODE", "-1", "CLUSTER_ADDRESSES", "a"), map()));
        assertEquals("CLUSTER_NODE 3 names no member: CLUSTER_ADDRESSES lists 3 hosts",
                refusal(map("CLUSTER_NODE", "3", "CLUSTER_ADDRESSES", "a,b,c"), map()));
        assertEquals("CLUSTER_NODE 1 names no member: CLUSTER_ADDRESSES lists 1 host",
                refusal(map("CLUSTER_NODE", "1", "CLUSTER_ADDRESSES", "a"), map()));
    }

    @Test
    public void thePortBaseAndStateDirectoryAreRead() {
        final ClusterMembership m = read(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a",
                "CLUSTER_PORT_BASE", " 9000 ", "BASE_DIR", "/srv/core"), map());
        assertEquals(9000, m.portBase());
        assertEquals(new java.io.File("/srv/core"), m.baseDir());
        assertEquals(9300,
                read(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a"), map("port.base", "9300")).portBase());
    }

    @Test
    public void aMissingPortBaseIsRefusedNotDefaulted() {
        assertEquals("CLUSTER_PORT_BASE is required (the first port of the member's port block)",
                bareRefusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "BASE_DIR", "/srv/core")));
        assertEquals("CLUSTER_PORT_BASE is required (the first port of the member's port block)",
                bareRefusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "CLUSTER_PORT_BASE", " ",
                        "BASE_DIR", "/srv/core")));
    }

    @Test
    public void aPortBaseOutsideItsRangeIsRefused() {
        for (final String bad : new String[]{"x", "0", "-1", "65530", "9300.0"}) {
            assertEquals("CLUSTER_PORT_BASE '" + bad + "' is not a port base (an integer in 1..65529)",
                    refusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "CLUSTER_PORT_BASE", bad), map()));
        }
        assertEquals(65_529, read(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "CLUSTER_PORT_BASE", "65529"),
                map()).portBase());
        assertEquals("CLUSTER_PORT_BASE='9300' and -Dport.base='9000' disagree; set one",
                refusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "CLUSTER_PORT_BASE", "9300"),
                        map("port.base", "9000")));
    }

    @Test
    public void aMissingOrRelativeStateDirectoryIsRefusedNotDefaulted() {
        assertEquals("BASE_DIR is required (the state directory, on disk)",
                bareRefusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "CLUSTER_PORT_BASE", "9300")));
        assertEquals("BASE_DIR 'core-node0' is not an absolute path",
                refusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a", "BASE_DIR", "core-node0"), map()));
    }

    @Test
    public void aRequiredHostOrPortOfAProcessThatIsNotAMemberIsRefusedNotDefaulted() {
        assertEquals("EGRESS_HOST is required (the egress address)", refusalOf(() -> ClusterMembership.required(
                map()::get, map()::get, "EGRESS_HOST", "egress.host", "the egress address")));
        assertEquals("10.0.0.9", ClusterMembership.required(map("EGRESS_HOST", "10.0.0.9")::get, map()::get,
                "EGRESS_HOST", "egress.host", "the egress address"));
        assertEquals("EGRESS_PORT is required (the egress port)", refusalOf(() -> ClusterMembership.port(
                map()::get, map()::get, "EGRESS_PORT", "egress.port", "the egress port")));
        for (final String bad : new String[]{"x", "0", "65536"}) {
            assertEquals("EGRESS_PORT '" + bad + "' is not a port (an integer in 1..65535)",
                    refusalOf(() -> ClusterMembership.port(map("EGRESS_PORT", bad)::get, map()::get, "EGRESS_PORT",
                            "egress.port", "the egress port")));
        }
        assertEquals(9091, ClusterMembership.port(map("EGRESS_PORT", "9091")::get, map()::get, "EGRESS_PORT",
                "egress.port", "the egress port"));
        assertEquals("[CLUSTER-MEMBERSHIP] REFUSED EGRESS_PORT is required (the egress port)",
                lineOf(() -> ClusterMembership.port(map()::get, map()::get, "EGRESS_PORT", "egress.port",
                        "the egress port")));
    }

    @Test
    public void aRequiredNumberNameOrIdListIsRefusedNotDefaulted() {
        assertEquals("BACKUP_INTERVAL_SEC is required (seconds between backup queries)",
                refusalOf(() -> ClusterMembership.integer(map()::get, map()::get, "BACKUP_INTERVAL_SEC",
                        "backup.interval.sec", "seconds between backup queries", 1, 86_400)));
        for (final String bad : new String[]{"0", "86401", "1.5", "x"}) {
            assertEquals("BACKUP_INTERVAL_SEC '" + bad + "' is not an integer in 1..86400",
                    refusalOf(() -> ClusterMembership.integer(map("BACKUP_INTERVAL_SEC", bad)::get, map()::get,
                            "BACKUP_INTERVAL_SEC", "backup.interval.sec", "seconds", 1, 86_400)));
        }
        assertEquals(60, ClusterMembership.integer(map()::get, map("backup.interval.sec", "60")::get,
                "BACKUP_INTERVAL_SEC", "backup.interval.sec", "seconds", 1, 86_400));
        assertEquals(0, ClusterMembership.integer(map("BACKUP_STALL_EXIT_SEC", "0")::get, map()::get,
                "BACKUP_STALL_EXIT_SEC", "backup.stall.exit.sec", "seconds", 0, 86_400));

        assertEquals("GATEWAY_TYPE is required (the gateway's name)", refusalOf(() -> ClusterMembership.name(
                map()::get, map()::get, "GATEWAY_TYPE", null, "the gateway's name")));
        assertEquals("GATEWAY_TYPE '../x' is not a name (lower-case letters, digits and '-')",
                refusalOf(() -> ClusterMembership.name(map("GATEWAY_TYPE", "../x")::get, map()::get, "GATEWAY_TYPE",
                        null, "the gateway's name")));
        assertEquals("market-2", ClusterMembership.name(map("GATEWAY_TYPE", "market-2")::get, map()::get,
                "GATEWAY_TYPE", null, "the gateway's name"));

        assertEquals("MARKET_EDGE_MARKETS is required (the markets)", refusalOf(() -> ClusterMembership.ids(
                map()::get, map()::get, "MARKET_EDGE_MARKETS", null, "the markets")));
        for (final String bad : new String[]{"1,,2", "0", "1,x", ","}) {
            assertEquals("MARKET_EDGE_MARKETS '" + bad + "' is not a list of ids (comma-separated integers >= 1)",
                    refusalOf(() -> ClusterMembership.ids(map("MARKET_EDGE_MARKETS", bad)::get, map()::get,
                            "MARKET_EDGE_MARKETS", null, "the markets")));
        }
        org.junit.Assert.assertArrayEquals(new int[]{1, 2, 5}, ClusterMembership.ids(
                map("MARKET_EDGE_MARKETS", "1, 2,5")::get, map()::get, "MARKET_EDGE_MARKETS", null, "the markets"));
    }

    private static String refusalOf(final Runnable r) {
        try {
            r.run();
        } catch (final IllegalArgumentException e) {
            return e.getMessage();
        }
        fail("expected a refusal");
        return null;
    }

    private static String lineOf(final Runnable r) {
        try {
            r.run();
        } catch (final ClusterMembership.Refused e) {
            assertEquals(78, e.exitCode());
            return e.line();
        }
        fail("expected a refusal");
        return null;
    }

    @Test
    public void anEmptyHostEntryIsRefused() {
        assertEquals("CLUSTER_ADDRESSES has an empty entry: 'a,,c'",
                refusal(map("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "a,,c"), map()));
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.EngineConfigState;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Three real members write {@code config-status.json} in their cluster directories: nothing before the genesis;
 * after the genesis EngineConfig every member's file carries the replicated config and the same entry (log
 * position, cluster time); order traffic writes nothing; a BUMP rewrites it; a member restarted from a snapshot
 * writes it from the loaded config. One member's disk fails throughout: it counts the failures, and its journal and
 * snapshot state stay equal to the other members'.
 */
public class ConfigStatusFileClusterTest {

    private static final int PORT_BASE = 28_000;
    private static final int FAULTY = 2;

    private static Path statusFile(final MeClusterHarness.Member m) {
        return new File(new File(m.baseDir(), ClusterConfig.CLUSTER_SUB_DIR), ConfigStatusWriter.FILE_NAME).toPath();
    }

    private static String read(final MeClusterHarness.Member m) throws IOException {
        return new String(Files.readAllBytes(statusFile(m)), StandardCharsets.UTF_8);
    }

    private static long writes(final MeClusterHarness.Member m) {
        return m.service.configStatusWriter().writeCount();
    }

    private static long failures(final MeClusterHarness.Member m) {
        return m.service.configStatusWriter().failureCount();
    }

    private static String field(final String json, final String key) {
        final Matcher matcher = Pattern.compile("\"" + key + "\":(null|\"[^\"]*\"|-?[0-9]+)").matcher(json);
        if (!matcher.find()) {
            throw new AssertionError("no " + key + " in " + json);
        }
        return matcher.group(1);
    }

    /** The replicated part of the file, rendered here from the member's recorded config field by field. */
    private static String expectedReplicated(final EngineConfigState c) {
        final StringBuilder sb = new StringBuilder()
                .append("\"genesisId\":").append(c.genesisId > (1L << 53) ? "\"" + c.genesisId + "\"" : c.genesisId)
                .append(",\"configVersion\":").append(c.configVersion)
                .append(",\"impl\":\"").append(c.impl).append('"')
                .append(",\"bookCapacity\":").append(c.bookCapacity)
                .append(",\"maxMatchesPerOrder\":").append(c.maxMatchesPerOrder)
                .append(",\"maxOrdersPerLevel\":").append(c.maxOrdersPerLevel)
                .append(",\"behaviorVersion\":").append(c.behaviorVersion)
                .append(",\"commandLedgerCapacity\":").append(c.commandLedgerCapacity)
                .append(",\"maxWireVersion\":").append(c.maxWireVersion)
                .append(",\"markets\":[");
        for (int i = 0; i < c.markets.length; i++) {
            final EngineConfigState.MarketDef m = c.markets[i];
            sb.append(i == 0 ? "" : ",").append("{\"marketId\":").append(m.marketId)
                    .append(",\"symbol\":\"").append(m.symbol).append('"')
                    .append(",\"tickSize\":").append(m.tickSize)
                    .append(",\"minPrice\":").append(m.minPrice)
                    .append(",\"maxPrice\":").append(m.maxPrice).append('}');
        }
        return sb.append("]}").toString();
    }

    /** The file without its member-local keys (member, build, entry and write time), in file order. */
    private static String replicated(final String json) {
        return json.trim()
                .replaceFirst("^\\{\"format\":\"oe-config-status/1\",\"engine\":\"match\",\"member\":[0-9]+,"
                        + "\"build\":\"[^\"]*\",", "")
                .replaceFirst(",\"appliedAt\":(null|[0-9]+),\"logPosition\":(null|[0-9]+),\"writtenAt\":[0-9]+", "");
    }

    private static void assertFileIsTheRecordedConfig(final MeClusterHarness.Member m) throws IOException {
        final String json = read(m);
        assertTrue("member " + m.id + " format: " + json, json.startsWith("{\"format\":\"oe-config-status/1\","
                + "\"engine\":\"match\",\"member\":" + m.id + ","));
        assertEquals("member " + m.id + " file = its replicated config",
                expectedReplicated(m.engine().getEngineConfig()), replicated(json));
    }

    private static boolean awaitWrites(final MeClusterHarness h, final AeronCluster client, final long n,
                                       final MeClusterHarness.Member... members) {
        return MeClusterHarness.await(client, () -> {
            for (MeClusterHarness.Member m : members) {
                if (m.id == FAULTY ? failures(m) < n : writes(m) < n) {
                    return false;
                }
            }
            return true;
        }, 20_000);
    }

    @Test
    public void everyMemberWritesTheAppliedConfigAndOnlyWhenTheConfigChanges() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "config-status")) {
            h.beforeLaunch = (m, s) -> {
                if (m.id == FAULTY) {
                    s.configStatusSink = (dir, bytes) -> {
                        throw new IOException("No space left on device (injected)");
                    };
                }
            };
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                for (MeClusterHarness.Member m : h.members) {
                    assertFalse("member " + m.id + " writes nothing before the genesis", Files.exists(statusFile(m)));
                    assertEquals(0, writes(m));
                }

                // The genesis: every member writes the config it recorded, at the same entry.
                assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, 13, 1_000), 10_000) > 0);
                assertTrue("every member handled the genesis", awaitWrites(h, admin, 1, h.members));
                String genesisPosition = null;
                String genesisTime = null;
                for (MeClusterHarness.Member m : h.members) {
                    if (m.id == FAULTY) {
                        continue;
                    }
                    assertEquals(1, writes(m));
                    assertFileIsTheRecordedConfig(m);
                    final String json = read(m);
                    assertEquals("\"1311768467463790321\"", field(json, "genesisId"));
                    assertEquals("1", field(json, "configVersion"));
                    if (genesisPosition == null) {
                        genesisPosition = field(json, "logPosition");
                        genesisTime = field(json, "appliedAt");
                    }
                    assertEquals("same entry on every member", genesisPosition, field(json, "logPosition"));
                    assertEquals("same entry time on every member", genesisTime, field(json, "appliedAt"));
                }
                assertTrue("a real entry: " + genesisPosition, Long.parseLong(genesisPosition) > 0);
                assertTrue("a real cluster time: " + genesisTime, Long.parseLong(genesisTime) > 0);
                final MeClusterHarness.Member faulty = h.members[FAULTY];
                assertEquals("the failing disk is counted", 1, failures(faulty));
                assertEquals(0, writes(faulty));
                assertFalse(Files.exists(statusFile(faulty)));
                assertTrue("on /metrics", faulty.metrics().contains("match_config_status_write_failures_total 1\n"));
                assertTrue("the faulty member applied the genesis", faulty.engine().configured());

                // Order traffic writes nothing.
                final byte[][] before = new byte[h.members.length][];
                for (MeClusterHarness.Member m : h.members) {
                    before[m.id] = m.id == FAULTY ? null : Files.readAllBytes(statusFile(m));
                }
                for (int i = 0; i < 16; i++) {
                    assertTrue(MeClusterHarness.offer(forwarder,
                            create(1_001 + i, 0, 100 + i, i % 2, 59_000 + (i % 3) * 10, 1 + i % 2), 10_000) > 0);
                }
                assertTrue("every member journaled the orders", h.awaitQuiescence(forwarder, 30_000));
                MeClusterHarness.await(admin, () -> false, 300); // the writer's idle period, several times over
                for (MeClusterHarness.Member m : h.members) {
                    assertEquals("member " + m.id + ": no write on orders", m.id == FAULTY ? 0 : 1, writes(m));
                    assertEquals("member " + m.id + ": no attempt on orders", m.id == FAULTY ? 1 : 0, failures(m));
                    if (m.id != FAULTY) {
                        assertArrayEquals("member " + m.id + ": file unchanged by orders", before[m.id],
                                Files.readAllBytes(statusFile(m)));
                    }
                }

                // A BUMP (configVersion 2) rewrites the file on every member.
                assertTrue(MeClusterHarness.offer(admin, engineConfig(2, 2, G, 13, 1_000), 10_000) > 0);
                assertTrue("every member handled the bump", awaitWrites(h, admin, 2, h.members));
                String bumpPosition = null;
                for (MeClusterHarness.Member m : h.members) {
                    if (m.id == FAULTY) {
                        assertEquals(2, failures(m));
                        continue;
                    }
                    assertFileIsTheRecordedConfig(m);
                    final String json = read(m);
                    assertEquals("2", field(json, "configVersion"));
                    bumpPosition = bumpPosition == null ? field(json, "logPosition") : bumpPosition;
                    assertEquals("same entry on every member", bumpPosition, field(json, "logPosition"));
                }
                assertTrue("a later entry", Long.parseLong(bumpPosition) > Long.parseLong(genesisPosition));

                // The failing disk changed nothing in the cluster: one snapshot state on every member.
                h.snapshot(leader, admin);
                final long[][] series = h.awaitSnapshotSeries(admin, -1, 30_000);
                for (MeClusterHarness.Member m : h.members) {
                    assertNotNull("member " + m.id + " snapshotted", series[m.id]);
                    assertArrayEquals("member " + m.id + " has member 0's snapshot {position, hash}",
                            series[0], series[m.id]);
                }
                assertTrue("a known hash", series[0][1] >= 0);
                assertEquals("equal journals on every member", 0, h.unionMismatches.get());

                // A member restarted from the snapshot writes the loaded config (its file removed while it is down).
                MeClusterHarness.Member follower = null;
                for (MeClusterHarness.Member m : h.members) {
                    if (m != leader && m.id != FAULTY) {
                        follower = m;
                        break;
                    }
                }
                final MeClusterHarness.Member restarted = follower;
                restarted.close();
                Files.delete(statusFile(restarted));
                restarted.start();
                assertTrue("member " + restarted.id + " joined", h.awaitJoined(restarted, leader, admin, 30_000));
                assertTrue("written after the snapshot load", MeClusterHarness.await(admin,
                        () -> Files.exists(statusFile(restarted)), 10_000));
                assertEquals("one write: the snapshot load (no EngineConfig after the snapshot)", 1,
                        writes(restarted));
                assertFileIsTheRecordedConfig(restarted);
                final String loaded = read(restarted);
                assertEquals("2", field(loaded, "configVersion"));
                assertEquals("a snapshot does not carry the applying entry", "null", field(loaded, "logPosition"));
                assertEquals("null", field(loaded, "appliedAt"));
            }
        }
    }
}

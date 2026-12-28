// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.EngineConfigState;
import com.match.domain.FixedPoint;
import com.match.infrastructure.PreparedMarketHash;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.addMarket;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.BehaviourTwoLog.prepareMarket;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.createOn;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Three real members, one down while a market is prepared and added: the two others serve it from the entry on, the
 * third applies both commands from the log when it comes back, every journal and snapshot is equal, and a member restored from the snapshot serves
 * the market too.
 */
public class AddMarketClusterTest {

    private static final int PORT_BASE = 28_600;

    private static boolean metric(MeClusterHarness.Member m, String line) {
        return m.metrics().contains("\n" + line + "\n");
    }

    private static boolean showsConfig(MeClusterHarness.Member m, long version) {
        return metric(m, "match_engine_effective_config_version " + version)
                && metric(m, "match_engine_effective_config_hash "
                        + Long.toUnsignedString(m.engine().getEngineConfig().canonicalHash()));
    }

    private static boolean statusNames(MeClusterHarness.Member m, String text) {
        final Path file = new File(new File(m.baseDir(), ClusterConfig.CLUSTER_SUB_DIR), ConfigStatusWriter.FILE_NAME)
                .toPath();
        try {
            return Files.exists(file) && Files.readString(file).contains(text);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static int bids(MeClusterHarness.Member m) {
        final var book = m.engine().getEngine(2);
        return book == null ? -1 : book.getBidOrders().length / 4;
    }

    private static void offer(AeronCluster client, byte[] frame) {
        assertTrue(MeClusterHarness.offer(client, frame, 10_000) > 0);
    }

    @Test
    public void aMarketIsAddedToARunningCluster() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "add-market")) {
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN);
                 AeronCluster forwarder = h.connect(ClusterSessionClass.FORWARDER)) {
                offer(admin, engineConfig(1, 2, G, 15, 1_000));
                assertTrue(MeClusterHarness.await(admin, () -> {
                    for (MeClusterHarness.Member m : h.members) {
                        if (!m.engine().configured()) {
                            return false;
                        }
                    }
                    return true;
                }, 20_000));
                assertTrue(MeClusterHarness.await(admin, () -> showsConfig(leader, 1), 20_000));
                offer(forwarder, createOn(1, 1, 0, 100, 0, 59_000, 1));
                offer(forwarder, createOn(2, 2, 0, 100, 0, 59_000, 1)); // no such market yet
                assertTrue(h.awaitQuiescence(forwarder, 30_000));

                final MeClusterHarness.Member down = h.members[leader.id == 0 ? 1 : 0];
                final MeClusterHarness.Member up = h.members[3 - leader.id - down.id];
                down.close();

                offer(forwarder, addMarket(G, 1, 2, "NEW")); // not an ADMIN session
                offer(admin, prepareMarket(addMarket(G, 1, 2, "NEW")));
                final String hash = Long.toUnsignedString(PreparedMarketHash.of(G, 1, 2, "NEW",
                        FixedPoint.fromDouble(50_000.0), FixedPoint.fromDouble(150_000.0), FixedPoint.fromDouble(1.0)));
                for (MeClusterHarness.Member m : new MeClusterHarness.Member[]{leader, up}) {
                    assertTrue("prepared on member " + m.id, MeClusterHarness.await(admin,
                            () -> metric(m, "match_listing_prepared_market 2")
                                    && metric(m, "match_listing_prepared_hash " + hash)
                                    && metric(m, "match_listing_prepare_attempts_total 1"), 20_000));
                    assertTrue("nothing is added", showsConfig(m, 1));
                    assertNull(m.engine().getEngine(2));
                }
                offer(admin, addMarket(G, 1, 2, "NEW"));
                offer(admin, addMarket(G, 1, 2, "NEW"));
                for (MeClusterHarness.Member m : new MeClusterHarness.Member[]{leader, up}) {
                    assertTrue("member " + m.id, MeClusterHarness.await(admin,
                            () -> metric(m, "match_add_market_accepted_total 1")
                                    && metric(m, "match_add_market_duplicates_total 1")
                                    && metric(m, "match_ingress_unauthorized_total 1")
                                    && metric(m, "match_listing_prepared_market 0")
                                    && showsConfig(m, 2)
                                    && statusNames(m, "\"configVersion\":2")
                                    && statusNames(m, "\"symbol\":\"NEW\""), 20_000));
                }
                offer(forwarder, createOn(2, 3, 0, 100, 0, 59_000, 3));
                offer(forwarder, createOn(2, 4, 0, 101, 1, 59_000, 1));
                assertTrue(MeClusterHarness.await(admin, () -> bids(leader) == 1 && bids(up) == 1, 20_000));

                down.start();
                assertTrue(h.awaitJoined(down, leader, admin, 30_000));
                assertTrue("applied from the log", MeClusterHarness.await(admin,
                        () -> metric(down, "match_add_market_accepted_total 1")
                                && statusNames(down, "\"symbol\":\"NEW\"") && bids(down) == 1, 20_000));

                h.snapshot(leader, admin);
                final long[][] series = h.awaitSnapshotSeries(admin, -1, 30_000);
                for (MeClusterHarness.Member m : h.members) {
                    assertNotNull("member " + m.id, series[m.id]);
                    assertArrayEquals("member " + m.id + " {position, hash}", series[0], series[m.id]);
                }

                up.close();
                up.start();
                assertTrue(h.awaitJoined(up, leader, admin, 30_000));
                final EngineConfigState restored = up.engine().getEngineConfig();
                assertEquals(2, restored.configVersion);
                assertEquals(2, restored.markets.length);
                assertTrue("the restored version and hash", showsConfig(up, 2));
                assertTrue("from the image, not from the log", metric(up, "match_add_market_accepted_total 0"));
                offer(forwarder, createOn(2, 5, 0, 101, 1, 59_000, 2));
                assertTrue("the rest of the bid is taken on every member", MeClusterHarness.await(admin,
                        () -> bids(h.members[0]) == 0 && bids(h.members[1]) == 0 && bids(h.members[2]) == 0, 20_000));
                assertTrue(h.awaitQuiescence(forwarder, 30_000));
                assertEquals("equal journals on every member", 0, h.unionMismatches.get());
                assertEquals("one record 6", 1, h.union.values().stream()
                        .filter(f -> MeClusterHarness.templateId(f) == 6).count());
                assertNull(up.engine().getEngine(3));
            }
        }
    }
}

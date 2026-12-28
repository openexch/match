// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine;
import org.junit.Test;

import static org.junit.Assert.*;

/** match#33: Prometheus rendering from plain-long node metrics. */
public class NodeMetricsServerTest {

    @Test
    public void rendersCountersGaugesRoleAndHistogram() {
        NodeMetrics metrics = new NodeMetrics();
        metrics.setMemberId(1);
        metrics.setRole(2); // leader
        metrics.recordOrderLatency(3_000);       // ~2^11-12 ns bucket
        metrics.recordOrderLatency(3_000_000);   // ~2^21-22 ns bucket
        metrics.publish();

        NodeMetricsServer server = new NodeMetricsServer(metrics)
                .counter("match_orders_submitted_total", "Orders admitted", () -> 42)
                .gauge("match_client_sessions", "Connected sessions", () -> 7);

        String out = server.render();
        assertTrue(out.contains("match_orders_submitted_total 42"));
        assertTrue(out.contains("# TYPE match_orders_submitted_total counter"));
        assertTrue(out.contains("match_client_sessions 7"));
        assertTrue(out.contains("match_cluster_role 2"));
        assertTrue(out.contains("match_member_id 1"));
        assertTrue(out.contains("match_snapshot_age_seconds -1"));
        assertTrue(out.contains("match_order_latency_seconds_count 2"));
        assertTrue(out.contains("match_order_latency_seconds_bucket{le=\"+Inf\"} 2"));
        // Cumulative buckets: the 3us sample must be counted at every le >= its bucket.
        assertTrue("expected a mid-range bucket containing only the first sample",
                out.contains("match_order_latency_seconds_bucket{le=\"6.5536E-5\"} 1"));
    }

    /** The time belongs to the change of role: on the leader, when it was elected. */
    @Test
    public void rendersWhenThePresentRoleWasTaken() {
        NodeMetrics metrics = new NodeMetrics();
        NodeMetricsServer server = new NodeMetricsServer(metrics);
        assertTrue(server.render(), server.render().contains("\nmatch_cluster_role_since_ms -1\n"));
        metrics.setRole(0, 1_000L);
        metrics.setRole(2, 1_798_000_000_123L);
        metrics.setRole(2, 1_798_000_009_999L); // told again: the same leadership
        String out = server.render();
        assertTrue(out, out.contains("# TYPE match_cluster_role_since_ms gauge\n"));
        assertTrue(out, out.contains("\nmatch_cluster_role_since_ms 1798000000123\n"));
        metrics.setRole(0, 1_798_000_010_000L);
        metrics.setRole(2, 1_798_000_020_000L); // elected again in the next term
        assertTrue(server.render().contains("\nmatch_cluster_role_since_ms 1798000020000\n"));
    }

    /** The three parts of the last snapshot as the service thread timed them: -1 before one, seconds after. */
    @Test
    public void rendersTheLastSnapshotsTimings() {
        NodeMetrics metrics = new NodeMetrics();
        NodeMetricsServer server = new NodeMetricsServer(metrics);
        String before = server.render();
        assertTrue(before, before.contains("match_snapshot_last_serialize_seconds -1\n"));
        assertTrue(before, before.contains("match_snapshot_last_offer_seconds -1\n"));
        assertTrue(before, before.contains("match_snapshot_last_record_seconds -1\n"));
        assertTrue(before, before.contains("# TYPE match_snapshot_last_serialize_seconds gauge\n"));

        assertTrue(server.render().contains("\nmatch_snapshot_max_journal_wait_seconds -1\n"));
        metrics.stampSnapshotJournalWait(4_000_000L);
        metrics.stampSnapshotJournalWait(1_000_000L);
        assertTrue(server.render().contains("\nmatch_snapshot_last_journal_wait_seconds 0.001\n"));
        assertTrue(server.render().contains("\nmatch_snapshot_max_journal_wait_seconds 0.004\n"));
        metrics.stampSnapshotTimings(1_250_000_000L, 40_000_000L, 3_000_000L);
        String after = server.render();
        assertTrue(after, after.contains("match_snapshot_last_serialize_seconds 1.25\n"));
        assertTrue(after, after.contains("match_snapshot_last_offer_seconds 0.04\n"));
        assertTrue(after, after.contains("match_snapshot_last_record_seconds 0.003\n"));
    }

    @Test
    public void histogramBucketsSaturateAtEnds() {
        NodeMetrics metrics = new NodeMetrics();
        metrics.recordOrderLatency(1);                    // below first bucket → clamps to idx 0
        metrics.recordOrderLatency(Long.MAX_VALUE / 4);   // beyond last → clamps to overflow
        metrics.publish();

        String out = new NodeMetricsServer(metrics).render();
        assertTrue(out.contains("match_order_latency_seconds_count 2"));
        assertTrue(out.contains("_bucket{le=\"+Inf\"} 2"));
    }

    @Test
    public void samplingIsOneInSixteen() {
        NodeMetrics metrics = new NodeMetrics();
        int sampled = 0;
        for (int i = 0; i < 160; i++) {
            if (metrics.shouldSample()) sampled++;
        }
        assertEquals(10, sampled);
    }

    /**
     * #224: the effective engine-creation gauges render from the published config. The
     * hash gauge renders UNSIGNED so cloud-console's Go side can strconv.ParseUint it.
     */
    @Test
    public void effectiveEngineConfigGaugesRender() {
        // Fresh accept: engines created FROM the config, which becomes the recorded truth —
        // the gauges must then publish exactly its values (test-vector config, hash pinned in
        // EngineConfigCanonicalHashTest).
        final Engine engine = Engine.deferredUntilConfig();
        EngineConfigStateMachine sm = new EngineConfigStateMachine(engine,
                () -> fail("failFast must not fire here"), null);
        sm.onEngineConfig(com.match.application.engine.TestEngines.config(7, EngineConfigState.IMPL_ARRAY, 4096, 100, 0,
                new EngineConfigState.MarketDef[]{
                        new EngineConfigState.MarketDef(42, "ZZZ-USD", 1_000_000_000L, 2_000_000_000L, 1_000_000L),
                        new EngineConfigState.MarketDef(7, "AAA-USD", 500_000_000L, 1_500_000_000L, 500_000L),
                }));

        NodeMetrics metrics = new NodeMetrics();
        metrics.engineConfig(engine.getEngineConfig(), engine.ledgerV2());
        metrics.publish();
        String out = new NodeMetricsServer(metrics).render();

        assertTrue(out.contains("match_engine_effective_book_capacity 4096"));
        assertTrue(out.contains("match_engine_effective_max_matches_per_order 100"));
        assertTrue(out.contains("match_engine_effective_max_orders_per_level 0"));
        assertTrue(out.contains("match_engine_effective_impl 0"));
        assertTrue(out.contains("match_command_ledger_capacity " + com.match.application.engine.TestEngines
                .LEDGER_CAPACITY + "\n"));
        assertTrue(out.contains("match_engine_effective_config_hash 251824785580910312"));
        assertTrue(out.contains("match_engine_effective_config_version 7\n"));
        assertTrue(out.contains("# TYPE match_engine_effective_config_version gauge"));
        assertTrue(out.contains("# TYPE match_engine_effective_config_hash gauge"));
    }

    /** #224: before any config in config mode there are no effective values — sentinels render. */
    @Test
    public void effectiveEngineConfigGaugesRenderSentinelsPreConfig() {
        NodeMetrics metrics = new NodeMetrics();
        metrics.publish();
        String out = new NodeMetricsServer(metrics).render();

        assertTrue(out.contains("match_engine_effective_book_capacity -1"));
        assertTrue(out.contains("match_engine_effective_impl -1"));
        assertTrue(out.contains("match_engine_effective_config_hash 0\n"));
        assertTrue(out.contains("match_engine_effective_config_version 0\n"));
    }

    private static EngineConfigState configOf(long version) {
        return com.match.application.engine.TestEngines.config(version, EngineConfigState.IMPL_ARRAY, 4096, 100, 0,
                new EngineConfigState.MarketDef[]{new EngineConfigState.MarketDef(1, "V" + version, 1, 100, 1)});
    }

    /** #224: the hash is unsigned text: a config whose hash has the high bit shows no sign. */
    @Test
    public void theConfigHashRendersUnsigned() {
        long version = 1;
        while (configOf(version).canonicalHash() >= 0) {
            version++;
        }
        final NodeMetrics metrics = new NodeMetrics();
        metrics.engineConfig(configOf(version), null);
        final String out = new NodeMetricsServer(metrics).render();
        assertEquals(Long.toUnsignedString(configOf(version).canonicalHash()),
                series(out, "match_engine_effective_config_hash"));
        assertFalse(out.contains("match_engine_effective_config_hash -"));
    }

    /** While the config changes under the scraper, a page shows the hash, the limits and the ledger of its version. */
    @Test
    public void everythingOfTheConfigOnAPageIsOfOneVersion() throws Exception {
        final EngineConfigState[] configs = new EngineConfigState[64];
        final com.match.application.engine.DurableCommandLedgerV2[] ledgers =
                new com.match.application.engine.DurableCommandLedgerV2[configs.length];
        final String[] hashes = new String[configs.length];
        for (int i = 0; i < configs.length; i++) {
            configs[i] = com.match.application.engine.TestEngines.config(i + 1, EngineConfigState.IMPL_ARRAY, 1_024 + i,
                    100 + i, 0, configOf(i + 1).markets);
            ledgers[i] = new com.match.application.engine.DurableCommandLedgerV2(1_000 + i);
            hashes[i] = Long.toUnsignedString(configs[i].canonicalHash());
        }
        final NodeMetrics metrics = new NodeMetrics();
        metrics.engineConfig(configs[0], ledgers[0]);
        final java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        final Thread writer = new Thread(() -> {
            for (int i = 0; !stop.get(); i++) {
                metrics.engineConfig(configs[i % configs.length], ledgers[i % configs.length]);
            }
        });
        writer.start();
        try {
            final NodeMetricsServer server = new NodeMetricsServer(metrics);
            final java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < 5_000; i++) {
                final String out = server.render();
                final String version = series(out, "match_engine_effective_config_version");
                seen.add(version);
                final int of = Integer.parseInt(version) - 1;
                assertEquals("hash of version " + version, hashes[of],
                        series(out, "match_engine_effective_config_hash"));
                assertEquals("" + (1_024 + of), series(out, "match_engine_effective_book_capacity"));
                assertEquals("" + (100 + of), series(out, "match_engine_effective_max_matches_per_order"));
                assertEquals("" + (1_000 + of), series(out, "match_command_ledger_capacity"));
                assertEquals("" + (1_000 + of), series(out, "match_resting_orders_limit"));
            }
            assertTrue("the config did change under the scraper", seen.size() > 1);
        } finally {
            stop.set(true);
            writer.join(5_000);
        }
    }

    /** The value of a series line {@code name value}, or null when the series is absent. */
    private static String series(String body, String name) {
        for (String line : body.split("\n")) {
            if (line.startsWith(name + " ")) {
                return line.substring(name.length() + 1);
            }
        }
        return null;
    }

    @Test
    public void snapshotPositionIsMinusOneAndTheHashIsOmittedBeforeAnySnapshot() {
        String out = new NodeMetricsServer(new NodeMetrics()).render();
        assertEquals("never snapshotted", "-1", series(out, "match_snapshot_last_log_position"));
        assertNull("an unknown hash is omitted, never rendered as a value three nodes could agree on",
                series(out, "match_snapshot_state_hash"));
        assertFalse(out.contains("match_snapshot_state_hash"));
    }

    @Test
    public void snapshotStateRendersThePositionAndTheUnsignedHashOfOneStamp() {
        NodeMetrics metrics = new NodeMetrics();
        metrics.stampSnapshotState(1_048_576L, 0xFFFF_FFFEL);
        String out = new NodeMetricsServer(metrics).render();
        assertEquals("1048576", series(out, "match_snapshot_last_log_position"));
        assertEquals("unsigned decimal, never a minus sign", "4294967294", series(out, "match_snapshot_state_hash"));
        assertTrue(out.contains("# TYPE match_snapshot_state_hash gauge"));
        assertTrue(out.contains("# TYPE match_snapshot_last_log_position gauge"));
    }

    @Test
    public void aStampWithoutAHashShowsThePositionAndOmitsTheHash() {
        NodeMetrics metrics = new NodeMetrics();
        metrics.stampSnapshotState(4_096L, 7L);
        metrics.stampSnapshotState(8_192L, NodeMetrics.UNKNOWN_HASH);
        String out = new NodeMetricsServer(metrics).render();
        assertEquals("8192", series(out, "match_snapshot_last_log_position"));
        assertNull("the earlier hash is not paired with the new position", series(out, "match_snapshot_state_hash"));
    }

    @Test
    public void aHashOutsideTheUnsigned32BitRangeIsRefused() {
        NodeMetrics metrics = new NodeMetrics();
        assertThrows(IllegalArgumentException.class, () -> metrics.stampSnapshotState(1L, 0x1_0000_0000L));
        assertThrows(IllegalArgumentException.class, () -> metrics.stampSnapshotState(1L, -2L));
    }

    @Test
    public void aScrapeNeverPairsAPositionWithAnotherStampsHash() throws Exception {
        // The writer stamps (p, p) pairs; every render must show a position and a hash from the same stamp.
        NodeMetrics metrics = new NodeMetrics();
        NodeMetricsServer server = new NodeMetricsServer(metrics);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread writer = new Thread(() -> {
            long p = 1;
            while (!stop.get()) {
                metrics.stampSnapshotState(p, p & NodeMetrics.MAX_STATE_HASH);
                p++;
            }
        }, "snapshot-stamper");
        writer.start();
        int seen = 0;
        try {
            for (int i = 0; i < 20_000; i++) {
                String out = server.render();
                String position = series(out, "match_snapshot_last_log_position");
                String hash = series(out, "match_snapshot_state_hash");
                if ("-1".equals(position)) {
                    assertNull(hash);
                    continue;
                }
                assertEquals("render " + i + ": position and hash come from one stamp", position, hash);
                seen++;
            }
        } finally {
            stop.set(true);
            writer.join();
        }
        assertTrue("non-vacuous: renders saw stamps", seen > 0);
    }
}

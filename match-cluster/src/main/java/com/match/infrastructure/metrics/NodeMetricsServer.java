// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Minimal Prometheus /metrics endpoint for a cluster node (match#33).
 *
 * JDK-built-in HTTP server on its own daemon thread — zero dependencies, zero
 * interaction with the cluster agent thread beyond reading plain-long counters
 * (visibility via {@link NodeMetrics#acquire()}). Counter suppliers are
 * registered at startup and evaluated per scrape. {@code /metrics} answers only a GET of exactly its path with no
 * query and no body.
 */
public final class NodeMetricsServer implements com.openexchange.cluster.member.MemberMetrics {

    private final NodeMetrics metrics;
    private final Map<String, LongSupplier> counters = new LinkedHashMap<>();
    private final Map<String, LongSupplier> gauges = new LinkedHashMap<>();
    private record Labelled(String help, String label, String[] values, LongSupplier[] suppliers) {
    }

    private final Map<String, Labelled> labelled = new LinkedHashMap<>();
    private final java.util.List<java.util.function.Supplier<String>> texts = new java.util.ArrayList<>();
    private HttpServer server;

    public NodeMetricsServer(NodeMetrics metrics) {
        this.metrics = metrics;
    }

    /** Monotonic counter; name must end in _total per Prometheus convention. */
    @Override
    public NodeMetricsServer counter(String name, String help, LongSupplier value) {
        counters.put(name + " " + help, value);
        return this;
    }

    @Override
    public NodeMetricsServer gauge(String name, String help, LongSupplier value) {
        gauges.put(name + " " + help, value);
        return this;
    }

    @Override
    public NodeMetricsServer labelledGauge(String name, String help, String label, String[] values,
                                           LongSupplier[] suppliers) {
        if (values.length != suppliers.length) {
            throw new IllegalArgumentException(name + ": " + values.length + " label value(s), " + suppliers.length
                    + " supplier(s)");
        }
        labelled.put(name, new Labelled(help, label, values.clone(), suppliers.clone()));
        return this;
    }

    @Override
    public NodeMetricsServer text(java.util.function.Supplier<String> rendered) {
        texts.add(rendered);
        return this;
    }

    public void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        // Exactly the path, GET, no query, no body (the kit's ExactGet): another method is 405, a longer path 404,
        // a query or a body 400.
        com.openexchange.cluster.ExactGet.route(server, "/metrics", exchange -> {
            byte[] body = render().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.setExecutor(runnable -> {
            Thread t = new Thread(runnable, "node-metrics-http");
            t.setDaemon(true);
            t.start();
        });
        server.start();
        System.out.println("METRICS: node /metrics on port " + port);
    }

    /** The bound port (a requested port 0 resolved to the one the OS picked). */
    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    public String render() {
        metrics.acquire(); // volatile read: makes agent-thread plain writes visible
        StringBuilder sb = new StringBuilder(4096);

        for (Map.Entry<String, LongSupplier> e : counters.entrySet()) {
            appendSeries(sb, e.getKey(), "counter", e.getValue().getAsLong());
        }
        for (Map.Entry<String, LongSupplier> e : gauges.entrySet()) {
            appendSeries(sb, e.getKey(), "gauge", e.getValue().getAsLong());
        }

        labelled.forEach((name, series) -> {
            sb.append("# HELP ").append(name).append(' ').append(series.help()).append('\n');
            sb.append("# TYPE ").append(name).append(" gauge\n");
            for (int i = 0; i < series.values().length; i++) {
                sb.append(name).append('{').append(series.label()).append("=\"").append(series.values()[i])
                        .append("\"} ").append(series.suppliers()[i].getAsLong()).append('\n');
            }
        });
        texts.forEach(t -> sb.append(t.get()));

        // One read of the immutable view: a version never stands beside the hash, the limits or the ledger of another one.
        final NodeMetrics.RecordedConfig recorded = metrics.recordedConfig();
        final com.match.application.engine.EngineConfigState config = recorded.config();
        final com.match.application.engine.DurableCommandLedgerV2 ledger = recorded.ledger();
        appendSeries(sb, "match_engine_behavior_version "
                + "Recorded behaviour version of the replicated EngineConfig; 0 when none is recorded", "gauge",
                config == null ? 0L : config.behaviorVersion);
        appendSeries(sb, "match_engine_max_wire_version "
                + "Recorded wire ceiling (maxWireVersion) of the replicated EngineConfig; 0 when none is "
                + "recorded", "gauge",
                config == null ? 0L : config.maxWireVersion);
        appendSeries(sb, "match_engine_me_epoch "
                + "Recorded ME epoch (the genesisId bound by the genesis FRESH); 0 when unbound. Compare "
                + "as text (identity, not magnitude)", "gauge",
                config == null ? 0L : config.genesisId);
        appendSeries(sb, "match_engine_effective_book_capacity "
                + "Effective per-book order capacity of THIS node's engines (-1 pre-config). "
                + "Declared-vs-effective precheck input (#224)", "gauge",
                config == null ? -1L : config.bookCapacity);
        appendSeries(sb, "match_engine_effective_max_matches_per_order "
                + "Effective per-order match cap of THIS node's engines (-1 pre-config). "
                + "Declared-vs-effective precheck input (#224)", "gauge",
                config == null ? -1L : config.maxMatchesPerOrder);
        appendSeries(sb, "match_engine_effective_max_orders_per_level "
                + "Effective per-level order cap of THIS node's engines (always 0: the array book has "
                + "none; -1 pre-config). Declared-vs-effective precheck input (#224)", "gauge",
                config == null ? -1L : config.maxOrdersPerLevel);
        appendSeries(sb, "match_engine_effective_impl "
                + "Effective engine implementation of THIS node as the EngineImpl wire value (0 = array; "
                + "-1 pre-config). Declared-vs-effective precheck input (#224)", "gauge",
                config == null ? -1L : config.implWireValue());
        appendSeries(sb, "match_command_ledger_size "
                + "Inflight entries of the durable command ledger v2; the size record 3/4 report", "gauge",
                ledger == null ? 0L : ledger.gaugeSize());
        appendSeries(sb, "match_command_ledger_capacity "
                + "Recorded commandLedgerCapacity C of the ledger v2; 0 before the genesis", "gauge",
                ledger == null ? 0L : ledger.capacity());
        appendSeries(sb, "match_resting_orders_limit "
                + "The most orders that may rest on all books together: commandLedgerCapacity; 0 before "
                + "the genesis", "gauge",
                ledger == null ? 0L : ledger.capacity());
        appendSeries(sb, "match_command_ledger_floors "
                + "UP_TO floors held by the ledger v2: one for each order the core still holds live and "
                + "whose create it released, plus releases on their way", "gauge",
                ledger == null ? 0L : ledger.gaugeFloors());
        appendSeries(sb, "match_command_ledger_tombstone_ranges "
                + "Merged ORDER tombstone ranges of the ledger v2; grows only with never-released ids", "gauge",
                ledger == null ? 0L : ledger.gaugeRanges());
        appendSeries(sb, "match_engine_effective_config_version "
                + "Recorded configVersion of the replicated EngineConfig, raised by one by an accepted AddMarket; "
                + "0 pre-config", "gauge", config == null ? 0L : config.configVersion);
        // Unsigned text (Go: strconv.ParseUint). Identity, not magnitude: lossy in a float64 TSDB above 2^53.
        appendSeriesText(sb, "match_engine_effective_config_hash "
                + "Canonical hash of THIS node's effective engine-creation config: SHA-256 of the canonical string "
                + "(see EngineConfigState.canonicalString), first 8 bytes as unsigned 64-bit big-endian; 0 pre-config. "
                + "Compare as text: identity, not magnitude (#224)", "gauge",
                Long.toUnsignedString(config == null ? 0L : config.canonicalHash()));
        appendSeries(sb, "match_heap_live_bytes "
                + "Heap of this node in use after its last collection of any kind; -1 while none has run", "gauge",
                ListingRoom.liveBytes());
        appendSeries(sb, "match_heap_max_bytes The most heap this node can use", "gauge",
                Runtime.getRuntime().maxMemory());
        appendSeries(sb, "match_listing_room_bytes "
                + "Heap this node can give to one more market: max heap minus the live heap after the last collection, "
                + "the markets built since, and a reserve for a snapshot of full books. A prepared market is counted as "
                + "free. Add a market only when every member shows at least its cost. 0 = none; -1 = unknown, there is "
                + "no config", "gauge", metrics.listingRoomBytes());
        appendSeries(sb, "match_listing_cost_bytes "
                + "Heap one more market takes with the recorded config: both sides of the book, the "
                + "matches of one order and its market data. -1 = no config", "gauge", ListingRoom.costBytes(config));
        // One read: the three belong to one state.
        final ListingPreparation prepared = metrics.preparation();
        appendSeries(sb, "match_listing_prepared_market "
                + "Market this node has built ahead of its AddMarket; 0 = none, or a build is under way; -1 = the last "
                + "build failed (no heap room, or out of memory), the node goes on", "gauge", prepared.marketId());
        appendSeriesText(sb, "match_listing_prepared_hash "
                + "Which row is prepared: SHA-256 of its text (see PreparedMarketHash), first 8 bytes as unsigned 64-bit "
                + "big-endian; 0 while no market is prepared. Compare as text", "gauge",
                Long.toUnsignedString(prepared.hash()));
        appendSeries(sb, "match_listing_prepare_attempts_total "
                + "Builds started by a PrepareMarket", "counter", prepared.attempts());

        sb.append("# HELP match_cluster_role Cluster role ordinal (0 follower, 1 candidate, 2 leader)\n");
        sb.append("# TYPE match_cluster_role gauge\n");
        sb.append("match_cluster_role ").append(metrics.role()).append('\n');
        appendSeries(sb, "match_cluster_role_since_ms Wall clock, epoch milliseconds, at which this node took its "
                + "present cluster role; on the leader, when it was elected (-1 = no role yet)",
                "gauge", metrics.roleSinceMs());
        sb.append("# HELP match_member_id Cluster member id\n");
        sb.append("# TYPE match_member_id gauge\n");
        sb.append("match_member_id ").append(metrics.memberId()).append('\n');

        sb.append("# HELP match_log_position Cluster log position of the last entry this node applied (-1 = none since start)\n");
        sb.append("# TYPE match_log_position gauge\n");
        sb.append("match_log_position ").append(metrics.logPosition()).append('\n');

        sb.append("# HELP match_log_time_clamped_total Log entries whose raw cluster timestamp was below the engine's monotone log time and was clamped up to it (a leader stamping behind the time an earlier leader's clock reached)\n");
        sb.append("# TYPE match_log_time_clamped_total counter\n");
        sb.append("match_log_time_clamped_total ").append(metrics.logTimeClampedTotal()).append('\n');
        sb.append("# HELP match_log_time_clamp_lag Log time minus the raw cluster timestamp of the last applied entry, in microseconds (0 = not clamped; positive while the leader's clock is behind an earlier leader's)\n");
        sb.append("# TYPE match_log_time_clamp_lag gauge\n");
        sb.append("match_log_time_clamp_lag ").append(metrics.logTimeClampLag()).append('\n');

        long snapMs = metrics.lastSnapshotMs();
        sb.append("# HELP match_snapshot_age_seconds Seconds since the last cluster snapshot this node took (-1 = never)\n");
        sb.append("# TYPE match_snapshot_age_seconds gauge\n");
        sb.append("match_snapshot_age_seconds ")
          .append(snapMs == 0 ? -1 : (System.currentTimeMillis() - snapMs) / 1000)
          .append('\n');

        appendSeconds(sb, "match_snapshot_last_serialize_seconds",
                "Service-thread time to serialize the engine state for the last snapshot (-1 = never)",
                metrics.lastSnapshotSerializeNanos());
        appendSeconds(sb, "match_snapshot_last_offer_seconds",
                "Service-thread time to offer the last snapshot's chunks (-1 = never)",
                metrics.lastSnapshotOfferNanos());
        appendSeconds(sb, "match_snapshot_last_record_seconds",
                "Wait until the archive had ingested the last snapshot (-1 = never)",
                metrics.lastSnapshotRecordNanos());
        appendSeconds(sb, "match_snapshot_last_journal_wait_seconds",
                "Service-thread wait at the last snapshot until the archive had recorded every journal record (-1 = never)",
                metrics.lastSnapshotJournalWaitNanos());
        appendSeconds(sb, "match_snapshot_max_journal_wait_seconds",
                "The longest such wait since this process started (-1 = never)",
                metrics.maxSnapshotJournalWaitNanos());

        // One read of the holder: the position and the hash below always come from the same stamp.
        final NodeMetrics.SnapshotState snapshot = metrics.snapshotState();
        sb.append("# HELP match_snapshot_last_log_position Log position of the last snapshot this node took or loaded (-1 = never)\n");
        sb.append("# TYPE match_snapshot_last_log_position gauge\n");
        sb.append("match_snapshot_last_log_position ").append(snapshot.logPosition()).append('\n');
        if (snapshot.hashKnown()) {
            // Omitted, not -1, when unknown: equal placeholders on every node would read as agreement.
            sb.append("# HELP match_snapshot_state_hash CRC32C of the snapshot payload at match_snapshot_last_log_position, "
                    + "unsigned; equal on every healthy member at one position\n");
            sb.append("# TYPE match_snapshot_state_hash gauge\n");
            sb.append("match_snapshot_state_hash ").append(snapshot.stateHash()).append('\n');
        }

        // Order-processing latency histogram (sampled 1-in-16 on the agent thread).
        sb.append("# HELP match_order_latency_seconds Order processing latency on the cluster service thread (sampled)\n");
        sb.append("# TYPE match_order_latency_seconds histogram\n");
        long cumulative = 0;
        for (int i = 0; i < NodeMetrics.BUCKETS - 1; i++) {
            cumulative += metrics.bucketCount(i);
            sb.append("match_order_latency_seconds_bucket{le=\"")
              .append(NodeMetrics.bucketUpperSeconds(i)).append("\"} ").append(cumulative).append('\n');
        }
        cumulative += metrics.bucketCount(NodeMetrics.BUCKETS - 1);
        sb.append("match_order_latency_seconds_bucket{le=\"+Inf\"} ").append(cumulative).append('\n');
        sb.append("match_order_latency_seconds_sum ").append(metrics.latencySumNanos() / 1e9).append('\n');
        sb.append("match_order_latency_seconds_count ").append(metrics.latencyCount()).append('\n');
        return sb.toString();
    }

    /** A duration gauge in decimal seconds from nanoseconds; -1 stays -1. */
    private static void appendSeconds(StringBuilder sb, String name, String help, long nanos) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" gauge\n");
        sb.append(name).append(' ').append(nanos < 0 ? "-1" : Double.toString(nanos / 1e9)).append('\n');
    }

    private static void appendSeries(StringBuilder sb, String nameAndHelp, String type, long value) {
        appendSeriesText(sb, nameAndHelp, type, Long.toString(value));
    }

    private static void appendSeriesText(StringBuilder sb, String nameAndHelp, String type, String value) {
        int space = nameAndHelp.indexOf(' ');
        String name = nameAndHelp.substring(0, space);
        String help = nameAndHelp.substring(space + 1);
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(' ').append(type).append('\n');
        sb.append(name).append(' ').append(value).append('\n');
    }
}

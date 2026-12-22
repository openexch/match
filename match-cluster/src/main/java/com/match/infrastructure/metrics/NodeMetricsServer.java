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
public final class NodeMetricsServer {

    private final NodeMetrics metrics;
    private final Map<String, LongSupplier> counters = new LinkedHashMap<>();
    private final Map<String, LongSupplier> gauges = new LinkedHashMap<>();
    private final Map<String, LongSupplier> unsignedGauges = new LinkedHashMap<>();
    private HttpServer server;

    public NodeMetricsServer(NodeMetrics metrics) {
        this.metrics = metrics;
    }

    /** Monotonic counter; name must end in _total per Prometheus convention. */
    public NodeMetricsServer counter(String name, String help, LongSupplier value) {
        counters.put(name + " " + help, value);
        return this;
    }

    public NodeMetricsServer gauge(String name, String help, LongSupplier value) {
        gauges.put(name + " " + help, value);
        return this;
    }

    /**
     * Gauge whose long is a raw UNSIGNED 64-bit value (e.g. a truncated digest, #224) — rendered
     * with {@link Long#toUnsignedString(long)} so the text never shows a sign and Go parses it
     * with {@code strconv.ParseUint}. Identity semantics, not magnitude: above 2^53 the value is
     * lossy in a float64 TSDB, so consumers must compare the scraped text.
     */
    public NodeMetricsServer gaugeUnsigned(String name, String help, LongSupplier value) {
        unsignedGauges.put(name + " " + help, value);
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
        for (Map.Entry<String, LongSupplier> e : unsignedGauges.entrySet()) {
            appendSeriesText(sb, e.getKey(), "gauge", Long.toUnsignedString(e.getValue().getAsLong()));
        }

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

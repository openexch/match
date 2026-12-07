// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.gateway;

import com.match.infrastructure.admin.ClusterStatus;
import com.match.infrastructure.generated.*;

import static com.match.infrastructure.InfrastructureConstants.*;
import io.aeron.Publication;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.client.EgressListener;
import io.aeron.cluster.codecs.EventCode;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.Header;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Core Aeron Cluster client connection manager.
 *
 * IMPORTANT: Following official Aeron best practices:
 * - Single-threaded model: all cluster operations (pollEgress, sendKeepAlive, offer) happen on same thread
 * - MediaDriver is kept alive across reconnections for faster recovery
 * - AeronCluster has internal state machine - we trust isClosed() as primary indicator
 * - Exponential backoff prevents reconnection storms
 *
 * References:
 * - https://theaeronfiles.com/aeron-cluster/messages/egress/
 * - https://aeron.io/docs/aeron-cluster/cluster-clients/
 */
public class AeronGateway implements EgressListener, AutoCloseable {

    /**
     * Listener interface for egress messages from the cluster.
     * Receives decoded SBE messages for zero-allocation processing.
     */
    public interface EgressMessageListener {
        void onBookSnapshot(BookSnapshotDecoder decoder);
        void onBookDelta(BookDeltaDecoder decoder);
        void onTradesBatch(TradesBatchDecoder decoder);
        void onOrderStatusBatch(OrderStatusBatchDecoder decoder);
        void onNewLeader(int leaderMemberId, long leadershipTermId);
    }

    private volatile MediaDriver mediaDriver;
    private volatile AeronCluster cluster;
    private volatile long lastReconnectAttempt = 0;
    private volatile long reconnectBackoffMs = RECONNECT_COOLDOWN_MS;
    private static final long MAX_RECONNECT_BACKOFF_MS = 4000;
    private volatile int consecutiveReconnectFailures = 0;
    private static final int MAX_FAILURES_BEFORE_DRIVER_RESET = 3;

    // Leader transition tracking — during this window, offers return 503 instead of 500
    private volatile long leaderTransitionDeadlineMs = 0;
    private static final long LEADER_TRANSITION_TIMEOUT_MS = 10_000; // 10s max transition

    // Cluster connection config
    private final String ingressEndpoints;
    private final String egressChannel;
    private final String gatewayType;

    // Decoders for inbound SBE messages (egress from cluster)
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final BookSnapshotDecoder bookSnapshotDecoder = new BookSnapshotDecoder();
    private final BookDeltaDecoder bookDeltaDecoder = new BookDeltaDecoder();
    private final TradesBatchDecoder tradesBatchDecoder = new TradesBatchDecoder();
    private final OrderStatusBatchDecoder orderStatusBatchDecoder = new OrderStatusBatchDecoder();

    // External dependencies
    private volatile EgressMessageListener egressListener;
    private volatile ClusterStatus clusterStatus;

    // Shutdown flag for polling loop
    private final AtomicBoolean pollingRunning = new AtomicBoolean(false);

    // Protocol-level session keep-alive interval. Handled by the consensus
    // module without entering the Raft log — unlike the old SBE heartbeat,
    // which was logged, replicated, and archived on every send.
    private static final long KEEPALIVE_INTERVAL_NS = TimeUnit.MILLISECONDS.toNanos(SESSION_KEEPALIVE_INTERVAL_MS);

    // Stats tracking
    private volatile long keepAliveCount = 0;
    private volatile long egressMessageCount = 0;
    // Egress frames of another schema or of a version outside [MIN_EGRESS_SCHEMA_VERSION, SCHEMA_VERSION]: dropped
    // before any body decode.
    private volatile long egressSchemaDrops = 0;
    /** The lowest order-schema version this gateway decodes: 13, the clean genesis (no earlier ME speaks to it). */
    static final int MIN_EGRESS_SCHEMA_VERSION = 13;
    private volatile long lastStatsLogMs = 0;
    private static final long STATS_LOG_INTERVAL_MS = 10_000;

    // Stale egress detection — force reconnect if connected but no egress for too long.
    // The leader sends a ~1s keep-warm ClusterHeartbeat, so a healthy connection never exceeds ~1-2s.
    // A multi-second gap means the egress image is stale (e.g. still bound to the OLD leader after a
    // switchover) — recover. Checked every poll tick (was: only in the 10s stats block). 10s gives
    // a just-elected leader / freshly-reconnected session time to start egress before we reconnect,
    // avoiding reconnect churn during the election window, while still recovering far faster than 30s.
    private volatile long lastEgressMessageMs = System.currentTimeMillis();
    // Package-private: /health uses the same threshold, so probe and self-heal agree on "stale".
    static final long STALE_EGRESS_TIMEOUT_MS = 10_000; // no egress (incl. 1s keep-warm) for 10s = stale

    /** Counter incremented every time the Aeron error handler fires. */
    private final java.util.concurrent.atomic.AtomicLong aeronErrorCount = new java.util.concurrent.atomic.AtomicLong();
    public long getAeronErrorCount() { return aeronErrorCount.get(); }

    // match#33: /metrics reads — volatile fields, safe from any thread.
    public long getEgressMessageCount() { return egressMessageCount; }
    public long getEgressSchemaDrops() { return egressSchemaDrops; }

    public long getEgressAgeMs() { return System.currentTimeMillis() - lastEgressMessageMs; }

    /**
     * A gateway that dials {@code ingressEndpoints} (Aeron's {@code id=host:port,...} form), receives egress on
     * {@code egressChannel} and names its media driver directory after {@code gatewayType}. Does not connect.
     */
    public AeronGateway(final String ingressEndpoints, final String egressChannel, final String gatewayType) {
        this.ingressEndpoints = ingressEndpoints;
        this.egressChannel = egressChannel;
        this.gatewayType = gatewayType;
    }

    /**
     * The gateway of the process settings, all required ({@link com.match.infrastructure.ClusterMembership}: a missing
     * or malformed one is refused with exit 78): {@code CLUSTER_ADDRESSES}, {@code CLUSTER_PORT_BASE},
     * {@code EGRESS_HOST}, {@code EGRESS_PORT}, {@code GATEWAY_TYPE} (lower-case letters, digits and '-'; it names the
     * media driver directory). Each member's ingress port follows the member port rule
     * ({@link com.openexchange.cluster.ClusterPorts}, the configured stride).
     */
    public static AeronGateway fromEnvironment() {
        final java.util.function.UnaryOperator<String> env = System::getenv;
        final java.util.function.UnaryOperator<String> props = System::getProperty;
        final List<String> hosts = com.match.infrastructure.ClusterMembership.hosts(env, props);
        final int portBase = com.match.infrastructure.ClusterMembership.portBase(env, props);
        final String egressHost = com.match.infrastructure.ClusterMembership.required(env, props, "EGRESS_HOST",
                "egress.host", "the address the cluster sends this gateway's egress to");
        final int egressPort = com.match.infrastructure.ClusterMembership.port(env, props, "EGRESS_PORT",
                "egress.port", "the port the cluster sends this gateway's egress to");
        final String gatewayType = com.match.infrastructure.ClusterMembership.name(env, props, "GATEWAY_TYPE",
                null, "the gateway's name in its media driver directory, e.g. market");
        return new AeronGateway(ingressEndpoints(hosts, portBase, com.openexchange.cluster.ClusterPorts.stride()),
                "aeron:udp?endpoint=" + egressHost + ":" + egressPort, gatewayType);
    }

    /** {@code 0=host0:port0,1=host1:port1,...}: each member's client-facing port under the given stride. */
    static String ingressEndpoints(final List<String> hosts, final int portBase, final int stride) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(i).append('=').append(hosts.get(i)).append(':').append(com.openexchange.cluster.ClusterPorts
                    .port(i, portBase, com.openexchange.cluster.ClusterPorts.CLIENT_FACING_OFFSET, stride));
        }
        return sb.toString();
    }

    public void setEgressListener(EgressMessageListener listener) {
        this.egressListener = listener;
    }

    public void setClusterStatus(ClusterStatus status) {
        this.clusterStatus = status;
    }

    /**
     * Initialize connection with retries on startup.
     */
    public void connect() throws Exception {
        createMediaDriver();

        int maxStartupRetries = 30;
        for (int attempt = 1; attempt <= maxStartupRetries; attempt++) {
            try {
                connectToCluster();
                System.out.println("Connected to cluster on attempt " + attempt);
                break;
            } catch (Exception e) {
                System.err.println("Startup connection attempt " + attempt + "/" + maxStartupRetries + " failed: " + e.getMessage());
                if (attempt == maxStartupRetries) {
                    throw new RuntimeException("Failed to connect to cluster after " + maxStartupRetries + " attempts", e);
                }
                Thread.sleep(2000);
            }
        }
    }

    /**
     * Create MediaDriver with settings optimized for cluster client.
     * Uses /dev/shm for pure memory operations (lower latency than /tmp).
     * Uses a fixed directory name per gateway type (order/market) to prevent
     * stale directory accumulation. dirDeleteOnStart cleans any leftover state.
     */
    private void createMediaDriver() {
        if (mediaDriver != null) {
            return; // Already have a MediaDriver
        }

        // Clean up any stale gateway directories from previous crashed sessions
        cleanStaleGatewayDirs();

        // Use /dev/shm for pure memory operations (tmpfs in RAM)
        // Fixed directory name per process - dirDeleteOnStart handles stale state
        String dir = "/dev/shm/aeron-" + gatewayType + "-" + ProcessHandle.current().pid();

        mediaDriver = MediaDriver.launchEmbedded(new MediaDriver.Context()
            .threadingMode(ThreadingMode.SHARED)
            .aeronDirectoryName(dir)
            .dirDeleteOnStart(true)
            .dirDeleteOnShutdown(true)
            // Surface driver errors instead of swallowing them in the cnc file.
            .errorHandler(t -> {
                aeronErrorCount.incrementAndGet();
                System.err.println("Aeron driver error #" + aeronErrorCount.get() + ": " + t);
                t.printStackTrace(System.err);
            }));

        System.out.println("MediaDriver created: " + mediaDriver.aeronDirectoryName());
    }

    /**
     * Clean up stale /dev/shm/aeron-gateway-* directories that were left behind
     * by previous sessions that didn't shut down cleanly.
     * Only removes directories whose PID suffix corresponds to a dead process.
     */
    private void cleanStaleGatewayDirs() {
        long myPid = ProcessHandle.current().pid();
        java.io.File shmDir = new java.io.File("/dev/shm");
        java.io.File[] staleDirs = shmDir.listFiles((dir, name) ->
            name.startsWith("aeron-gateway-") || name.startsWith("aeron-order-") || name.startsWith("aeron-market-"));
        if (staleDirs == null) return;

        for (java.io.File staleDir : staleDirs) {
            String name = staleDir.getName();
            // Extract PID from directory name (last segment after -)
            int lastDash = name.lastIndexOf('-');
            if (lastDash >= 0) {
                try {
                    long dirPid = Long.parseLong(name.substring(lastDash + 1));
                    // Skip our own PID — dirDeleteOnStart will handle it
                    if (dirPid == myPid) continue;
                    // Skip if PID is still alive
                    if (ProcessHandle.of(dirPid).map(ProcessHandle::isAlive).orElse(false)) continue;
                } catch (NumberFormatException e) {
                    // Old-style nanoTime directory — always clean up
                }
            }

            try {
                deleteDirectory(staleDir);
                System.out.println("Cleaned stale MediaDriver dir: " + name);
            } catch (Exception e) {
                System.err.println("Failed to clean " + name + ": " + e.getMessage());
            }
        }
    }

    private void deleteDirectory(java.io.File dir) {
        java.io.File[] files = dir.listFiles();
        if (files != null) {
            for (java.io.File file : files) {
                if (file.isDirectory()) {
                    deleteDirectory(file);
                } else {
                    file.delete();
                }
            }
        }
        dir.delete();
    }

    /**
     * Connect to the Aeron Cluster.
     * Per Aeron docs: AeronCluster has internal state machine that handles leader changes.
     * We only need to reconnect when isClosed() returns true.
     */
    private void connectToCluster() {
        // Close existing cluster connection cleanly
        if (cluster != null) {
            CloseHelper.quietClose(cluster);
            cluster = null;
        }

        // The ME authenticates every session; the market gateway is a GATEWAY (egress only at
        // behaviour 2). Refuse to start without ME_AUTH_CREDENTIAL or with another class. The names are the
        // ME policy's (match-cluster MatchAuth.POLICY).
        final com.openexchange.cluster.auth.ClusterCredentials credentials =
            com.openexchange.cluster.auth.ClusterCredentials.requireFromEnvironment(
                "match.auth.credential", "ME_AUTH_CREDENTIAL", "match",
                com.openexchange.cluster.auth.ClusterSessionClass.GATEWAY);

        final AeronCluster.Context clusterCtx = new AeronCluster.Context()
            .credentialsSupplier(credentials.supplier())
            .egressListener(this)
            .egressChannel(egressChannel)
            // mtu=8k requires loopback or jumbo-frame path (MTU >= 8192). Drop to 1408
            // (Aeron default) before deploying cluster nodes off 127.0.0.1 without jumbo frames.
            .ingressChannel("aeron:udp?term-length=16m|mtu=8k")
            .aeronDirectoryName(mediaDriver.aeronDirectoryName())
            .ingressEndpoints(ingressEndpoints)
            .messageTimeoutNs(TimeUnit.SECONDS.toNanos(5))
            .errorHandler(t -> {
                aeronErrorCount.incrementAndGet();
                System.err.println("AeronCluster error #" + aeronErrorCount.get() + ": " + t);
                t.printStackTrace(System.err);
            });

        this.cluster = AeronCluster.connect(clusterCtx);
        System.out.println("AeronCluster.connect() completed, sessionId=" + cluster.clusterSessionId() +
                          ", leader=" + cluster.leaderMemberId() + ", term=" + cluster.leadershipTermId());

        int currentLeader = cluster.leaderMemberId();
        if (currentLeader >= 0 && clusterStatus != null) {
            clusterStatus.updateLeader(currentLeader, cluster.leadershipTermId());
        }

        if (clusterStatus != null) {
            clusterStatus.setGatewayConnected(true);
        }

        // Reset backoff, failure counter, and egress timer on successful connection
        reconnectBackoffMs = RECONNECT_COOLDOWN_MS;
        consecutiveReconnectFailures = 0;
        lastEgressMessageMs = System.currentTimeMillis();
    }

    /**
     * Attempt to reconnect with exponential backoff.
     * Recreates MediaDriver after consecutive failures to clear stale state.
     */
    private void tryReconnect() {
        long now = System.currentTimeMillis();
        if (now - lastReconnectAttempt < reconnectBackoffMs) {
            return; // Still in backoff period
        }

        lastReconnectAttempt = now;

        // Close old cluster connection
        CloseHelper.quietClose(cluster);
        cluster = null;

        if (clusterStatus != null) {
            clusterStatus.setGatewayConnected(false);
        }

        // After consecutive failures, recreate MediaDriver to clear stale state
        // This handles cases where publications/subscriptions have stale images
        if (consecutiveReconnectFailures >= MAX_FAILURES_BEFORE_DRIVER_RESET) {
            System.out.println("Resetting MediaDriver after " + consecutiveReconnectFailures + " consecutive failures");
            CloseHelper.quietClose(mediaDriver);
            mediaDriver = null;
            consecutiveReconnectFailures = 0;
        }

        try {
            // Ensure MediaDriver exists (create if needed)
            if (mediaDriver == null) {
                createMediaDriver();
            }

            connectToCluster();
            System.out.println("Reconnected to cluster successfully");
            consecutiveReconnectFailures = 0; // Reset on success
        } catch (Throwable e) {
            consecutiveReconnectFailures++;
            System.err.println("Reconnection failed (attempt " + consecutiveReconnectFailures +
                ", next in " + reconnectBackoffMs + "ms): " +
                e.getClass().getSimpleName() + ": " + e.getMessage());

            // Exponential backoff: 500ms -> 1s -> 2s -> 4s (max)
            reconnectBackoffMs = Math.min(reconnectBackoffMs * 2, MAX_RECONNECT_BACKOFF_MS);

            // Also reset MediaDriver if error indicates publication/connection issues
            String msg = e.getMessage();
            if (msg != null && (msg.contains("ingressPublication=null") ||
                               msg.contains("AWAIT_PUBLICATION") ||
                               msg.contains("MediaDriver"))) {
                System.out.println("Publication connection issue detected, will reset MediaDriver");
                CloseHelper.quietClose(mediaDriver);
                mediaDriver = null;
            }
        }
    }

    /**
     * Main polling loop - SINGLE THREADED as per Aeron best practices.
     *
     * Per official docs: "The client should not be used from another thread,
     * e.g. a separate thread calling AeronCluster#sendKeepAlive() - which is
     * described as 'awful design'."
     *
     * All operations (pollEgress, sendKeepAlive, heartbeats, order drain) happen in this thread.
     */
    public void startPolling() {
        if (!pollingRunning.compareAndSet(false, true)) {
            System.err.println("Polling already running");
            return;
        }

        // BackoffIdleStrategy: minimal spinning, progressive backoff to 100us max
        final IdleStrategy idleStrategy = new BackoffIdleStrategy(1, 1, 1_000, 100_000);

        // Keep-alive tracking - done in same thread as polling
        long lastKeepAliveNs = System.nanoTime();

        System.out.println("Starting single-threaded polling loop (Aeron best practice)");
        System.out.println("Egress channel: " + egressChannel);
        if (cluster != null) {
            var ingressPub = cluster.ingressPublication();
            System.out.println("Ingress publication: connected=" + ingressPub.isConnected() +
                              ", channel=" + ingressPub.channel() +
                              ", sessionId=" + ingressPub.sessionId());
            System.out.println("Egress subscription connected: " + cluster.egressSubscription().isConnected());
            System.out.println("Egress subscription imageCount: " + cluster.egressSubscription().imageCount());
            for (int i = 0; i < cluster.egressSubscription().imageCount(); i++) {
                var img = cluster.egressSubscription().imageAtIndex(i);
                System.out.println("Image[" + i + "]: sessionId=" + img.sessionId() + ", pos=" + img.position() + ", closed=" + img.isClosed());
            }
            System.out.println("Cluster sessionId: " + cluster.clusterSessionId());
            System.out.println("Leader memberId: " + cluster.leaderMemberId());
        }

        while (pollingRunning.get()) {
            final AeronCluster currentCluster = cluster;

            // Check if reconnection needed
            // Per Aeron docs: AeronCluster will close itself if connection lost for > newLeaderTimeoutNs
            if (currentCluster == null || currentCluster.isClosed()) {
                tryReconnect();
                idleStrategy.idle(0);
                continue;
            }

            try {
                // Poll egress - this handles leader changes internally
                int work = currentCluster.pollEgress();

                // Debug: log first few poll results with work > 0
                if (work > 0 && keepAliveCount < 10) {
                    System.out.println("POLL work=" + work + ", egressSub=" + currentCluster.egressSubscription().isConnected());
                }

                // Protocol-level session keep-alive in SAME thread (single-threaded model).
                // Handled entirely by the consensus module: never appended to the
                // Raft log, never replicated, never replayed. Market data flushing
                // is driven by the cluster's own 10ms timer, and egress liveness by
                // the cluster's ClusterHeartbeat keep-warm — neither needs ingress.
                long nowNs = System.nanoTime();
                if (nowNs - lastKeepAliveNs >= KEEPALIVE_INTERVAL_NS) {
                    if (!currentCluster.isClosed()) {
                        boolean sent = currentCluster.sendKeepAlive();
                        if (!sent && keepAliveCount % 10 == 0) {
                            System.err.println("Session keep-alive failed (back-pressured); will retry next interval");
                        }
                    }
                    lastKeepAliveNs = nowNs;
                    keepAliveCount++;
                    work++;
                }

                long nowMs = System.currentTimeMillis();
                long egressAgeMs = nowMs - lastEgressMessageMs;

                // STALE EGRESS DETECTION (every poll tick): connected but no data flowing — the egress
                // subscription image can stay bound to the OLD leader after a switchover, so AeronCluster
                // reports connected=true yet no egress (not even the ~1s keep-warm) arrives. Recover fast
                // by forcing a reconnect, which rebinds egress to the current leader. Previously this
                // ran only in the 10s stats block with a 30s threshold → up to ~40s to recover.
                //
                // The egressMessageCount > 0 guard is REQUIRED: a freshly-(re)connected session resets
                // egressAge, and the cluster needs a moment to send its first egress (resnapshot + keep-
                // warm) to the new session. Without the guard, a session that hasn't yet received ANY
                // egress reconnects every STALE_EGRESS_TIMEOUT_MS forever — a loop that prevents it from
                // ever stabilizing. We only force-reconnect a session that WAS receiving and went silent.
                if (egressAgeMs > STALE_EGRESS_TIMEOUT_MS && egressMessageCount > 0) {
                    System.err.println("STALE EGRESS DETECTED: no egress for " + egressAgeMs +
                        "ms while connected (likely leader switchover) — forcing reconnect.");
                    CloseHelper.quietClose(currentCluster);
                    cluster = null;
                    if (clusterStatus != null) {
                        clusterStatus.setGatewayConnected(false);
                    }
                    lastReconnectAttempt = 0;                 // reconnect on the very next iteration
                    reconnectBackoffMs = RECONNECT_COOLDOWN_MS;
                    idleStrategy.idle(0);
                    continue;
                }

                // Periodic stats logging
                if (nowMs - lastStatsLogMs > STATS_LOG_INTERVAL_MS) {
                    var sub = currentCluster.egressSubscription();
                    System.out.println("GATEWAY STATS: egress=" + egressMessageCount +
                                      ", keepAlives=" + keepAliveCount +
                                      ", connected=" + isConnected() +
                                      ", subConnected=" + sub.isConnected() +
                                      ", images=" + sub.imageCount() +
                                      ", sessionId=" + currentCluster.clusterSessionId() +
                                      ", egressAge=" + egressAgeMs + "ms" +
                                      ", wsDropped=" + com.match.infrastructure.websocket.MarketDataWebSocket.DROPPED_FRAMES.get() +
                                      ", wsResyncs=" + com.match.infrastructure.websocket.MarketDataWebSocket.RESYNCS_SENT.get() +
                                      ", wsSlowKicked=" + com.match.infrastructure.websocket.MarketDataWebSocket.SLOW_CLIENTS_DISCONNECTED.get());
                    lastStatsLogMs = nowMs;
                }

                idleStrategy.idle(work);
            } catch (Throwable t) {
                System.err.println("POLL ERROR: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                if (t instanceof Error) {
                    t.printStackTrace();
                }
                // On error, the cluster may be in bad state - let next iteration handle reconnect
            }
        }

        System.out.println("Polling loop exited gracefully");
    }

    private String getOfferResultName(long result) {
        if (result == Publication.NOT_CONNECTED) return "NOT_CONNECTED";
        if (result == Publication.BACK_PRESSURED) return "BACK_PRESSURED";
        if (result == Publication.ADMIN_ACTION) return "ADMIN_ACTION";
        if (result == Publication.CLOSED) return "CLOSED";
        if (result == Publication.MAX_POSITION_EXCEEDED) return "MAX_POSITION_EXCEEDED";
        return "UNKNOWN(" + result + ")";
    }

    // ==================== Public API ====================

    /**
     * Check if connected to cluster and ready to accept orders.
     * Returns false during leader transitions to prevent stale publication offers.
     */
    public boolean isConnected() {
        AeronCluster c = cluster;
        if (c == null || c.isClosed()) {
            return false;
        }
        // During leader transition, publication may be stale
        if (isTransitioning()) {
            // Check if ingress publication is actually connected to new leader
            return c.ingressPublication() != null && c.ingressPublication().isConnected();
        }
        return true;
    }

    /**
     * Check if we're in a leader transition window.
     * During this period, offer failures are transient (503) not permanent (500).
     */
    public boolean isTransitioning() {
        long deadline = leaderTransitionDeadlineMs;
        return deadline > 0 && System.currentTimeMillis() < deadline;
    }

    /**
     * Offer raw buffer to cluster — MUST be called from the polling thread only.
     * For thread-safe order submission from HTTP threads, use {@link #submitOrder}.
     *
     * Throws IllegalStateException for transient disconnects (503-worthy)
     * and RuntimeException for permanent failures (500-worthy).
     */
    public void offer(DirectBuffer buffer, int offset, int length) {
        AeronCluster c = cluster;
        if (c == null || c.isClosed()) {
            throw new IllegalStateException("Cluster is not connected");
        }

        long result;
        int retryCount = 0;
        final int maxRetries = 3;

        while ((result = c.offer(buffer, offset, length)) < 0) {
            if (result == Publication.CLOSED || result == Publication.NOT_CONNECTED) {
                // If we're in a leader transition, this is expected — signal transient error
                if (isTransitioning()) {
                    throw new IllegalStateException("Leader transition in progress, retry shortly");
                }
                throw new IllegalStateException("Cluster connection lost: " + getOfferResultName(result));
            }

            if (result == Publication.BACK_PRESSURED || result == Publication.ADMIN_ACTION) {
                if (++retryCount > maxRetries) {
                    throw new RuntimeException("Message rejected due to backpressure after " + maxRetries + " retries");
                }
                // Poll egress while waiting to help process any pending responses
                c.pollEgress();
                Thread.yield();
            } else {
                throw new RuntimeException("Failed to send message to cluster: " + getOfferResultName(result));
            }
        }

        // Successful offer means leader transition is complete
        if (leaderTransitionDeadlineMs > 0) {
            System.out.println("Leader transition complete — ingress publication connected to new leader");
            leaderTransitionDeadlineMs = 0;
        }
    }

    // ==================== EgressListener Implementation ====================

    @Override
    public void onMessage(long clusterSessionId, long timestamp, DirectBuffer buffer, int offset, int length, Header header) {
        egressMessageCount++;
        lastEgressMessageMs = System.currentTimeMillis();

        // Decode SBE header to determine message type
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return; // Too short to be a valid SBE message
        }

        headerDecoder.wrap(buffer, offset);
        int templateId = headerDecoder.templateId();
        if (!supportedHeader(headerDecoder)) {
            final long n = ++egressSchemaDrops;
            if (n == 1 || n % 1000 == 0) {
                System.out.println("EGRESS DROP (schema): schemaId=" + headerDecoder.schemaId() + " version="
                        + headerDecoder.version() + " templateId=" + templateId + "; this gateway decodes schemaId="
                        + MessageHeaderDecoder.SCHEMA_ID + " versions " + MIN_EGRESS_SCHEMA_VERSION + ".."
                        + MessageHeaderDecoder.SCHEMA_VERSION + "; egressSchemaDrops=" + n);
            }
            return;
        }

        // Debug: log first few egress messages
        if (egressMessageCount <= 5) {
            System.out.println("EGRESS[" + egressMessageCount + "]: templateId=" + templateId + ", length=" + length);
        }

        if (egressListener == null) {
            return;
        }

        // Dispatch based on SBE message type
        switch (templateId) {
            case BookSnapshotDecoder.TEMPLATE_ID:
                bookSnapshotDecoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
                egressListener.onBookSnapshot(bookSnapshotDecoder);
                break;
            case BookDeltaDecoder.TEMPLATE_ID:
                bookDeltaDecoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
                egressListener.onBookDelta(bookDeltaDecoder);
                break;
            case TradesBatchDecoder.TEMPLATE_ID:
                tradesBatchDecoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
                egressListener.onTradesBatch(tradesBatchDecoder);
                break;
            case OrderStatusBatchDecoder.TEMPLATE_ID:
                orderStatusBatchDecoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
                egressListener.onOrderStatusBatch(orderStatusBatchDecoder);
                break;
            case ClusterHeartbeatDecoder.TEMPLATE_ID:
                // Egress keep-warm from the leader during idle markets.
                // Its arrival already refreshed lastEgressMessageMs above —
                // that's its entire job; no further processing needed.
                break;
            default:
                if (egressMessageCount <= 10) {
                    System.out.println("EGRESS: Unknown templateId=" + templateId);
                }
                break;
        }
    }

    /**
     * Handle session events from the cluster.
     * Per Aeron docs: EventCode indicates connection state.
     * - OK: successful connection
     * - ERROR/CLOSED: session terminated, need to reconnect
     * - REDIRECT: connected to follower, AeronCluster handles this internally
     */
    @Override
    public void onSessionEvent(
            long correlationId,
            long clusterSessionId,
            long leadershipTermId,
            int leaderMemberId,
            EventCode code,
            String detail) {

        if (code == EventCode.OK) {
            System.out.println("Session connected: leader=" + leaderMemberId + ", term=" + leadershipTermId);
            return;
        }

        System.err.println("SESSION EVENT: " + code + " - " + detail);

        // Update cluster status for UI
        if (clusterStatus != null && (code == EventCode.ERROR || code == EventCode.CLOSED)) {
            clusterStatus.setGatewayConnected(false);
        }

        // On ERROR or CLOSED, force immediate reconnection attempt (bypass backoff)
        if (code == EventCode.ERROR || code == EventCode.CLOSED) {
            System.out.println("Session lost, forcing immediate reconnection...");
            lastReconnectAttempt = 0; // Reset backoff timer
            reconnectBackoffMs = RECONNECT_COOLDOWN_MS; // Reset backoff delay
        }
    }

    /**
     * Handle leader change events.
     * Per Aeron docs: AeronCluster handles reconnection to new leader automatically
     * via the egress subscription. However, the ingress publication may need time
     * to reconnect to the new leader's ingress endpoint.
     *
     * We mark the gateway as temporarily unavailable during the transition to
     * prevent HTTP handlers from attempting offers on a stale publication.
     */
    @Override
    public void onNewLeader(long clusterSessionId, long leadershipTermId, int leaderMemberId, String ingressEndpoints) {
        System.out.println("New leader elected: member=" + leaderMemberId + ", term=" + leadershipTermId +
                          ", ingress=" + ingressEndpoints);

        // Mark as transitioning — HTTP handlers should return 503 during this window
        leaderTransitionDeadlineMs = System.currentTimeMillis() + LEADER_TRANSITION_TIMEOUT_MS;

        if (clusterStatus != null) {
            clusterStatus.updateLeader(leaderMemberId, leadershipTermId);
        }

        if (egressListener != null) {
            egressListener.onNewLeader(leaderMemberId, leadershipTermId);
        }
    }

    @Override
    public void close() {
        // Signal polling loop to exit
        pollingRunning.set(false);

        CloseHelper.quietClose(cluster);
        CloseHelper.quietClose(mediaDriver);
        cluster = null;
        mediaDriver = null;
    }

    /** True when the frame is this schema at a version this gateway decodes. */
    static boolean supportedHeader(final MessageHeaderDecoder header) {
        return header.schemaId() == MessageHeaderDecoder.SCHEMA_ID
                && header.version() >= MIN_EGRESS_SCHEMA_VERSION
                && header.version() <= MessageHeaderDecoder.SCHEMA_VERSION;
    }
}

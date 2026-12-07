// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.gateway;

import com.match.infrastructure.admin.ClusterStatus;
import com.match.infrastructure.gateway.edge.EdgePublisher;
import com.match.infrastructure.gateway.persistence.MarketDataPersistence;
import com.match.infrastructure.gateway.state.GatewayStateManager;
import com.match.infrastructure.websocket.AllMarketTickersPublisher;
import com.match.infrastructure.websocket.MarketDataWebSocket;

/**
 * Market Gateway - broadcasts market data from cluster to WebSocket clients.
 * Maintains local state (order book, trades, open orders) for serving client queries.
 * Runs as a separate process on port 8081.
 */
public class MarketGatewayMain implements AutoCloseable {

    private final AeronGateway aeronGateway;
    private final MarketDataWebSocket marketDataWebSocket;
    private final GatewayStateManager stateManager;
    private final ClusterStatus clusterStatus;
    private final MarketDataPersistence persistence; // never null: the gateway does not run without it
    private final EdgePublisher edgePublisher; // null when MARKET_EDGE_URL unset
    private final AllMarketTickersPublisher tickersPublisher;

    public MarketGatewayMain() {
        // The cluster settings first: a missing or malformed one refuses the start (exit 78) before anything opens
        this.aeronGateway = AeronGateway.fromEnvironment();
        this.clusterStatus = new ClusterStatus();

        // Create state manager for local state caching
        this.stateManager = new GatewayStateManager();

        // Market-data persistence (TimescaleDB): the source of truth for
        // chart/time-series data. Null (pure in-memory) when not configured.
        this.persistence = MarketDataPersistence.start(stateManager);
        this.stateManager.setPersistence(persistence);

        this.aeronGateway.setClusterStatus(clusterStatus);

        this.marketDataWebSocket = new MarketDataWebSocket();
        this.marketDataWebSocket.setClusterStatus(clusterStatus);
        this.marketDataWebSocket.setStateManager(stateManager);
        this.marketDataWebSocket.setAeronGateway(aeronGateway); // match#33: /metrics relay stats

        // Optional edge fan-out (edge/market-relay): tee broadcasts once to
        // the relay Worker instead of pushing per-viewer copies upstream.
        this.edgePublisher = EdgePublisher.startOrNull(stateManager);
        this.marketDataWebSocket.setEdgePublisher(edgePublisher);
        if (edgePublisher != null) {
            this.clusterStatus.setEdgeTee(edgePublisher::publish);
        }

        // All-market TICKERS frame: own scheduler thread, never the egress thread.
        // An invalid MARKET_TICKERS_INTERVAL_MS fails startup loudly.
        this.tickersPublisher = AllMarketTickersPublisher.create(stateManager, marketDataWebSocket);

        // Wire state manager as egress listener (handles state updates and broadcasts)
        this.stateManager.setWebSocket(marketDataWebSocket);
        this.aeronGateway.setEgressListener(stateManager);
    }

    public void start() throws Exception {
        // Seed candle rings + ticker from the database BEFORE touching the
        // cluster: AeronCluster.connect() can already dispatch egress messages
        // (and thus ring writes) during session establishment, and seed()
        // must never run after live trades have entered the rings.
        persistence.hydrate(stateManager.inMemoryCandleProvider());

        // Connect to cluster
        aeronGateway.connect();

        // Start WebSocket server
        marketDataWebSocket.start();

        clusterStatus.setMarketChannels(marketDataWebSocket.getChannels());

        tickersPublisher.start();
    }

    public void startPolling() {
        aeronGateway.startPolling();
    }

    @Override
    public void close() {
        if (tickersPublisher != null) {
            tickersPublisher.close();
        }
        if (edgePublisher != null) {
            edgePublisher.close();
        }
        if (marketDataWebSocket != null) {
            marketDataWebSocket.close();
        }
        if (aeronGateway != null) {
            aeronGateway.close();
        }
        // After the egress producer stops, so the final drain sees everything
        persistence.close();
    }

    public static void main(String[] args) {
        // Set global uncaught exception handler to prevent silent JVM death
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            System.err.println("FATAL: Uncaught exception in thread " + thread.getName());
            throwable.printStackTrace();
            System.err.flush();
        });

        try {
            MarketGatewayMain gateway = new MarketGatewayMain();
            Runtime.getRuntime().addShutdownHook(new Thread(gateway::close));
            gateway.start();
            gateway.startPolling();
        } catch (com.match.infrastructure.ClusterMembership.Refused refused) {
            // a missing or malformed setting: exit 78, which the units never restart
            System.err.println(refused.line());
            System.exit(refused.exitCode());
        } catch (Throwable t) {
            System.err.println("Failed to start market gateway: " + t.getMessage());
            t.printStackTrace();
            System.exit(1);
        }
    }
}

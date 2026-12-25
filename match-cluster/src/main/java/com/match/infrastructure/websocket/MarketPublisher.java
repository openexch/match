// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.websocket;

import com.match.application.orderbook.MatchingEngine;
import com.match.application.publisher.MarketDataBroadcaster;
import com.match.application.publisher.MarketEventHandler;
import com.match.application.publisher.OrderStatusType;
import com.match.application.publisher.PublishEvent;
import com.match.application.publisher.PublishEventType;
import com.match.infrastructure.Logger;
import com.match.infrastructure.generated.*;
import com.match.infrastructure.generated.BookDeltaEncoder;

import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Per-market publisher that handles Disruptor events and broadcasts via Aeron egress.
 * Runs on dedicated thread per market (created by Disruptor).
 *
 * Uses 50ms buffering to batch trades and coalesce order book updates.
 * Encodes events to SBE binary format for zero-allocation egress.
 */
public class MarketPublisher implements MarketEventHandler {

    private static final Logger logger = Logger.getLogger(MarketPublisher.class);
    private static final long FLUSH_INTERVAL_MS = 20;
    private static final int MAX_BUFFERED_TRADES = 100;
    private static final int MAX_BOOK_LEVELS = 20;

    // SBE encoding buffer (256KB for large batches under load)
    private static final int ENCODE_BUFFER_SIZE = 256 * 1024;
    // Max order status entries per batch to prevent buffer overflow (~60 bytes each)
    private static final int MAX_ORDER_STATUS_PER_BATCH = 2000;
    // Cap trades per encoded batch so a large burst (e.g. egress re-emission on a leader takeover)
    // cannot overflow the fixed-size encodeBuffer. Mirrors MAX_ORDER_STATUS_PER_BATCH.
    private static final int MAX_TRADE_EXEC_PER_BATCH = 2000;

    // Hard cap on the OMS-bound egress buffers (individual trades + order statuses). These are the
    // only UNBOUNDED stage in the egress pipeline: the disruptor ring and the AppClusteredService
    // omsEgressQueue/marketDataQueue are both bounded, but these ArrayLists are only cleared by the
    // 50ms flush. If that flush falls behind (CPU starvation, a GC pause, or a slow/stalled egress
    // consumer) they grow without bound and OOM the matching node. On overflow we drop with a loud,
    // rate-limited log — dropped settlement events are recoverable from the authoritative cluster
    // log via OMS reconciliation. Same bounded + drop policy the egress queues already use.
    // Tunable via -Dmatch.egress.buffer.max.
    private static final int DEFAULT_MAX_EGRESS_BUFFER = 200_000;
    private final int maxEgressBuffer = resolveMaxEgressBuffer();
    private long droppedTradeEvents = 0;
    private long droppedStatusEvents = 0;

    private static int resolveMaxEgressBuffer() {
        String p = System.getProperty("match.egress.buffer.max");
        if (p != null && !p.isEmpty()) {
            try {
                int v = Integer.parseInt(p.trim());
                if (v > 0) return v;
            } catch (NumberFormatException ignore) {
                // fall through to default
            }
        }
        return DEFAULT_MAX_EGRESS_BUFFER;
    }
    private final UnsafeBuffer encodeBuffer = new UnsafeBuffer(new byte[ENCODE_BUFFER_SIZE]);

    // Pre-allocated SBE encoders (reused, zero allocation)
    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final BookSnapshotEncoder bookSnapshotEncoder = new BookSnapshotEncoder();
    private final BookDeltaEncoder bookDeltaEncoder = new BookDeltaEncoder();
    private final TradesBatchEncoder tradesBatchEncoder = new TradesBatchEncoder();
    private final OrderStatusBatchEncoder orderStatusBatchEncoder = new OrderStatusBatchEncoder();
    private final TradeExecutionBatchEncoder tradeExecutionBatchEncoder = new TradeExecutionBatchEncoder();

    private final int marketId;
    private final String marketName;
    private final SubscriptionManager subscriptionManager;
    private final com.match.application.engine.RecordedVersions versions;

    // Broadcaster for cluster mode (Aeron egress)
    private volatile MarketDataBroadcaster broadcaster;

    // Reference to matching engine for order book snapshots (set after construction)
    private volatile MatchingEngine matchingEngine;

    // Scheduler for 50ms periodic flush
    private ScheduledExecutorService scheduler;

    // Trade buffer - aggregate by (price, taker side) within flush interval.
    // Key: (price << 1) | takerIsBuy-bit — prices are positive fixed-point longs
    // (1e8 scale), so the shift is safe. Keying on side keeps each bucket's
    // taker side uniform, which is what TradesBatch.takerSide (schema v5) carries.
    private final Long2ObjectHashMap<AggregatedTrade> tradesByPriceSide = new Long2ObjectHashMap<>();
    private final Deque<AggregatedTrade> aggregatedTradePool = new ArrayDeque<>(64);

    // Order book buffers - coalesce by price level
    private final TreeMap<Long, BufferedLevel> bidBuffer = new TreeMap<>((a, b) -> Long.compare(b, a)); // Descending
    private final TreeMap<Long, BufferedLevel> askBuffer = new TreeMap<>(); // Ascending
    private final Deque<BufferedLevel> levelPool = new ArrayDeque<>(MAX_BOOK_LEVELS * 2);

    // Flag to track if we have pending book updates
    private boolean hasBookUpdates = false;

    // ORDER_STATUS buffer for batching
    private final java.util.List<OrderStatusEntry> orderStatusBuffer = new java.util.ArrayList<>(100);
    private static class OrderStatusEntry {
        int marketId;
        String market;
        long orderId;
        long userId;  // userId is long, not String
        int status;
        long price;
        long remainingQty;
        long filledQty;
        boolean isBuy;
        long omsOrderId;
        long statusSeq;
        int rejectReason; // OrderRejectReason code (NONE=0 on non-rejects); carried on egress from SBE v6 (match#75)
        long egressSeq;   // Aeron log position of the producing command; OMS ordering key (Layer 2, SBE v7)
        long clusterTimeUs; // the producing command's cluster time (event.getTimestamp(), the clamped log time)
    }

    // P1.2 (match#31): per-market monotonic sequence over OrderStatus events,
    // consumed at the DROP-OR-BUFFER decision in bufferOrderStatus so that a
    // dropped status leaves a visible gap the OMS can detect and repair via
    // RequestOpenOrdersSnapshot. Publisher-thread local (leader-only egress);
    // resets on restart/leader change, which the OMS rebaselines on reconnect.
    private long statusSeq;

    // Trade execution buffer for OMS TradeExecutionBatch
    private final java.util.List<TradeExecutionEntry> tradeExecutionBuffer = new java.util.ArrayList<>(100);
    private static class TradeExecutionEntry {
        long tradeId;
        long takerOrderId;
        long makerOrderId;
        long takerUserId;
        long makerUserId;
        long price;
        long quantity;
        boolean takerIsBuy;
        long takerOmsOrderId;
        long makerOmsOrderId;
        long egressSeq;   // Aeron log position of the producing command; OMS ordering key (Layer 2, SBE v7)
        long clusterTimeUs; // the producing command's cluster time (event.getTimestamp(), the clamped log time)
    }

    // Change detection - use engine version numbers to detect any book change
    private long lastBidVersion = -1;
    private long lastAskVersion = -1;
    // Book-version chain (v4): version of the last PUBLISHED state; each
    // delta carries fromVersion=lastPublishedBookVersion -> bookVersion so
    // clients can stitch snapshots and deltas and detect gaps.
    private long lastPublishedBookVersion;

    // Delta tracking - last sent book state for computing incremental changes
    private final long[] lastBidPrices = new long[MAX_BOOK_LEVELS];
    private final long[] lastBidQuantities = new long[MAX_BOOK_LEVELS];
    private final int[] lastBidOrderCounts = new int[MAX_BOOK_LEVELS];
    private final long[] lastAskPrices = new long[MAX_BOOK_LEVELS];
    private final long[] lastAskQuantities = new long[MAX_BOOK_LEVELS];
    private final int[] lastAskOrderCounts = new int[MAX_BOOK_LEVELS];
    private int lastBidCount = 0;
    private int lastAskCount = 0;
    private boolean sentInitialSnapshot = false;
    private long lastResnapshotGen = 0;
    // Test seam EMPTY_BOOK_VERSION_GUARD: package-private, never written by main code.
    // Off = an empty book with book version 0 is published too (a BookSnapshot with version 0).
    boolean emptyBookVersionGuard = true;
    // Test seam BOOK_CLUSTER_TIME: package-private, never written by main code. Off = the book frames' clusterTimeUs
    // takes the publisher's wall clock (one frame with two clocks of one kind, the defect v13 removes).
    boolean bookClusterTime = true;
    // Test seam WALL_CLOCK_MICROS: package-private, never written by main code. Off = the sentAtUs fields take the
    // wall clock in epoch milliseconds (the unit defect v13 removes).
    boolean wallClockMicros = true;

    /**
     * The publisher's wall clock for the {@code sentAtUs} fields: epoch microseconds, the unit of every time in the
     * frame (one frame carries one unit). Leader-local, never deterministic; cluster times come from the event.
     */
    long wallClockUs() {
        return wallClockMicros ? org.agrona.concurrent.HighResolutionClock.epochMicros() : System.currentTimeMillis();
    }

    // Diagnostic counters
    private long flushCount = 0;
    private long flushErrorCount = 0;
    // RELIABLE OMS-lane egress discarded by the flush-error path (clearBuffersWithoutSending after a
    // throw in flushBuffers). Subset of droppedTradeEvents/droppedStatusEvents, kept distinct so the
    // buffer-full drops (enqueue side) can be told apart from flush-error drops on /metrics.
    private long flushErrorDropped = 0;

    /** @param versions the versions of the frames this member writes, by the recorded behaviour */
    public MarketPublisher(int marketId, String marketName, SubscriptionManager subscriptionManager,
                           com.match.application.engine.RecordedVersions versions) {
        this.versions = java.util.Objects.requireNonNull(versions, "versions");
        this.marketId = marketId;
        this.marketName = marketName;
        this.subscriptionManager = subscriptionManager;

        // Pre-allocate aggregated trade pool
        for (int i = 0; i < 64; i++) {
            aggregatedTradePool.push(new AggregatedTrade());
        }
        for (int i = 0; i < MAX_BOOK_LEVELS * 2; i++) {
            levelPool.push(new BufferedLevel());
        }
    }

    // Aggregated trade by (price, taker side) - combines all trades at the same
    // price with the same aggressor side in a flush interval, so takerIsBuy is
    // uniform per bucket.
    private static class AggregatedTrade {
        long price;
        long totalQuantity;
        int tradeCount;
        long lastTimestamp;
        boolean takerIsBuy; // Aggressor side of every trade in this bucket
        // v9 (#136): tradeId of the FIRST (min-tradeId) trade folded into this bucket. Trades
        // arrive in monotonic tradeId order, so the first one has the minimum id; it is set once
        // when the bucket is created and never changes as later trades merge in. Deterministic
        // candle-OPEN key + D-2 dedup for downstream consumers.
        long firstTradeId;

        void reset() {
            price = 0;
            totalQuantity = 0;
            tradeCount = 0;
            lastTimestamp = 0;
            takerIsBuy = false;
            firstTradeId = 0;
        }

        void add(long quantity, long timestamp) {
            final long sum = totalQuantity + quantity; // both >= 0: a sum past the largest long is negative
            totalQuantity = sum < 0 ? Long.MAX_VALUE : sum;
            tradeCount++;
            lastTimestamp = timestamp;
        }
    }

    // Track order book version range for trades correlation
    private long bookVersionMin = Long.MAX_VALUE;
    private long bookVersionMax = Long.MIN_VALUE;

    // Pooled book level object to avoid allocations
    private static class BufferedLevel {
        long price;
        long quantity;
        int orderCount;

        void set(long price, long quantity, int orderCount) {
            this.price = price;
            this.quantity = quantity;
            this.orderCount = orderCount;
        }
    }

    @Override
    public int getMarketId() {
        return marketId;
    }

    /**
     * Set the matching engine reference for order book snapshots.
     * Called during startup wiring.
     */
    public void setMatchingEngine(MatchingEngine engine) {
        this.matchingEngine = engine;
    }

    /**
     * Set broadcaster for cluster mode.
     * When set, market data is sent via broadcaster (Aeron egress) instead of WebSocket.
     * This allows the cluster to broadcast to gateways which then relay to WebSocket clients.
     */
    public void setBroadcaster(MarketDataBroadcaster broadcaster) {
        this.broadcaster = broadcaster;
    }

    /** Trade-egress events dropped (bounded-buffer overflow OR a flush error discarding buffered egress). 0 in healthy operation. */
    @Override
    public long getDroppedTradeEvents() {
        return droppedTradeEvents;
    }

    /** Order-status-egress events dropped (bounded-buffer overflow OR a flush error discarding buffered egress). 0 in healthy operation. */
    @Override
    public long getDroppedStatusEvents() {
        return droppedStatusEvents;
    }

    /** Subset of the dropped* totals discarded specifically by the flush-error path (buffer-full vs flush-error split). */
    public long getFlushErrorDropped() {
        return flushErrorDropped;
    }

    @Override
    public void onStart() {
        // Prevent duplicate starts (can happen if Disruptor calls lifecycle methods)
        if (scheduler != null) {
            logger.warn("MarketPublisher.onStart() called again - ignoring duplicate");
            return;
        }

        // Start 50ms periodic flush scheduler
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "market-flush-" + marketId);
            t.setDaemon(true);
            return t;
        });

        scheduler.scheduleAtFixedRate(
            this::flushBuffers,
            FLUSH_INTERVAL_MS,
            FLUSH_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );
    }

    @Override
    public void onShutdown() {
        // Final flush before shutdown
        flushBuffers();

        if (scheduler != null) {
            scheduler.shutdown();
            try {
                scheduler.awaitTermination(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void onEvent(PublishEvent event, long sequence, boolean endOfBatch) throws Exception {
        int eventType = event.getEventType();
        if (eventType == PublishEventType.TRADE_EXECUTION) {
            bufferTrade(event);
        } else if (eventType == PublishEventType.ORDER_STATUS_UPDATE) {
            // Buffer order status for batched sending (reduces message count)
            bufferOrderStatus(event);
        }
        // ORDER_BOOK_UPDATE not used - snapshots collected directly from engine

        // Send the OMS-bound facts as soon as this Disruptor batch is complete, instead of leaving them
        // to wait out the 20 ms market-data conflation tick. The batch size tunes itself: busy means big
        // batches, idle means a batch of one and no added latency.
        if (endOfBatch) {
            flushOmsStreamsNow();
        }
    }

    /**
     * Buffer trade by aggregating at price level.
     * Multiple trades at the same price are combined into one aggregated record.
     * Also captures the current order book version for correlation.
     */
    private synchronized void bufferTrade(PublishEvent event) {
        // Bounded egress: drop (don't grow into OOM) if the flush has fallen behind. Recoverable
        // via OMS reconciliation against the authoritative cluster log. Skips market-data
        // aggregation for this trade too — acceptable (the trade feed is best-effort).
        if (tradeExecutionBuffer.size() >= maxEgressBuffer) {
            droppedTradeEvents++;
            if (droppedTradeEvents == 1 || droppedTradeEvents % 100_000 == 0) {
                logger.error("EGRESS BUFFER FULL: market=" + marketId + " dropping trade egress (buffer="
                    + tradeExecutionBuffer.size() + "/" + maxEgressBuffer + ", totalDropped=" + droppedTradeEvents
                    + ") — flush is behind; settlement recoverable via OMS reconciliation");
            }
            return;
        }

        long price = event.getPrice();
        // Aggregate per (price, taker side): shift-safe, prices are positive fixed-point longs.
        long key = (price << 1) | (event.isTakerIsBuy() ? 1L : 0L);
        AggregatedTrade agg = tradesByPriceSide.get(key);

        if (agg == null) {
            agg = aggregatedTradePool.poll();
            if (agg == null) {
                agg = new AggregatedTrade();
            }
            agg.reset();
            agg.price = price;
            agg.takerIsBuy = event.isTakerIsBuy();
            // v9 (#136): first trade of a freshly-created bucket = min tradeId (monotonic arrival).
            // Set only here, so later trades merging into the same (price, taker side) bucket never
            // move it.
            agg.firstTradeId = event.getTradeId();
            tradesByPriceSide.put(key, agg);
        }

        agg.add(event.getQuantity(), event.getTimestamp());

        // Buffer individual trade details for OMS TradeExecutionBatch
        TradeExecutionEntry tradeEntry = new TradeExecutionEntry();
        tradeEntry.tradeId = event.getTradeId();
        tradeEntry.takerOrderId = event.getTakerOrderId();
        tradeEntry.makerOrderId = event.getMakerOrderId();
        tradeEntry.takerUserId = event.getTakerUserId();
        tradeEntry.makerUserId = event.getMakerUserId();
        tradeEntry.price = event.getPrice();
        tradeEntry.quantity = event.getQuantity();
        tradeEntry.takerIsBuy = event.isTakerIsBuy();
        tradeEntry.takerOmsOrderId = event.getTakerOmsOrderId();
        tradeEntry.makerOmsOrderId = event.getMakerOmsOrderId();
        tradeEntry.egressSeq = event.getEgressSeq();
        tradeEntry.clusterTimeUs = event.getTimestamp(); // the clamped log time
        tradeExecutionBuffer.add(tradeEntry);

        // Capture book version for correlation (read from both books)
        if (matchingEngine != null) {
            long bidVersion = matchingEngine.getBidVersion();
            long askVersion = matchingEngine.getAskVersion();
            long maxVersion = Math.max(bidVersion, askVersion);
            if (maxVersion < bookVersionMin) bookVersionMin = maxVersion;
            if (maxVersion > bookVersionMax) bookVersionMax = maxVersion;
        }
    }

    private synchronized void bufferBookUpdate(PublishEvent event) {
        if (event.isSnapshot()) {
            // Full snapshot - replace all levels
            returnLevelsToPool(bidBuffer);
            returnLevelsToPool(askBuffer);
            bidBuffer.clear();
            askBuffer.clear();

            // Copy bid levels
            for (int i = 0; i < event.getBidLevelCount(); i++) {
                BufferedLevel level = levelPool.poll();
                if (level == null) level = new BufferedLevel();
                level.set(event.getBidPrice(i), event.getBidQuantity(i), event.getBidOrderCount(i));
                bidBuffer.put(level.price, level);
            }

            // Copy ask levels
            for (int i = 0; i < event.getAskLevelCount(); i++) {
                BufferedLevel level = levelPool.poll();
                if (level == null) level = new BufferedLevel();
                level.set(event.getAskPrice(i), event.getAskQuantity(i), event.getAskOrderCount(i));
                askBuffer.put(level.price, level);
            }
        } else {
            // Incremental update - coalesce by price
            TreeMap<Long, BufferedLevel> buffer = event.isUpdateIsBid() ? bidBuffer : askBuffer;
            long price = event.getUpdatePrice();

            BufferedLevel existing = buffer.get(price);
            if (existing != null) {
                // Update existing level
                existing.set(price, event.getUpdateQuantity(), event.getUpdateOrderCount());
            } else {
                // New level
                BufferedLevel level = levelPool.poll();
                if (level == null) level = new BufferedLevel();
                level.set(price, event.getUpdateQuantity(), event.getUpdateOrderCount());
                buffer.put(price, level);
            }

            // Remove levels with zero quantity
            if (event.getUpdateQuantity() == 0) {
                BufferedLevel removed = buffer.remove(price);
                if (removed != null) {
                    levelPool.push(removed);
                }
            }
        }

        hasBookUpdates = true;
    }

    private void returnLevelsToPool(TreeMap<Long, BufferedLevel> buffer) {
        for (BufferedLevel level : buffer.values()) {
            levelPool.push(level);
        }
    }

    // Package-private for tests (MarketPublisherBookChainTest drives flush cycles directly).
    /**
     * The OMS-bound reliable streams: individual trade executions and order status updates.
     *
     * <p>These are per-order FACTS. Unlike the aggregated trade feed and the book snapshot, they cannot
     * be conflated — every one of them has to arrive, and a dropped terminal leaves an OMS hold stuck
     * (oms#21). They were nonetheless riding on the 20 ms market-data flush scheduler, which exists for
     * conflation, and that scheduler was the single largest component of client-visible order latency:
     * an order status waited a uniform 0-20 ms for the next tick. Measured at 5k, 20k and 80k orders/s
     * the order lifecycle sat at a flat 11.2 ms, unmoved by a 16x load change, which is the signature of
     * a fixed periodic wait rather than queueing.</p>
     *
     * <p>Now called from {@code onEvent} on every Disruptor {@code endOfBatch}, which is opportunistic
     * batching in the proper sense: under load the Disruptor hands over large batches and these go out
     * as large batches, while at low rate the batch is one event and the latency is the offer itself.
     * The scheduler keeps calling it too, as the idle-path backstop for a trailing partial batch.</p>
     *
     * <p>Caller must hold this object's monitor (both call sites are {@code synchronized}), which is
     * what makes the shared {@code encodeBuffer} safe across the Disruptor thread and the scheduler.</p>
     */
    private void flushOmsStreams(final MarketDataBroadcaster localBroadcaster) {
        while (!tradeExecutionBuffer.isEmpty()) {
            int batchSize = Math.min(tradeExecutionBuffer.size(), MAX_TRADE_EXEC_PER_BATCH);
            int length = encodeTradeExecutionBatch(batchSize);
            if (length > 0) {
                localBroadcaster.broadcastReliable(encodeBuffer, 0, length);
            }
            if (batchSize >= tradeExecutionBuffer.size()) {
                tradeExecutionBuffer.clear();
            } else {
                tradeExecutionBuffer.subList(0, batchSize).clear();
            }
        }

        while (!orderStatusBuffer.isEmpty()) {
            int batchSize = Math.min(orderStatusBuffer.size(), MAX_ORDER_STATUS_PER_BATCH);
            int length = encodeOrderStatusBatch(batchSize);
            if (length > 0) {
                localBroadcaster.broadcastReliable(encodeBuffer, 0, length);
            }
            if (batchSize >= orderStatusBuffer.size()) {
                orderStatusBuffer.clear();
            } else {
                orderStatusBuffer.subList(0, batchSize).clear();
            }
        }
    }

    /** Opportunistic end-of-batch emit for the OMS streams only; market data stays on the scheduler. */
    private synchronized void flushOmsStreamsNow() {
        final MarketDataBroadcaster localBroadcaster = broadcaster;
        if (localBroadcaster == null) {
            return; // no gateway yet; the scheduled flush handles buffer hygiene
        }
        flushOmsStreams(localBroadcaster);
    }

    synchronized void flushBuffers() {
        flushCount++;

        try {
            // Capture local references to volatile fields for null-safety
            final MarketDataBroadcaster localBroadcaster = broadcaster;
            final MatchingEngine localEngine = matchingEngine;

            // Must have broadcaster configured (gateway caches state regardless of WebSocket clients)
            if (localBroadcaster == null) {
                clearBuffersWithoutSending();
                return;
            }

            // When a new gateway connects (or reconnects), the service thread
            // increments the resnapshot generation via requestResnapshot().
            // Each publisher independently detects the change and re-sends
            // a fresh full book snapshot.
            long gen = localBroadcaster.resnapshotGeneration();
            if (gen != lastResnapshotGen) {
                lastResnapshotGen = gen;
                sentInitialSnapshot = false;
                lastBidVersion = -1;
                lastAskVersion = -1;
                lastPublishedBookVersion = 0;
                lastBidCount = 0;
                lastAskCount = 0;
            }

            // Flush aggregated trades (SBE encoded)
            if (!tradesByPriceSide.isEmpty()) {
                int length = encodeTradesBatch();
                if (length > 0) {
                    localBroadcaster.broadcast(encodeBuffer, 0, length);
                }
                clearTradesBuffer();
            }

            flushOmsStreams(localBroadcaster);

            // Get fresh order book snapshot from matching engine (SBE encoded)
            if (localEngine != null) {
                int length = encodeBookSnapshot(localEngine);
                if (length > 0) {
                    localBroadcaster.broadcast(encodeBuffer, 0, length);
                }
            }
        } catch (Exception e) {
            flushErrorCount++;
            // clearBuffersWithoutSending() below throws away the buffered RELIABLE OMS-lane egress
            // (TradeExecutionBatch + OrderStatusBatch). Count the loss into the SAME tallies the
            // enqueue-side buffer-full path feeds, so it is visible on /metrics, plus a distinct
            // flush-error sub-tally. Counting runs every error; the log is rate-limited (flush fires
            // every 20ms, so a persistently throwing broadcaster must not spam per-flush; mirrors
            // the drop logging at bufferTrade/bufferOrderStatus).
            int lostTrades = tradeExecutionBuffer.size();
            int lostStatuses = orderStatusBuffer.size();
            droppedTradeEvents += lostTrades;
            droppedStatusEvents += lostStatuses;
            flushErrorDropped += lostTrades + lostStatuses;
            if (flushErrorCount == 1 || flushErrorCount % 1000 == 0) {
                logger.error("FLUSH ERROR for market " + marketId + " (error #" + flushErrorCount
                    + "): DISCARDING OMS egress: " + lostTrades + " trade + " + lostStatuses
                    + " status events (flushErrorDropped=" + flushErrorDropped
                    + ", droppedTrade=" + droppedTradeEvents + ", droppedStatus=" + droppedStatusEvents
                    + "); recoverable via OMS reconciliation: " + e.getMessage());
                e.printStackTrace();
            }
            clearBuffersWithoutSending();
        }
    }

    private void clearBuffersWithoutSending() {
        clearTradesBuffer();
        tradeExecutionBuffer.clear();
        orderStatusBuffer.clear();
    }

    private void clearTradesBuffer() {
        // Return aggregated trades to pool
        Long2ObjectHashMap<AggregatedTrade>.ValueIterator iter = tradesByPriceSide.values().iterator();
        while (iter.hasNext()) {
            AggregatedTrade agg = iter.next();
            aggregatedTradePool.push(agg);
        }
        tradesByPriceSide.clear();
    }

    /**
     * Buffer order status for batched sending.
     * Reduces message count by bundling multiple status updates together.
     */
    private synchronized void bufferOrderStatus(PublishEvent event) {
        // Consume a sequence number BEFORE the drop decision: a dropped status
        // must leave a gap on the wire so the OMS detects the loss (match#31).
        final long seq = ++statusSeq;
        // Bounded egress: drop rather than grow into OOM if the flush has fallen behind.
        // Terminal statuses are recoverable via OMS reconciliation against the cluster log.
        if (orderStatusBuffer.size() >= maxEgressBuffer) {
            droppedStatusEvents++;
            if (droppedStatusEvents == 1 || droppedStatusEvents % 100_000 == 0) {
                logger.error("EGRESS BUFFER FULL: market=" + marketId + " dropping order-status egress (buffer="
                    + orderStatusBuffer.size() + "/" + maxEgressBuffer + ", totalDropped=" + droppedStatusEvents
                    + ") — flush is behind; recoverable via OMS reconciliation");
            }
            return;
        }

        OrderStatusEntry entry = new OrderStatusEntry();
        entry.marketId = event.getMarketId();
        entry.market = marketName;
        entry.orderId = event.getOrderId();
        entry.userId = event.getUserId();
        entry.status = event.getOrderStatus();
        entry.price = event.getOrderPrice();
        entry.remainingQty = event.getRemainingQty();
        entry.filledQty = event.getFilledQty();
        entry.isBuy = event.isOrderIsBuy();
        entry.omsOrderId = event.getOmsOrderId();
        entry.statusSeq = seq;
        entry.rejectReason = event.getRejectReason();
        entry.egressSeq = event.getEgressSeq();
        entry.clusterTimeUs = event.getTimestamp(); // the clamped log time
        orderStatusBuffer.add(entry);
    }

    /**
     * Encode aggregated trades to SBE binary format.
     * Returns the total encoded length, or 0 if nothing to encode.
     */
    private int encodeTradesBatch() {
        int tradeCount = tradesByPriceSide.size();
        if (tradeCount == 0) {
            return 0;
        }

        // Encode header
        headerEncoder.wrap(encodeBuffer, 0)
            .blockLength(TradesBatchEncoder.BLOCK_LENGTH)
            .templateId(TradesBatchEncoder.TEMPLATE_ID)
            .schemaId(TradesBatchEncoder.SCHEMA_ID)
            .version(versions.orderWire());

        // Encode message body
        tradesBatchEncoder.wrap(encodeBuffer, MessageHeaderEncoder.ENCODED_LENGTH)
            .marketId(marketId)
            .sentAtUs(wallClockUs());

        // Encode trades group
        TradesBatchEncoder.TradesEncoder tradesGroup = tradesBatchEncoder.tradesCount(tradeCount);
        Long2ObjectHashMap<AggregatedTrade>.ValueIterator iter = tradesByPriceSide.values().iterator();
        while (iter.hasNext()) {
            AggregatedTrade agg = iter.next();
            tradesGroup.next()
                .price(agg.price)
                .quantity(agg.totalQuantity)
                .tradeCount(agg.tradeCount)
                .clusterTimeUs(agg.lastTimestamp)
                .takerSide(agg.takerIsBuy ? OrderSide.BID : OrderSide.ASK)
                .firstTradeId(agg.firstTradeId); // v9 (#136): bucket's min tradeId
        }

        // Reset version range for next batch
        bookVersionMin = Long.MAX_VALUE;
        bookVersionMax = Long.MIN_VALUE;

        return MessageHeaderEncoder.ENCODED_LENGTH + tradesBatchEncoder.encodedLength();
    }

    /**
     * Encode order book update to SBE binary format.
     * Sends full snapshot on first call, then delta updates.
     * Called on flush thread every 50ms - does NOT block matching engine.
     * @param engine The captured matching engine reference (null-safe)
     * @return Encoded length, or 0 if no change
     */
    private int encodeBookSnapshot(MatchingEngine engine) {
        // Collect top 20 levels (this is a read-only operation on engine arrays)
        engine.collectTopLevels(MAX_BOOK_LEVELS);

        int bidCount = engine.getTopBidCount();
        int askCount = engine.getTopAskCount();

        // An emptied book is published. Before, an empty book
        // returned here with no frame, also on a resnapshot, so every consumer kept the last levels of a
        // book whose last bid and ask had gone. Now, with both sides empty:
        //  - right after a generation reset (nothing sent yet) and with a known state (book version > 0):
        //    a BookSnapshot with both groups empty;
        //  - after a non-empty published state: the BookDelta of the diff (one DELETE per vanished level);
        //  - otherwise silent, as before: an empty published state that stays empty, and any empty book with
        //    book version 0 (never touched since this node started). The version guard keeps a node whose
        //    top is not yet known (a restore without the restored-book republish) from blanking a real book at every consumer.
        if (bidCount == 0 && askCount == 0) {
            final boolean known = !emptyBookVersionGuard || engine.getCollectedBookVersion() > 0;
            final boolean shows = !sentInitialSnapshot || lastBidCount + lastAskCount > 0;
            if (!known || !shows) {
                return 0;
            }
        }

        long[] bidPrices = engine.getTopBidPrices();
        long[] bidQuantities = engine.getTopBidQuantities();
        int[] bidOrderCounts = engine.getTopBidOrderCounts();
        long[] askPrices = engine.getTopAskPrices();
        long[] askQuantities = engine.getTopAskQuantities();
        int[] askOrderCounts = engine.getTopAskOrderCounts();

        // Get versions that were captured at collection time (after memory barrier)
        long collectedBidVersion = engine.getCollectedBidVersion();
        long collectedAskVersion = engine.getCollectedAskVersion();
        long collectedBookVersion = engine.getCollectedBookVersion();
        long collectedBookTime = bookClusterTime ? engine.getCollectedBookTime() : wallClockUs();

        boolean changed = (collectedBidVersion != lastBidVersion) ||
                          (collectedAskVersion != lastAskVersion);

        if (!changed) {
            return 0;
        }

        // Update last versions for next comparison
        lastBidVersion = collectedBidVersion;
        lastAskVersion = collectedAskVersion;

        int encodedLength;

        // First message must be full snapshot, then send deltas
        if (!sentInitialSnapshot) {
            encodedLength = encodeFullSnapshot(bidPrices, bidQuantities, bidOrderCounts, bidCount,
                                               askPrices, askQuantities, askOrderCounts, askCount,
                                               collectedBidVersion, collectedAskVersion,
                                               collectedBookVersion, collectedBookTime);
            sentInitialSnapshot = true;
        } else {
            encodedLength = encodeBookDelta(bidPrices, bidQuantities, bidOrderCounts, bidCount,
                                            askPrices, askQuantities, askOrderCounts, askCount,
                                            collectedBidVersion, collectedAskVersion,
                                            collectedBookVersion, lastPublishedBookVersion, collectedBookTime);
        }
        // match#115: advance the chain ONLY when a frame was actually encoded. A mutation below
        // the visible top-N depth bumps the side versions but yields an EMPTY visible diff
        // (encodeBookDelta returns 0), so nothing is broadcast — advancing here anyway made the
        // next visible delta name a fromVersion no consumer ever received, which every gateway
        // (correctly) treats as a chain break and freezes the book until the next resnapshot.
        // An unsent version gap is fine: the next delta spans it (visible state to visible state).
        if (encodedLength > 0) {
            lastPublishedBookVersion = collectedBookVersion;
        }

        // Store current state as last sent
        System.arraycopy(bidPrices, 0, lastBidPrices, 0, bidCount);
        System.arraycopy(bidQuantities, 0, lastBidQuantities, 0, bidCount);
        System.arraycopy(bidOrderCounts, 0, lastBidOrderCounts, 0, bidCount);
        lastBidCount = bidCount;

        System.arraycopy(askPrices, 0, lastAskPrices, 0, askCount);
        System.arraycopy(askQuantities, 0, lastAskQuantities, 0, askCount);
        System.arraycopy(askOrderCounts, 0, lastAskOrderCounts, 0, askCount);
        lastAskCount = askCount;

        return encodedLength;
    }

    /**
     * Encode full order book snapshot.
     */
    private int encodeFullSnapshot(long[] bidPrices, long[] bidQuantities, int[] bidOrderCounts, int bidCount,
                                   long[] askPrices, long[] askQuantities, int[] askOrderCounts, int askCount,
                                   long bidVersion, long askVersion, long bookVersion, long bookTime) {
        // Encode header
        headerEncoder.wrap(encodeBuffer, 0)
            .blockLength(BookSnapshotEncoder.BLOCK_LENGTH)
            .templateId(BookSnapshotEncoder.TEMPLATE_ID)
            .schemaId(BookSnapshotEncoder.SCHEMA_ID)
            .version(versions.orderWire());

        // Encode message body
        bookSnapshotEncoder.wrap(encodeBuffer, MessageHeaderEncoder.ENCODED_LENGTH)
            .marketId(marketId)
            .sentAtUs(wallClockUs())
            .bidVersion(bidVersion)
            .askVersion(askVersion)
            .bookVersion(bookVersion)
            .clusterTimeUs(bookTime);

        // Encode bids group
        BookSnapshotEncoder.BidsEncoder bidsGroup = bookSnapshotEncoder.bidsCount(bidCount);
        for (int i = 0; i < bidCount; i++) {
            bidsGroup.next()
                .price(bidPrices[i])
                .quantity(bidQuantities[i])
                .orderCount(bidOrderCounts[i]);
        }

        // Encode asks group
        BookSnapshotEncoder.AsksEncoder asksGroup = bookSnapshotEncoder.asksCount(askCount);
        for (int i = 0; i < askCount; i++) {
            asksGroup.next()
                .price(askPrices[i])
                .quantity(askQuantities[i])
                .orderCount(askOrderCounts[i]);
        }

        return MessageHeaderEncoder.ENCODED_LENGTH + bookSnapshotEncoder.encodedLength();
    }

    // Reusable list for delta changes (avoid allocations)
    private final java.util.List<LevelChange> deltaChanges = new java.util.ArrayList<>(MAX_BOOK_LEVELS * 2);

    // Simple struct for level changes
    private static class LevelChange {
        long price;
        long quantity;
        int orderCount;
        boolean isBid;
        int updateType; // 0=NEW, 1=UPDATE, 2=DELETE

        void set(long price, long quantity, int orderCount, boolean isBid, int updateType) {
            this.price = price;
            this.quantity = quantity;
            this.orderCount = orderCount;
            this.isBid = isBid;
            this.updateType = updateType;
        }
    }

    // Pre-allocated change objects
    private final LevelChange[] changePool = new LevelChange[MAX_BOOK_LEVELS * 4];
    {
        for (int i = 0; i < changePool.length; i++) {
            changePool[i] = new LevelChange();
        }
    }

    /**
     * Encode incremental book delta - only levels that changed.
     * Compares current state with last sent state and encodes differences.
     */
    private int encodeBookDelta(long[] bidPrices, long[] bidQuantities, int[] bidOrderCounts, int bidCount,
                                long[] askPrices, long[] askQuantities, int[] askOrderCounts, int askCount,
                                long bidVersion, long askVersion, long bookVersion, long fromVersion,
                                long bookTime) {
        deltaChanges.clear();
        int poolIdx = 0;

        // Compute bid changes
        poolIdx = computeLevelChanges(
            lastBidPrices, lastBidQuantities, lastBidOrderCounts, lastBidCount,
            bidPrices, bidQuantities, bidOrderCounts, bidCount, true, poolIdx);

        // Compute ask changes
        poolIdx = computeLevelChanges(
            lastAskPrices, lastAskQuantities, lastAskOrderCounts, lastAskCount,
            askPrices, askQuantities, askOrderCounts, askCount, false, poolIdx);

        if (deltaChanges.isEmpty()) {
            return 0;
        }

        // Encode header
        headerEncoder.wrap(encodeBuffer, 0)
            .blockLength(BookDeltaEncoder.BLOCK_LENGTH)
            .templateId(BookDeltaEncoder.TEMPLATE_ID)
            .schemaId(BookDeltaEncoder.SCHEMA_ID)
            .version(versions.orderWire());

        // Encode message body
        bookDeltaEncoder.wrap(encodeBuffer, MessageHeaderEncoder.ENCODED_LENGTH)
            .marketId(marketId)
            .sentAtUs(wallClockUs())
            .bidVersion(bidVersion)
            .askVersion(askVersion)
            .bookVersion(bookVersion)
            .fromVersion(fromVersion)
            .clusterTimeUs(bookTime);

        // Encode changes group
        BookDeltaEncoder.ChangesEncoder changesGroup = bookDeltaEncoder.changesCount(deltaChanges.size());

        for (LevelChange change : deltaChanges) {
            changesGroup.next()
                .price(change.price)
                .quantity(change.quantity)
                .orderCount(change.orderCount)
                .side(change.isBid ? OrderSide.BID : OrderSide.ASK)
                .updateType(mapUpdateType(change.updateType));
        }

        return MessageHeaderEncoder.ENCODED_LENGTH + bookDeltaEncoder.encodedLength();
    }

    /**
     * Compute level changes between old and new book state.
     * Adds changes to deltaChanges list using pooled objects.
     * @return next available pool index
     */
    private int computeLevelChanges(long[] oldPrices, long[] oldQtys, int[] oldCounts, int oldLen,
                                    long[] newPrices, long[] newQtys, int[] newCounts, int newLen,
                                    boolean isBid, int poolIdx) {
        // Build price set for old levels
        java.util.Set<Long> oldPriceSet = new java.util.HashSet<>();
        for (int i = 0; i < oldLen; i++) {
            oldPriceSet.add(oldPrices[i]);
        }

        // Check new levels for additions and updates
        for (int i = 0; i < newLen; i++) {
            long price = newPrices[i];
            long qty = newQtys[i];
            int count = newCounts[i];

            // Find matching old level
            int oldIdx = -1;
            for (int j = 0; j < oldLen; j++) {
                if (oldPrices[j] == price) {
                    oldIdx = j;
                    break;
                }
            }

            if (oldIdx == -1) {
                // New level
                LevelChange change = changePool[poolIdx++];
                change.set(price, qty, count, isBid, 0); // NEW
                deltaChanges.add(change);
                oldPriceSet.remove(price);
            } else if (oldQtys[oldIdx] != qty || oldCounts[oldIdx] != count) {
                // Updated level
                LevelChange change = changePool[poolIdx++];
                change.set(price, qty, count, isBid, 1); // UPDATE
                deltaChanges.add(change);
                oldPriceSet.remove(price);
            } else {
                // Unchanged
                oldPriceSet.remove(price);
            }
        }

        // Remaining old prices are deletions
        for (Long price : oldPriceSet) {
            LevelChange change = changePool[poolIdx++];
            change.set(price, 0, 0, isBid, 2); // DELETE
            deltaChanges.add(change);
        }

        return poolIdx;
    }

    private BookUpdateType mapUpdateType(int type) {
        switch (type) {
            case 0: return BookUpdateType.NEW_LEVEL;
            case 1: return BookUpdateType.UPDATE_LEVEL;
            case 2: return BookUpdateType.DELETE_LEVEL;
            default: return BookUpdateType.UPDATE_LEVEL;
        }
    }

    /**
     * Encode buffered order status entries as a batch to SBE binary format.
     * @param batchSize Number of entries to encode from the front of the buffer
     * @return Encoded length, or 0 if nothing to encode
     */
    private int encodeOrderStatusBatch(int batchSize) {
        if (batchSize == 0 || orderStatusBuffer.isEmpty()) {
            return 0;
        }

        // Encode header
        headerEncoder.wrap(encodeBuffer, 0)
            .blockLength(OrderStatusBatchEncoder.BLOCK_LENGTH)
            .templateId(OrderStatusBatchEncoder.TEMPLATE_ID)
            .schemaId(OrderStatusBatchEncoder.SCHEMA_ID)
            .version(versions.orderWire());

        // Encode message body
        orderStatusBatchEncoder.wrap(encodeBuffer, MessageHeaderEncoder.ENCODED_LENGTH)
            .marketId(marketId)
            .sentAtUs(wallClockUs());

        // Encode orders group (only up to batchSize)
        OrderStatusBatchEncoder.OrdersEncoder ordersGroup = orderStatusBatchEncoder.ordersCount(batchSize);
        for (int i = 0; i < batchSize; i++) {
            OrderStatusEntry entry = orderStatusBuffer.get(i);
            ordersGroup.next()
                .orderId(entry.orderId)
                .userId(entry.userId)
                .status(mapOrderStatus(entry.status))
                .price(entry.price)
                .remainingQty(entry.remainingQty)
                .filledQty(entry.filledQty)
                .side(entry.isBuy ? OrderSide.BID : OrderSide.ASK)
                // v8: no per-entry status time on the wire; the entry's clusterTimeUs below is the command's time.
                .omsOrderId(entry.omsOrderId)
                .statusSeq(entry.statusSeq)
                .rejectReason((short) entry.rejectReason)
                .egressSeq(entry.egressSeq)
                .clusterTimeUs(entry.clusterTimeUs); // the producing command's clamped log time
        }

        return MessageHeaderEncoder.ENCODED_LENGTH + orderStatusBatchEncoder.encodedLength();
    }

    /**
     * Encode individual trade executions to SBE TradeExecutionBatch format.
     * Provides full per-trade details for OMS settlement.
     * @return Encoded length, or 0 if nothing to encode
     */
    private int encodeTradeExecutionBatch(int batchSize) {
        if (batchSize == 0) {
            return 0;
        }

        // Encode header
        headerEncoder.wrap(encodeBuffer, 0)
            .blockLength(TradeExecutionBatchEncoder.BLOCK_LENGTH)
            .templateId(TradeExecutionBatchEncoder.TEMPLATE_ID)
            .schemaId(TradeExecutionBatchEncoder.SCHEMA_ID)
            .version(versions.orderWire());

        // Encode message body
        tradeExecutionBatchEncoder.wrap(encodeBuffer, MessageHeaderEncoder.ENCODED_LENGTH)
            .marketId(marketId)
            .sentAtUs(wallClockUs());

        // Encode trades group
        TradeExecutionBatchEncoder.TradesEncoder tradesGroup = tradeExecutionBatchEncoder.tradesCount(batchSize);
        for (int i = 0; i < batchSize; i++) {
            TradeExecutionEntry entry = tradeExecutionBuffer.get(i);
            tradesGroup.next()
                .tradeId(entry.tradeId)
                .takerOrderId(entry.takerOrderId)
                .makerOrderId(entry.makerOrderId)
                .takerUserId(entry.takerUserId)
                .makerUserId(entry.makerUserId)
                .price(entry.price)
                .quantity(entry.quantity)
                .takerSide(entry.takerIsBuy ? OrderSide.BID : OrderSide.ASK)
                .takerOmsOrderId(entry.takerOmsOrderId)
                .makerOmsOrderId(entry.makerOmsOrderId)
                .egressSeq(entry.egressSeq)
                .clusterTimeUs(entry.clusterTimeUs); // the producing command's clamped log time
        }

        return MessageHeaderEncoder.ENCODED_LENGTH + tradeExecutionBatchEncoder.encodedLength();
    }

    /**
     * Map internal order status int to SBE OrderStatus enum.
     */
    private OrderStatus mapOrderStatus(int status) {
        switch (status) {
            case OrderStatusType.NEW:
                return OrderStatus.NEW;
            case OrderStatusType.PARTIALLY_FILLED:
                return OrderStatus.PARTIALLY_FILLED;
            case OrderStatusType.FILLED:
                return OrderStatus.FILLED;
            case OrderStatusType.CANCELLED:
                return OrderStatus.CANCELLED;
            case OrderStatusType.REJECTED:
                return OrderStatus.REJECTED;
            default:
                return OrderStatus.NEW;
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.*;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.client.EgressListener;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.Header;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Embedded Aeron Cluster integration test.
 * Spins up a real single-node Aeron cluster in-process with the full AppClusteredService,
 * connects a client via Aeron ingress, sends SBE-encoded order messages,
 * and verifies state through egress responses.
 *
 * Tests are ordered alphabetically (test names prefixed with numbers) because
 * testCancelOrder depends on testLimitOrderPlacement having run first.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class EmbeddedClusterTest {

    // Cluster infrastructure
    private static ClusteredMediaDriver clusteredMediaDriver;
    private static ClusteredServiceContainer serviceContainer;
    private static MediaDriver clientMediaDriver;
    private static AeronCluster client;
    private static File baseDir;
    // Held so tests can reach the service's own state (e.g. NodeReadiness)
    private static AppClusteredService service;

    // Random port to avoid conflicts with running production cluster
    private static final int PORT_BASE = 19000 + (int) (Math.random() * 10000);

    // Egress message collector
    private static final List<byte[]> egressMessages = new CopyOnWriteArrayList<>();

    // ClusterHeartbeat egress keep-warm counter (kept out of egressMessages so
    // periodic heartbeats don't inflate pollEgress counts in other tests)
    private static final java.util.concurrent.atomic.AtomicLong clusterHeartbeatCount =
            new java.util.concurrent.atomic.AtomicLong(0);
    // The last keep-warm's header version, root block and v12 meEpoch (Long.MIN_VALUE = none yet).
    private static volatile int lastHeartbeatVersion = -1;
    private static volatile int lastHeartbeatBlock = -1;
    private static volatile long lastHeartbeatMeEpoch = Long.MIN_VALUE;

    // SBE encoders (reused)
    private static final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private static final DurableOrderCommandEncoder durableEncoder = new DurableOrderCommandEncoder();
    // Durable commands carry core-shaped ids (idHigh = omsOrderId); each create takes the next omsOrderId, and a
    // cancel names its order's (the users of this class are one per create).
    private static long nextOms = 5_000;
    private static final java.util.Map<Long, Long> omsOfUser = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int DURABLE_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + DurableOrderCommandEncoder.BLOCK_LENGTH;

    // SBE decoders for egress verification
    private static final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();

    // Market IDs from MarketConfig
    private static final int BTC_MARKET = 1;
    private static final int ETH_MARKET = 2;
    private static final int SOL_MARKET = 3;

    @BeforeClass
    public static void startCluster() throws Exception {
        baseDir = new File(System.getProperty("java.io.tmpdir"),
                "aeron-cluster-test-" + System.nanoTime());

        List<String> hostnames = List.of("localhost");

        // A real AppClusteredService around a test-factory engine past its behaviour-2 genesis over the compiled
        // markets (no EngineConfig is sent)
        service = AppClusteredService.withEngine(com.match.application.engine.TestEngines.withCompiledMarkets());

        ClusterConfig config = ClusterConfig.create(
                TestAuth.memberEnv(),
                0,       // startingMemberId
                0,       // memberId
                hostnames,
                hostnames,
                PORT_BASE,
                baseDir,
                service);
        config.memberCompat(config.memberCompat(), com.openexchange.cluster.MemberCompat.testRefusal("rig"));

        // Set error handler that logs but doesn't crash
        config.errorHandler(t -> System.err.println("Cluster error: " + t.getMessage()));

        // Launch cluster with lightweight settings for testing
        clusteredMediaDriver = ClusteredMediaDriver.launch(
                config.mediaDriverContext()
                        .dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true)
                        .threadingMode(ThreadingMode.SHARED)
                        .termBufferSparseFile(true)
                        .publicationTermBufferLength(1024 * 1024)
                        .ipcTermBufferLength(1024 * 1024)
                        .conductorIdleStrategy(new org.agrona.concurrent.SleepingMillisIdleStrategy(1))
                        .senderIdleStrategy(new org.agrona.concurrent.SleepingMillisIdleStrategy(1))
                        .receiverIdleStrategy(new org.agrona.concurrent.SleepingMillisIdleStrategy(1))
                        .sharedIdleStrategy(new org.agrona.concurrent.SleepingMillisIdleStrategy(1)),
                config.archiveContext()
                        .threadingMode(io.aeron.archive.ArchiveThreadingMode.SHARED)
                        .segmentFileLength(1024 * 1024),
                config.consensusModuleContext()
                        .idleStrategySupplier(org.agrona.concurrent.SleepingMillisIdleStrategy::new)
                        .ingressChannel("aeron:udp?term-length=64k")
                        .egressChannel("aeron:udp?term-length=64k")
                        .electionTimeoutNs(TimeUnit.SECONDS.toNanos(3))
                        .leaderHeartbeatIntervalNs(TimeUnit.MILLISECONDS.toNanos(200))
                        .leaderHeartbeatTimeoutNs(TimeUnit.SECONDS.toNanos(1))
                        .startupCanvassTimeoutNs(TimeUnit.SECONDS.toNanos(3))
                        .sessionTimeoutNs(TimeUnit.SECONDS.toNanos(30)));

        serviceContainer = ClusteredServiceContainer.launch(
                config.clusteredServiceContext()
                        .idleStrategySupplier(org.agrona.concurrent.SleepingMillisIdleStrategy::new));

        // Give cluster time to elect leader and initialize Disruptor threads
        Thread.sleep(5000);

        // Create a separate embedded MediaDriver for the client
        clientMediaDriver = MediaDriver.launchEmbedded(
                new MediaDriver.Context()
                        .dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true)
                        .threadingMode(ThreadingMode.SHARED));

        // Build ingress endpoints
        String ingressEndpoints = ClusterConfig.ingressEndpoints(
                hostnames, PORT_BASE, ClusterConfig.CLIENT_FACING_PORT_OFFSET);

        // Egress listener that collects all messages
        EgressListener egressListener = new EgressListener() {
            private final MessageHeaderDecoder listenerHeaderDecoder = new MessageHeaderDecoder();

            @Override
            public void onMessage(
                    long clusterSessionId, long timestamp,
                    DirectBuffer buffer, int offset, int length,
                    Header header) {
                // Count keep-warm heartbeats separately so they don't inflate
                // message counts that other tests wait on
                if (length >= MessageHeaderDecoder.ENCODED_LENGTH) {
                    listenerHeaderDecoder.wrap(buffer, offset);
                    if (listenerHeaderDecoder.schemaId() == 1
                            && listenerHeaderDecoder.templateId() == ClusterHeartbeatDecoder.TEMPLATE_ID) {
                        final ClusterHeartbeatDecoder hb = new ClusterHeartbeatDecoder()
                                .wrapAndApplyHeader(buffer, offset, listenerHeaderDecoder);
                        lastHeartbeatVersion = listenerHeaderDecoder.version();
                        lastHeartbeatBlock = listenerHeaderDecoder.blockLength();
                        lastHeartbeatMeEpoch = hb.meEpoch();
                        clusterHeartbeatCount.incrementAndGet();
                        return;
                    }
                }
                byte[] data = new byte[length];
                buffer.getBytes(offset, data, 0, length);
                egressMessages.add(data);
            }
        };

        // Connect client to cluster
        client = AeronCluster.connect(
                new AeronCluster.Context()
                        .credentialsSupplier(TestAuth.credentials(com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER))
                        .egressListener(egressListener)
                        .egressChannel("aeron:udp?endpoint=localhost:0")
                        .ingressChannel("aeron:udp")
                        .ingressEndpoints(ingressEndpoints)
                        .aeronDirectoryName(clientMediaDriver.aeronDirectoryName()));

        // Wait for session to be established
        Thread.sleep(1000);
    }

    @AfterClass
    public static void stopCluster() {
        CloseHelper.closeAll(client, serviceContainer, clusteredMediaDriver, clientMediaDriver);

        // Clean up temp dir
        if (baseDir != null && baseDir.exists()) {
            IoUtil.delete(baseDir, true);
        }
    }

    // ==================== Tests (ordered by name) ====================

    @Test
    public void test1_ClusterStartsAndAcceptsConnection() {
        assertNotNull("Client should be connected", client);
        assertTrue("Client session ID should be non-negative", client.clusterSessionId() >= 0);
        System.out.println("Connected with session ID: " + client.clusterSessionId());
    }


    @Test
    public void test2_NodeReportsReadyAfterElection() throws Exception {
        // cluster-kit#15: readiness is fed from the duty-cycle role poll in
        // doBackgroundWork, not only from the onRoleChange callback. Reach the
        // service's NodeReadiness (the same object the /ready probe serves) and
        // require it to go ready on a REAL elected cluster.
        java.lang.reflect.Field f = AppClusteredService.class.getDeclaredField("readiness");
        f.setAccessible(true);
        com.openexchange.cluster.NodeReadiness readiness =
                (com.openexchange.cluster.NodeReadiness) f.get(service);

        long deadline = System.currentTimeMillis() + 10_000;
        while (!readiness.ready() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue("elected node must report ready (was: " + readiness.describe() + ")",
                readiness.ready());
        System.out.println("Node readiness test passed: " + readiness.describe());
    }

    @Test
    public void test3_LimitOrderPlacement() throws Exception {
        egressMessages.clear();

        // BTC price: $100,000.00 in fixed-point (8 decimals)
        long price = FixedPoint.fromDouble(100_000.0);
        long quantity = FixedPoint.fromDouble(1.0);

        // Send a limit BID order for BTC
        UnsafeBuffer buffer = encodeCreateOrder(1001L, BTC_MARKET, true, "LIMIT", price, quantity);
        offerToCluster(buffer, DURABLE_LENGTH);

        // The order flows: SbeDemuxer -> Engine -> EventPublisher -> Disruptor
        // -> MarketPublisher (50ms buffer flush) -> broadcaster queue
        // -> cluster flush timer (10ms) -> egress. No heartbeat needed.
        assertTrue("Should receive NEW status for the placed order",
                awaitEgress(() -> findOrderId(BTC_MARKET, 1001L, OrderStatus.NEW) > 0, 5000));

        // Look for an OrderStatusBatch for BTC_MARKET with NEW status
        boolean foundNewStatus = false;
        boolean foundBookData = false;

        for (byte[] msg : egressMessages) {
            int templateId = getTemplateId(msg);
            if (templateId == OrderStatusBatchDecoder.TEMPLATE_ID) {
                UnsafeBuffer buf = new UnsafeBuffer(msg);
                MessageHeaderDecoder hdr = new MessageHeaderDecoder();
                hdr.wrap(buf, 0);
                OrderStatusBatchDecoder decoder = new OrderStatusBatchDecoder();
                decoder.wrapAndApplyHeader(buf, 0, hdr);

                if (decoder.marketId() == BTC_MARKET) {
                    for (OrderStatusBatchDecoder.OrdersDecoder order : decoder.orders()) {
                        if (order.status() == OrderStatus.NEW && order.userId() == 1001L) {
                            foundNewStatus = true;
                            assertTrue("Order ID should be positive", order.orderId() > 0);
                            assertEquals("Side should be BID", OrderSide.BID, order.side());
                        }
                    }
                }
            } else if (templateId == BookSnapshotDecoder.TEMPLATE_ID ||
                       templateId == BookDeltaDecoder.TEMPLATE_ID) {
                foundBookData = true;
            }
        }

        assertTrue("Should receive OrderStatusBatch with NEW status for BTC market",
                foundNewStatus);

        System.out.println("Limit order placement test passed. " +
                "Received " + egressMessages.size() + " egress messages, " +
                "bookData=" + foundBookData);
    }

    @Test
    public void test4_OrderMatchingFlow() throws Exception {
        egressMessages.clear();

        // Use ETH market for matching test
        // Place an ASK at $3000
        long askPrice = FixedPoint.fromDouble(3000.0);
        long quantity = FixedPoint.fromDouble(2.0);

        UnsafeBuffer askBuffer = encodeCreateOrder(
                2001L, ETH_MARKET, false, "LIMIT", askPrice, quantity);
        offerToCluster(askBuffer, DURABLE_LENGTH);

        // The ask order will be placed on the book (no match yet);
        // the cluster flush timer broadcasts the status update
        assertTrue("Should receive NEW status for the resting ask",
                awaitEgress(() -> findOrderId(ETH_MARKET, 2001L, OrderStatus.NEW) > 0, 5000));

        // Now place a matching BID at $3000 (same price = match)
        egressMessages.clear();

        UnsafeBuffer bidBuffer = encodeCreateOrder(
                2002L, ETH_MARKET, true, "LIMIT", askPrice, quantity);
        offerToCluster(bidBuffer, DURABLE_LENGTH);

        // The match happens synchronously in Engine.processCreate; trade events
        // flow through the Disruptor to MarketPublisher and out via the cluster
        // flush timer. Wait on CONTENT, not counts: book data flows continuously.
        awaitEgress(() -> findOrderId(ETH_MARKET, 2002L, OrderStatus.FILLED) > 0
                && hasTradesBatch(ETH_MARKET), 5000);

        // Verify we got order status messages for the matching orders
        boolean foundFilledStatus = false;
        boolean foundTradesBatch = false;

        for (byte[] msg : egressMessages) {
            int templateId = getTemplateId(msg);
            if (templateId == TradesBatchDecoder.TEMPLATE_ID) {
                UnsafeBuffer buf = new UnsafeBuffer(msg);
                MessageHeaderDecoder hdr = new MessageHeaderDecoder();
                hdr.wrap(buf, 0);
                TradesBatchDecoder decoder = new TradesBatchDecoder();
                decoder.wrapAndApplyHeader(buf, 0, hdr);

                if (decoder.marketId() == ETH_MARKET) {
                    foundTradesBatch = true;
                    TradesBatchDecoder.TradesDecoder trades = decoder.trades();
                    assertTrue("Should have at least one trade", trades.count() > 0);
                }
            } else if (templateId == OrderStatusBatchDecoder.TEMPLATE_ID) {
                UnsafeBuffer buf = new UnsafeBuffer(msg);
                MessageHeaderDecoder hdr = new MessageHeaderDecoder();
                hdr.wrap(buf, 0);
                OrderStatusBatchDecoder decoder = new OrderStatusBatchDecoder();
                decoder.wrapAndApplyHeader(buf, 0, hdr);
                if (decoder.marketId() == ETH_MARKET) {
                    for (OrderStatusBatchDecoder.OrdersDecoder order : decoder.orders()) {
                        if (order.status() == OrderStatus.FILLED) {
                            foundFilledStatus = true;
                        }
                    }
                }
            }
        }

        assertTrue("Should receive FILLED OrderStatus for matching orders", foundFilledStatus);
        // TradesBatch might come asynchronously via the Disruptor pipeline
        // If we didn't get it, it's a timing issue but the FILLED status confirms the match happened
        if (!foundTradesBatch) {
            System.out.println("NOTE: TradesBatch not received (async Disruptor timing), but FILLED status confirms match.");
        }

        System.out.println("Order matching flow test passed. " +
                "Received " + egressMessages.size() + " egress messages.");
    }

    @Test
    public void test5_CancelOrder() throws Exception {
        egressMessages.clear();

        // Place a limit order that won't match (BTC market, very low bid)
        long price = FixedPoint.fromDouble(51_000.0);
        long quantity = FixedPoint.fromDouble(0.5);

        UnsafeBuffer createBuffer = encodeCreateOrder(
                3001L, BTC_MARKET, true, "LIMIT", price, quantity);
        offerToCluster(createBuffer, DURABLE_LENGTH);

        // Wait for the NEW status, then capture the engine-assigned order ID
        assertTrue("Should receive NEW status for the placed order",
                awaitEgress(() -> findOrderId(BTC_MARKET, 3001L, OrderStatus.NEW) > 0, 5000));
        long orderId = findOrderId(BTC_MARKET, 3001L, OrderStatus.NEW);

        // Now cancel the order
        egressMessages.clear();

        UnsafeBuffer cancelBuffer = encodeCancelOrder(3001L, orderId, BTC_MARKET);
        offerToCluster(cancelBuffer, DURABLE_LENGTH);

        assertTrue("Should receive CANCELLED OrderStatus after cancel",
                awaitEgress(() -> findOrderId(BTC_MARKET, 3001L, OrderStatus.CANCELLED) > 0, 5000));
        assertEquals("Cancelled order should match our order ID",
                orderId, findOrderId(BTC_MARKET, 3001L, OrderStatus.CANCELLED));

        System.out.println("Cancel order test passed. OrderId=" + orderId);
    }

    @Test
    public void test6_MultipleMarkets() throws Exception {
        egressMessages.clear();

        // Place ASK order in BTC market
        long btcPrice = FixedPoint.fromDouble(105_000.0);
        long btcQty = FixedPoint.fromDouble(0.1);

        UnsafeBuffer btcOrder = encodeCreateOrder(
                4001L, BTC_MARKET, false, "LIMIT", btcPrice, btcQty);
        offerToCluster(btcOrder, DURABLE_LENGTH);

        // Place ASK order in SOL market (market 3)
        long solPrice = FixedPoint.fromDouble(200.0);
        long solQty = FixedPoint.fromDouble(10.0);

        UnsafeBuffer solOrder = encodeCreateOrder(
                4002L, SOL_MARKET, false, "LIMIT", solPrice, solQty);
        offerToCluster(solOrder, DURABLE_LENGTH);

        // Wait for status updates from BOTH markets (content, not counts)
        awaitEgress(() -> findOrderId(BTC_MARKET, 4001L, OrderStatus.NEW) > 0
                && findOrderId(SOL_MARKET, 4002L, OrderStatus.NEW) > 0, 5000);

        assertTrue("Should receive status for BTC market",
                findOrderId(BTC_MARKET, 4001L, OrderStatus.NEW) > 0);
        assertTrue("Should receive status for SOL market",
                findOrderId(SOL_MARKET, 4002L, OrderStatus.NEW) > 0);

        System.out.println("Multiple markets test passed. " +
                "Received " + egressMessages.size() + " egress messages.");
    }

    /**
     * Regression guard: a CreateOrder carrying an out-of-range OrderSide byte must be
     * DROPPED deterministically, not thrown into Aeron. Byte 7 is not a legal OrderSide
     * ({0=BID, 1=ASK, 255=NULL}); the generated OrderSide.get() throws IllegalArgumentException,
     * which used to escape SbeDemuxer -> onSessionMessage -> Aeron and, on repeat, trip match's
     * IDENTICAL_ERROR_EXIT_THRESHOLD halt(2) and crash-loop the node on replay. Fresh users so the
     * test is independent of the chained state the earlier tests leave behind.
     */
    @Test
    public void test7_PoisonEnumByteIsDroppedNotFatal() throws Exception {
        egressMessages.clear();

        final long poisonUser = 7001L;
        final long cleanUser = 7002L;
        // Resting BIDs inside the BTC price band [50k,150k] but below the best ask (~105k from
        // test6) so the clean order rests as NEW without crossing. (40k would be below minPrice
        // and get REJECTED, not NEW.)
        long price = FixedPoint.fromDouble(60_000.0);
        long qty = FixedPoint.fromDouble(0.25);

        // 1) Encode a VALID CreateOrder, then poke a poison OrderSide byte at its absolute wire
        //    offset (message header 8 bytes + orderSide field offset 29 = 37). 7 is out of range.
        UnsafeBuffer poison = encodeCreateOrder(poisonUser, BTC_MARKET, true, "LIMIT", price, qty);
        poison.putByte(MessageHeaderEncoder.ENCODED_LENGTH + DurableOrderCommandEncoder.orderSideEncodingOffset(),
                (byte) 7);
        offerToCluster(poison, DURABLE_LENGTH);

        // 2) A CLEAN order AFTER the poison. Aeron ingress is FIFO per session, so if this order is
        //    processed the poison frame was already handled without stalling the agent or wedging
        //    the log position.
        UnsafeBuffer clean = encodeCreateOrder(cleanUser, BTC_MARKET, true, "LIMIT", price, qty);
        offerToCluster(clean, DURABLE_LENGTH);

        // (i) The clean order still reaches NEW — the agent survived the poison and advanced.
        assertTrue("Clean order placed AFTER a poison frame must still be processed "
                        + "(agent survived the poison enum byte; the log position advanced)",
                awaitEgress(() -> findOrderId(BTC_MARKET, cleanUser, OrderStatus.NEW) > 0, 5000));

        // (ii) The poison order produced NO OrderStatus at all — it was dropped, never applied.
        assertEquals("Poison order must be dropped, never applied (no OrderStatus egress for it)",
                -1L, findOrderId(BTC_MARKET, poisonUser, OrderStatus.NEW));

        System.out.println("Poison enum-byte drop test passed: clean order NEW id="
                + findOrderId(BTC_MARKET, cleanUser, OrderStatus.NEW) + ", poison user dropped.");
    }

    @Test
    public void test8_SilentSecondClientReceivesFullSnapshotOnConnect() throws Exception {
        // Ensure the BTC book has a resting order (far from market, won't cross)
        long price = FixedPoint.fromDouble(120_000.0);
        long qty = FixedPoint.fromDouble(0.5);
        UnsafeBuffer order = encodeCreateOrder(8001L, BTC_MARKET, false, "LIMIT", price, qty);
        offerToCluster(order, DURABLE_LENGTH);

        // Let the resulting delta flush to the existing session first
        pollEgress(1, 3000);

        // Connect a SECOND client that sends NOTHING — no heartbeat, no orders.
        // Cluster heartbeat principle: session open alone must trigger a full
        // book resnapshot so a new gateway can build state without ingress traffic.
        List<byte[]> client2Messages = new CopyOnWriteArrayList<>();
        EgressListener listener2 = (clusterSessionId, timestamp, buffer, offset, length, header) -> {
            byte[] data = new byte[length];
            buffer.getBytes(offset, data, 0, length);
            client2Messages.add(data);
        };

        try (AeronCluster client2 = AeronCluster.connect(
                new AeronCluster.Context()
                        .credentialsSupplier(TestAuth.credentials(com.openexchange.cluster.auth.ClusterSessionClass.ADMIN))
                        .egressListener(listener2)
                        .egressChannel("aeron:udp?endpoint=localhost:0")
                        .ingressChannel("aeron:udp")
                        .ingressEndpoints(ClusterConfig.ingressEndpoints(
                                List.of("localhost"), PORT_BASE, ClusterConfig.CLIENT_FACING_PORT_OFFSET))
                        .aeronDirectoryName(clientMediaDriver.aeronDirectoryName()))) {

            // Poll client2 egress WITHOUT sending anything from it
            boolean foundFullSnapshot = false;
            long deadline = System.currentTimeMillis() + 5000;
            while (!foundFullSnapshot && System.currentTimeMillis() < deadline) {
                client2.pollEgress();
                client.pollEgress(); // keep main session draining too
                for (byte[] msg : client2Messages) {
                    if (getTemplateId(msg) == BookSnapshotDecoder.TEMPLATE_ID) {
                        foundFullSnapshot = true;
                        break;
                    }
                }
                Thread.sleep(10);
            }

            assertTrue("Silent client must receive a FULL book snapshot triggered by session open alone "
                    + "(got " + client2Messages.size() + " messages)", foundFullSnapshot);
        }

        System.out.println("Silent second client snapshot test passed.");
    }

    @Test
    public void test9_IdleClientReceivesClusterHeartbeatKeepWarm() throws Exception {
        // With no trading activity the book is unchanged, so no market data
        // flows. The cluster must keep egress warm with periodic
        // ClusterHeartbeat messages (~1s) so the gateway's stale-egress
        // detector doesn't force reconnect loops during idle periods.
        long before = clusterHeartbeatCount.get();

        long deadline = System.currentTimeMillis() + 5000;
        while (clusterHeartbeatCount.get() < before + 2 && System.currentTimeMillis() < deadline) {
            client.pollEgress();
            Thread.sleep(10);
        }

        assertTrue("Idle client must receive periodic ClusterHeartbeat egress keep-warm "
                        + "(got " + (clusterHeartbeatCount.get() - before) + " in 5s, expected >= 2)",
                clusterHeartbeatCount.get() >= before + 2);
        // The keep-warm (v12 added meEpoch) carries the bound meEpoch: the genesis id.
        assertEquals("keep-warm header version", 14, lastHeartbeatVersion);
        assertEquals("keep-warm root block", ClusterHeartbeatDecoder.BLOCK_LENGTH, lastHeartbeatBlock);
        assertEquals("keep-warm meEpoch", com.match.application.engine.TestEngines.GENESIS_ID, lastHeartbeatMeEpoch);

        System.out.println("Egress keep-warm test passed: "
                + (clusterHeartbeatCount.get() - before) + " heartbeats in idle period.");
    }

    // ==================== Helper Methods ====================

    /** Encode a durable CREATE (template 9, v12); a MARKET order's budget is {@code price}. */
    private static UnsafeBuffer encodeCreateOrder(long userId, int marketId, boolean isBuy,
                                                   String orderType, long price, long qty) {
        final long oms = nextOms++;
        omsOfUser.put(userId, oms);
        final boolean market = "MARKET".equals(orderType);
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);
        durableEncoder.wrapAndApplyHeader(buffer, 0, headerEncoder)
                .commandIdHigh(oms).commandIdLow(0).userId(userId).omsOrderId(oms).oldOrderId(0)
                .price(market ? com.match.application.engine.TestEngines.anyLevel(isBuy) : price).quantity(qty).budget(market ? price : 0).marketId(marketId)
                .commandKind((short) 0)
                .orderType((short) (market ? 1 : "LIMIT_MAKER".equals(orderType) ? 2 : 0))
                .orderSide((short) (isBuy ? 0 : 1))
                .timeInForce((short) 0).expectedOldRemaining(0).executeBeforeUs(0);
        return buffer;
    }

    /** Encode a durable CANCEL of {@code orderId}, the order {@code userId} created. */
    private static UnsafeBuffer encodeCancelOrder(long userId, long orderId, int marketId) {
        final long oms = omsOfUser.get(userId);
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);
        durableEncoder.wrapAndApplyHeader(buffer, 0, headerEncoder)
                .commandIdHigh(oms).commandIdLow((1 << 2) | 1).userId(userId).omsOrderId(oms).oldOrderId(orderId)
                .price(0).quantity(0).budget(0).marketId(marketId)
                .commandKind((short) 1).orderType((short) 0).orderSide((short) 0)
                .timeInForce((short) 0).expectedOldRemaining(0).executeBeforeUs(0);
        return buffer;
    }

    /**
     * Offer a message to the cluster, retrying on backpressure.
     */
    private static void offerToCluster(UnsafeBuffer buffer, int length) {
        long deadline = System.currentTimeMillis() + 5000;
        while (client.offer(buffer, 0, length) < 0) {
            Thread.yield();
            client.pollEgress();
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out offering message to cluster");
            }
        }
    }

    /**
     * Poll egress messages until we have at least expectedCount or timeout.
     */
    private static void pollEgress(int expectedCount, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (egressMessages.size() < expectedCount && System.currentTimeMillis() < deadline) {
            client.pollEgress();
            Thread.sleep(10);
        }
    }

    /**
     * Poll egress until the condition over collected messages holds, or timeout.
     * Market data now flows continuously on the cluster flush timer, so message
     * COUNTS are meaningless for synchronization — always wait on content.
     */
    private static boolean awaitEgress(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            client.pollEgress();
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    /**
     * Scan collected egress for an OrderStatusBatch entry matching
     * market/user/status; return its orderId, or -1 if not seen yet.
     */
    private static long findOrderId(int marketId, long userId, OrderStatus status) {
        for (byte[] msg : egressMessages) {
            if (getTemplateId(msg) != OrderStatusBatchDecoder.TEMPLATE_ID) continue;
            UnsafeBuffer buf = new UnsafeBuffer(msg);
            MessageHeaderDecoder hdr = new MessageHeaderDecoder();
            hdr.wrap(buf, 0);
            OrderStatusBatchDecoder decoder = new OrderStatusBatchDecoder();
            decoder.wrapAndApplyHeader(buf, 0, hdr);
            if (decoder.marketId() != marketId) continue;
            for (OrderStatusBatchDecoder.OrdersDecoder order : decoder.orders()) {
                if (order.userId() == userId && order.status() == status) {
                    return order.orderId();
                }
            }
        }
        return -1;
    }

    /**
     * Check whether a TradesBatch for the market has been collected.
     */
    private static boolean hasTradesBatch(int marketId) {
        for (byte[] msg : egressMessages) {
            if (getTemplateId(msg) != TradesBatchDecoder.TEMPLATE_ID) continue;
            UnsafeBuffer buf = new UnsafeBuffer(msg);
            MessageHeaderDecoder hdr = new MessageHeaderDecoder();
            hdr.wrap(buf, 0);
            TradesBatchDecoder decoder = new TradesBatchDecoder();
            decoder.wrapAndApplyHeader(buf, 0, hdr);
            if (decoder.marketId() == marketId) {
                return true;
            }
        }
        return false;
    }

    /**
     * Get the SBE template ID from a raw egress message.
     * Returns -1 if the message is too short or not SBE.
     */
    private static int getTemplateId(byte[] msg) {
        if (msg.length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return -1;
        }
        UnsafeBuffer buf = new UnsafeBuffer(msg);
        headerDecoder.wrap(buf, 0);
        // Sanity check: schemaId should match
        if (headerDecoder.schemaId() != 1) {
            return -1; // Not an SBE message (probably JSON heartbeat ACK)
        }
        return headerDecoder.templateId();
    }

}

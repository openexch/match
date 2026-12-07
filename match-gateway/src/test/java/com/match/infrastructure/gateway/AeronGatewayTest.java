// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.gateway;

import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.*;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * Tests for AeronGateway that don't require a running cluster.
 * Tests constructor, accessors, SBE message dispatch, and session events.
 */
public class AeronGatewayTest {

    private static AeronGateway gateway() {
        return new AeronGateway("0=127.0.0.1:9002", "aeron:udp?endpoint=127.0.0.1:9091", "test");
    }

    // ==================== Ingress endpoints ====================

    @Test
    public void ingressEndpointsFollowTheMemberPortRule() {
        // one member per address (stride 0): every member's ingress on the same port
        assertEquals("0=a:9002,1=b:9002,2=c:9002",
                AeronGateway.ingressEndpoints(java.util.List.of("a", "b", "c"), 9000, 0));
        // co-located members (stride 100): the shared-host layout
        assertEquals("0=h:9002,1=h:9102,2=h:9202",
                AeronGateway.ingressEndpoints(java.util.List.of("h", "h", "h"), 9000, 100));
    }

    // ==================== Constructor and Accessors ====================

    @Test
    public void testConstructor_DoesNotConnect() {
        AeronGateway gateway = gateway();
        assertFalse(gateway.isConnected());
        gateway.close();
    }

    @Test
    public void testIsConnected_FalseInitially() {
        AeronGateway gateway = gateway();
        assertFalse(gateway.isConnected());
        gateway.close();
    }

    // ==================== Offer without connection ====================

    @Test(expected = IllegalStateException.class)
    public void testOffer_ThrowsWhenNotConnected() {
        AeronGateway gateway = gateway();
        try {
            UnsafeBuffer buf = new UnsafeBuffer(new byte[64]);
            gateway.offer(buf, 0, 64);
        } finally {
            gateway.close();
        }
    }

    // ==================== Close ====================

    @Test
    public void testClose_MultipleTimes_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.close();
        gateway.close(); // Should not crash
    }

    @Test
    public void testClose_BeforeConnect() {
        AeronGateway gateway = gateway();
        gateway.close(); // Never connected — should be fine
    }

    // ==================== onMessage dispatch ====================

    @Test
    public void testOnMessage_BookSnapshot_DispatchesToListener() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        UnsafeBuffer buffer = encodeBookSnapshot(1, 12345L);
        int length = getEncodedLength(buffer, BookSnapshotEncoder.BLOCK_LENGTH, 0, 0);

        gateway.onMessage(0L, 0L, buffer, 0, length, null);

        assertEquals(1, listener.bookSnapshots.get());
        gateway.close();
    }

    @Test
    public void testOnMessage_TradesBatch_DispatchesToListener() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        UnsafeBuffer buffer = encodeTradesBatch(1, 12345L);
        int length = getTradesEncodedLength(buffer);

        gateway.onMessage(0L, 0L, buffer, 0, length, null);

        assertEquals(1, listener.tradesBatches.get());
        gateway.close();
    }

    @Test
    public void testOnMessage_BookDelta_DispatchesToListener() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        UnsafeBuffer buffer = encodeBookDelta(1, 12345L);
        int length = getDeltaEncodedLength(buffer);

        gateway.onMessage(0L, 0L, buffer, 0, length, null);

        assertEquals(1, listener.bookDeltas.get());
        gateway.close();
    }

    @Test
    public void testOnMessage_OrderStatusBatch_DispatchesToListener() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        UnsafeBuffer buffer = encodeOrderStatusBatch(1, 12345L);
        int length = getOrderStatusEncodedLength(buffer);

        gateway.onMessage(0L, 0L, buffer, 0, length, null);

        assertEquals(1, listener.orderStatusBatches.get());
        gateway.close();
    }

    @Test
    public void testOnMessage_UnknownTemplateId_NoCrash() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        // Encode a header with unknown template ID
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[64]);
        MessageHeaderEncoder headerEnc = new MessageHeaderEncoder();
        headerEnc.wrap(buffer, 0)
            .blockLength(10)
            .templateId(9999)
            .schemaId(1)
            .version(MessageHeaderEncoder.SCHEMA_VERSION);

        gateway.onMessage(0L, 0L, buffer, 0, MessageHeaderEncoder.ENCODED_LENGTH + 10, null);

        assertEquals(0, listener.bookSnapshots.get());
        assertEquals(0, listener.tradesBatches.get());
        gateway.close();
    }

    /** A frame below the clean-genesis floor (v13) or of another schema is dropped before any decode, and counted. */
    @Test
    public void testOnMessage_PreV13OrForeignSchema_DroppedAndCounted() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        UnsafeBuffer buffer = encodeBookSnapshot(1, 12345L);
        int length = getEncodedLength(buffer, BookSnapshotEncoder.BLOCK_LENGTH, 0, 0);
        new MessageHeaderEncoder().wrap(buffer, 0).version(12);
        gateway.onMessage(0L, 0L, buffer, 0, length, null);
        assertEquals("a v12 snapshot never reaches the listener", 0, listener.bookSnapshots.get());
        assertEquals(1, gateway.getEgressSchemaDrops());

        new MessageHeaderEncoder().wrap(buffer, 0).version(MessageHeaderEncoder.SCHEMA_VERSION).schemaId(4);
        gateway.onMessage(0L, 0L, buffer, 0, length, null);
        assertEquals(0, listener.bookSnapshots.get());
        assertEquals(2, gateway.getEgressSchemaDrops());

        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(MessageHeaderEncoder.SCHEMA_ID);
        gateway.onMessage(0L, 0L, buffer, 0, length, null);
        assertEquals("the same frame at v13 is served", 1, listener.bookSnapshots.get());
        assertEquals(2, gateway.getEgressSchemaDrops());
        gateway.close();
    }

    @Test
    public void testOnMessage_TooShortBuffer_NoCrash() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        UnsafeBuffer buffer = new UnsafeBuffer(new byte[4]); // Too short for SBE header

        gateway.onMessage(0L, 0L, buffer, 0, 4, null);

        assertEquals(0, listener.bookSnapshots.get());
        gateway.close();
    }

    @Test
    public void testOnMessage_NoListener_NoCrash() {
        AeronGateway gateway = gateway();
        // Don't set listener

        UnsafeBuffer buffer = encodeBookSnapshot(1, 12345L);
        int length = getEncodedLength(buffer, BookSnapshotEncoder.BLOCK_LENGTH, 0, 0);

        gateway.onMessage(0L, 0L, buffer, 0, length, null);
        // No crash = pass
        gateway.close();
    }

    // ==================== onSessionEvent ====================

    @Test
    public void testOnSessionEvent_OK_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.onSessionEvent(0L, 0L, 1L, 0,
            io.aeron.cluster.codecs.EventCode.OK, "Connected");
        gateway.close();
    }

    @Test
    public void testOnSessionEvent_ERROR_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.onSessionEvent(0L, 0L, 1L, 0,
            io.aeron.cluster.codecs.EventCode.ERROR, "Session error");
        gateway.close();
    }

    @Test
    public void testOnSessionEvent_CLOSED_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.onSessionEvent(0L, 0L, 1L, 0,
            io.aeron.cluster.codecs.EventCode.CLOSED, "Session closed");
        gateway.close();
    }

    @Test
    public void testOnSessionEvent_WithClusterStatus() {
        AeronGateway gateway = gateway();
        com.match.infrastructure.admin.ClusterStatus status = new com.match.infrastructure.admin.ClusterStatus();
        gateway.setClusterStatus(status);

        gateway.onSessionEvent(0L, 0L, 1L, 0,
            io.aeron.cluster.codecs.EventCode.ERROR, "test error");
        assertFalse(status.isGatewayConnected());
        gateway.close();
    }

    // ==================== onNewLeader ====================

    @Test
    public void testOnNewLeader_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.onNewLeader(0L, 2L, 1, "localhost:9000");
        gateway.close();
    }

    @Test
    public void testOnNewLeader_UpdatesClusterStatus() {
        AeronGateway gateway = gateway();
        com.match.infrastructure.admin.ClusterStatus status = new com.match.infrastructure.admin.ClusterStatus();
        gateway.setClusterStatus(status);

        gateway.onNewLeader(0L, 5L, 2, "localhost:9000");

        assertEquals(2, status.getLeaderId());
        assertEquals(5L, status.getLeadershipTermId());
        gateway.close();
    }

    @Test
    public void testOnNewLeader_NotifiesListener() {
        AeronGateway gateway = gateway();
        TestListener listener = new TestListener();
        gateway.setEgressListener(listener);

        gateway.onNewLeader(0L, 3L, 1, "localhost:9000");

        assertEquals(1, listener.newLeaders.get());
        assertEquals(1, listener.lastLeaderId);
        assertEquals(3L, listener.lastLeadershipTermId);
        gateway.close();
    }

    @Test
    public void testOnNewLeader_NoListenerOrStatus_NoCrash() {
        AeronGateway gateway = gateway();
        // Don't set listener or clusterStatus
        gateway.onNewLeader(0L, 1L, 0, "localhost:9000");
        // No crash = pass
        gateway.close();
    }

    // ==================== setEgressListener / setClusterStatus ====================

    @Test
    public void testSetEgressListener_Null_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.setEgressListener(null);
        gateway.close();
    }

    @Test
    public void testSetClusterStatus_Null_NoCrash() {
        AeronGateway gateway = gateway();
        gateway.setClusterStatus(null);
        gateway.close();
    }

    // ==================== Encoding Helpers ====================

    private UnsafeBuffer encodeBookSnapshot(int marketId, long timestamp) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        MessageHeaderEncoder headerEnc = new MessageHeaderEncoder();
        BookSnapshotEncoder encoder = new BookSnapshotEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, headerEnc);
        encoder.marketId(marketId);
        encoder.sentAtUs(timestamp);
        encoder.bidVersion(1);
        encoder.askVersion(1);
        encoder.bidsCount(0);
        encoder.asksCount(0);
        return buffer;
    }

    private UnsafeBuffer encodeTradesBatch(int marketId, long timestamp) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        MessageHeaderEncoder headerEnc = new MessageHeaderEncoder();
        TradesBatchEncoder encoder = new TradesBatchEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, headerEnc);
        encoder.marketId(marketId);
        encoder.sentAtUs(timestamp);
        encoder.tradesCount(0);
        return buffer;
    }

    private UnsafeBuffer encodeBookDelta(int marketId, long timestamp) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        MessageHeaderEncoder headerEnc = new MessageHeaderEncoder();
        BookDeltaEncoder encoder = new BookDeltaEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, headerEnc);
        encoder.marketId(marketId);
        encoder.sentAtUs(timestamp);
        encoder.bidVersion(1);
        encoder.askVersion(1);
        encoder.changesCount(0);
        return buffer;
    }

    private UnsafeBuffer encodeOrderStatusBatch(int marketId, long timestamp) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        MessageHeaderEncoder headerEnc = new MessageHeaderEncoder();
        OrderStatusBatchEncoder encoder = new OrderStatusBatchEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, headerEnc);
        encoder.marketId(marketId);
        encoder.sentAtUs(timestamp);
        encoder.ordersCount(0);
        return buffer;
    }

    private int getEncodedLength(UnsafeBuffer buffer, int blockLength, int bidsCount, int asksCount) {
        // Header (8) + block (28) + bids group header (4) + bids data + asks group header (4) + asks data
        return MessageHeaderEncoder.ENCODED_LENGTH + BookSnapshotEncoder.BLOCK_LENGTH +
               4 + (bidsCount * 20) + 4 + (asksCount * 20);
    }

    private int getTradesEncodedLength(UnsafeBuffer buffer) {
        return MessageHeaderEncoder.ENCODED_LENGTH + TradesBatchEncoder.BLOCK_LENGTH + 4; // group header
    }

    private int getDeltaEncodedLength(UnsafeBuffer buffer) {
        return MessageHeaderEncoder.ENCODED_LENGTH + BookDeltaEncoder.BLOCK_LENGTH + 4; // group header
    }

    private int getOrderStatusEncodedLength(UnsafeBuffer buffer) {
        return MessageHeaderEncoder.ENCODED_LENGTH + OrderStatusBatchEncoder.BLOCK_LENGTH + 4; // group header
    }

    // ==================== Test Listener ====================

    private static class TestListener implements AeronGateway.EgressMessageListener {
        final AtomicInteger bookSnapshots = new AtomicInteger(0);
        final AtomicInteger bookDeltas = new AtomicInteger(0);
        final AtomicInteger tradesBatches = new AtomicInteger(0);
        final AtomicInteger orderStatusBatches = new AtomicInteger(0);
        final AtomicInteger newLeaders = new AtomicInteger(0);
        volatile int lastLeaderId;
        volatile long lastLeadershipTermId;

        @Override
        public void onBookSnapshot(BookSnapshotDecoder decoder) {
            bookSnapshots.incrementAndGet();
        }

        @Override
        public void onBookDelta(BookDeltaDecoder decoder) {
            bookDeltas.incrementAndGet();
        }

        @Override
        public void onTradesBatch(TradesBatchDecoder decoder) {
            tradesBatches.incrementAndGet();
        }

        @Override
        public void onOrderStatusBatch(OrderStatusBatchDecoder decoder) {
            orderStatusBatches.incrementAndGet();
        }

        @Override
        public void onNewLeader(int leaderMemberId, long leadershipTermId) {
            newLeaders.incrementAndGet();
            lastLeaderId = leaderMemberId;
            lastLeadershipTermId = leadershipTermId;
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookDeltaEncoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.BookSnapshotEncoder;
import com.match.infrastructure.generated.BookUpdateType;
import com.match.infrastructure.generated.ClusterHeartbeatEncoder;
import com.match.infrastructure.generated.DurableOrderCommandEncoder;
import com.match.infrastructure.generated.EngineConfigEncoder;
import com.match.infrastructure.generated.JournalHeadDecoder;
import com.match.infrastructure.generated.JournalHeadEncoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.OrderSide;
import com.match.infrastructure.generated.OrderStatusBatchEncoder;
import com.match.infrastructure.generated.ReleaseCommandIdsDecoder;
import com.match.infrastructure.generated.ReleaseCommandIdsEncoder;
import com.match.infrastructure.generated.ReleaseScope;
import com.match.infrastructure.generated.RequestJournalHeadEncoder;
import com.match.infrastructure.generated.TradeExecutionBatchEncoder;
import com.match.infrastructure.generated.TradesBatchEncoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * order-schema v14, the clean genesis wire: the root blocks and field offsets of every template, units in the time
 * field names, and a cluster time at the end of the book frames' root block. Every time is epoch microseconds.
 */
public class OrderSchemaV14LayoutTest {

    /** 2023-11-14T22:13:20Z in epoch microseconds: the wall clock of the fixtures. */
    private static final long SENT_AT_US = 1_700_000_000_000_000L;
    /** Half a second before it, in epoch microseconds: the cluster time of the book's last change. */
    private static final long CLUSTER_TIME_US = 1_699_999_999_500_000L;

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();

    @Test
    public void schemaVersion() {
        assertEquals(1, MessageHeaderEncoder.SCHEMA_ID);
        assertEquals(14, MessageHeaderEncoder.SCHEMA_VERSION);
    }

    @Test
    public void durableOrderCommandLayout() {
        assertEquals(9, DurableOrderCommandEncoder.TEMPLATE_ID);
        assertEquals(88, DurableOrderCommandEncoder.BLOCK_LENGTH);
        assertEquals(71, DurableOrderCommandEncoder.timeInForceEncodingOffset());
        assertEquals(72, DurableOrderCommandEncoder.expectedOldRemainingEncodingOffset());
        assertEquals(80, DurableOrderCommandEncoder.executeBeforeUsEncodingOffset());
        assertEquals(15, DurableOrderCommandEncoder.executeBeforeUsId());
        assertEquals(14, DurableOrderCommandEncoder.executeBeforeUsSinceVersion());
        assertEquals(8, DurableOrderCommandEncoder.executeBeforeUsEncodingLength());
    }

    @Test
    public void releaseCommandIdsLayout() {
        assertEquals(10, ReleaseCommandIdsEncoder.TEMPLATE_ID);
        assertEquals(8, ReleaseCommandIdsEncoder.BLOCK_LENGTH);
        assertEquals(0, ReleaseCommandIdsEncoder.releaseSeqEncodingOffset());
        assertEquals(10, ReleaseCommandIdsEncoder.releasesId());
        assertEquals(17, ReleaseCommandIdsEncoder.ReleasesEncoder.sbeBlockLength());
        assertEquals(0, ReleaseCommandIdsEncoder.ReleasesEncoder.commandIdHighEncodingOffset());
        assertEquals(8, ReleaseCommandIdsEncoder.ReleasesEncoder.idLowFloorEncodingOffset());
        assertEquals(16, ReleaseCommandIdsEncoder.ReleasesEncoder.scopeEncodingOffset());
        assertEquals(0, ReleaseScope.UP_TO.value());
        assertEquals(1, ReleaseScope.ORDER.value());
    }

    @Test
    public void releaseCommandIdsRoundTripsAt48Entries() {
        final ReleaseCommandIdsEncoder.ReleasesEncoder g = new ReleaseCommandIdsEncoder()
                .wrapAndApplyHeader(buffer, 0, header).releaseSeq(42).releasesCount(48);
        for (int i = 0; i < 48; i++) {
            g.next().commandIdHigh(i).idLowFloor(1000 + i).scope(i % 2 == 0 ? ReleaseScope.UP_TO : ReleaseScope.ORDER);
        }
        final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(buffer, 0);
        final ReleaseCommandIdsDecoder d = new ReleaseCommandIdsDecoder()
                .wrap(buffer, 8, h.blockLength(), h.version());
        assertEquals(42, d.releaseSeq());
        int i = 0;
        for (final ReleaseCommandIdsDecoder.ReleasesDecoder e : d.releases()) {
            assertEquals(i, e.commandIdHigh());
            assertEquals(1000 + i, e.idLowFloor());
            assertEquals(i % 2 == 0 ? ReleaseScope.UP_TO : ReleaseScope.ORDER, e.scope());
            i++;
        }
        assertEquals(48, i);
        assertEquals("the largest frame", 836, 8 + d.encodedLength());
    }

    /** Template 28 is retired (JournalCommandOutcome), so the answer is 29. */
    @Test
    public void journalHeadQuestionAndAnswer() {
        assertEquals(11, RequestJournalHeadEncoder.TEMPLATE_ID);
        assertEquals(16, RequestJournalHeadEncoder.BLOCK_LENGTH);
        assertEquals(8, RequestJournalHeadEncoder.checkTimeUsEncodingOffset());
        assertEquals(29, JournalHeadEncoder.TEMPLATE_ID);
        assertEquals(24, JournalHeadEncoder.BLOCK_LENGTH);
        new JournalHeadEncoder().wrapAndApplyHeader(buffer, 0, header)
                .checkTerm(7).checkTimeUs(CLUSTER_TIME_US).journalHead(4_096);
        final JournalHeadDecoder d = new JournalHeadDecoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderDecoder());
        assertEquals(7, d.checkTerm());
        assertEquals(CLUSTER_TIME_US, d.checkTimeUs());
        assertEquals(4_096, d.journalHead());
    }

    @Test
    public void engineConfigLayout() {
        assertEquals(8, EngineConfigEncoder.TEMPLATE_ID);
        assertEquals(35, EngineConfigEncoder.BLOCK_LENGTH);
        assertEquals(17, EngineConfigEncoder.behaviorVersionEncodingOffset());
        assertEquals(21, EngineConfigEncoder.commandLedgerCapacityEncodingOffset());
        assertEquals(25, EngineConfigEncoder.genesisIdEncodingOffset());
        assertEquals(33, EngineConfigEncoder.maxWireVersionEncodingOffset());
    }

    @Test
    public void timeFieldOffsets() {
        assertEquals(4, TradesBatchEncoder.sentAtUsEncodingOffset());
        assertEquals(20, TradesBatchEncoder.TradesEncoder.clusterTimeUsEncodingOffset());
        assertEquals(4, OrderStatusBatchEncoder.sentAtUsEncodingOffset());
        assertEquals(67, OrderStatusBatchEncoder.OrdersEncoder.clusterTimeUsEncodingOffset());
        assertEquals(4, TradeExecutionBatchEncoder.sentAtUsEncodingOffset());
        assertEquals(81, TradeExecutionBatchEncoder.TradesEncoder.clusterTimeUsEncodingOffset());
        assertEquals(1, ClusterHeartbeatEncoder.sentAtUsEncodingOffset());
        assertEquals(9, ClusterHeartbeatEncoder.meEpochEncodingOffset());
        assertEquals(17, ClusterHeartbeatEncoder.BLOCK_LENGTH);
        assertEquals(12, TradesBatchEncoder.BLOCK_LENGTH);
        assertEquals(12, OrderStatusBatchEncoder.BLOCK_LENGTH);
        assertEquals(12, TradeExecutionBatchEncoder.BLOCK_LENGTH);
    }

    @Test
    public void bookFramesEndTheirRootBlockWithTheClusterTime() {
        assertEquals(44, BookSnapshotEncoder.BLOCK_LENGTH);
        assertEquals(4, BookSnapshotEncoder.sentAtUsEncodingOffset());
        assertEquals(36, BookSnapshotEncoder.clusterTimeUsEncodingOffset());
        assertEquals(52, BookDeltaEncoder.BLOCK_LENGTH);
        assertEquals(4, BookDeltaEncoder.sentAtUsEncodingOffset());
        assertEquals(44, BookDeltaEncoder.clusterTimeUsEncodingOffset());
    }

    @Test
    public void aBookSnapshotRoundTripsItsTimesAndGroups() {
        final BookSnapshotEncoder e = new BookSnapshotEncoder().wrapAndApplyHeader(buffer, 0, header)
                .marketId(3).sentAtUs(SENT_AT_US).bidVersion(5).askVersion(6).bookVersion(4_096)
                .clusterTimeUs(CLUSTER_TIME_US);
        e.bidsCount(2).next().price(100).quantity(7).orderCount(1).next().price(99).quantity(8).orderCount(2);
        e.asksCount(1).next().price(101).quantity(9).orderCount(3);
        final BookSnapshotDecoder d = new BookSnapshotDecoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderDecoder());
        assertEquals(SENT_AT_US, d.sentAtUs());
        assertEquals(CLUSTER_TIME_US, d.clusterTimeUs());
        assertEquals(4_096, d.bookVersion());
        long bids = 0;
        for (final BookSnapshotDecoder.BidsDecoder b : d.bids()) {
            bids += b.price();
        }
        assertEquals(199, bids);
        assertEquals(101, d.asks().next().price());
    }

    @Test
    public void aBookDeltaRoundTripsItsTimesAndChanges() {
        final BookDeltaEncoder e = new BookDeltaEncoder().wrapAndApplyHeader(buffer, 0, header)
                .marketId(3).sentAtUs(SENT_AT_US).bidVersion(5).askVersion(6).bookVersion(4_224)
                .fromVersion(4_096).clusterTimeUs(CLUSTER_TIME_US);
        e.changesCount(1).next().price(100).quantity(0).orderCount(0).side(OrderSide.BID)
                .updateType(BookUpdateType.DELETE_LEVEL);
        final BookDeltaDecoder d = new BookDeltaDecoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderDecoder());
        assertEquals(CLUSTER_TIME_US, d.clusterTimeUs());
        assertEquals(SENT_AT_US, d.sentAtUs());
        assertEquals(4_224, d.bookVersion());
        assertEquals(4_096, d.fromVersion());
        assertEquals(BookUpdateType.DELETE_LEVEL, d.changes().next().updateType());
    }
}

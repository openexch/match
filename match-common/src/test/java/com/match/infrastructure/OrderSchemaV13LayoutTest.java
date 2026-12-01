// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookDeltaEncoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.BookSnapshotEncoder;
import com.match.infrastructure.generated.BookUpdateType;
import com.match.infrastructure.generated.ClusterHeartbeatEncoder;
import com.match.infrastructure.generated.JournalCommandOutcomeEncoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.OrderSide;
import com.match.infrastructure.generated.OrderStatusBatchEncoder;
import com.match.infrastructure.generated.TradeExecutionBatchEncoder;
import com.match.infrastructure.generated.TradesBatchEncoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * order-schema v13: units in the time field names and a cluster time on the book frames. Every renamed field keeps its
 * offset (the bytes of every other template are those of v12); BookSnapshot and BookDelta append {@code clusterTimeMs}
 * at the end of the root block. A v13 book frame read by the v12 generated decoders (test-source copies) yields every
 * v12 field and group; a v12 BookSnapshot or BookDelta read by the v13 decoder yields the SBE null for
 * {@code clusterTimeMs} and every other field and group.
 */
public class OrderSchemaV13LayoutTest {

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();

    @Test
    public void schemaVersion() {
        assertEquals(1, MessageHeaderEncoder.SCHEMA_ID);
        assertEquals(13, MessageHeaderEncoder.SCHEMA_VERSION);
    }

    @Test
    public void renamedFieldsKeepTheirV12Offsets() {
        assertEquals(4, TradesBatchEncoder.sentAtMsEncodingOffset());
        assertEquals(20, TradesBatchEncoder.TradesEncoder.clusterTimeMsEncodingOffset());
        assertEquals(4, OrderStatusBatchEncoder.sentAtMsEncodingOffset());
        assertEquals(67, OrderStatusBatchEncoder.OrdersEncoder.clusterTimeMsEncodingOffset());
        assertEquals(4, TradeExecutionBatchEncoder.sentAtMsEncodingOffset());
        assertEquals(81, TradeExecutionBatchEncoder.TradesEncoder.clusterTimeMsEncodingOffset());
        assertEquals(1, ClusterHeartbeatEncoder.sentAtMsEncodingOffset());
        assertEquals(17, ClusterHeartbeatEncoder.BLOCK_LENGTH);
        assertEquals(87, JournalCommandOutcomeEncoder.clusterTimeMsEncodingOffset());
        assertEquals(12, TradesBatchEncoder.BLOCK_LENGTH);
        assertEquals(12, OrderStatusBatchEncoder.BLOCK_LENGTH);
        assertEquals(12, TradeExecutionBatchEncoder.BLOCK_LENGTH);
    }

    @Test
    public void bookFramesAppendTheClusterTime() {
        assertEquals("v12 block 36 + 8", 44, BookSnapshotEncoder.BLOCK_LENGTH);
        assertEquals(4, BookSnapshotEncoder.sentAtMsEncodingOffset());
        assertEquals(36, BookSnapshotEncoder.clusterTimeMsEncodingOffset());
        assertEquals(13, BookSnapshotEncoder.clusterTimeMsSinceVersion());
        assertEquals("v12 block 44 + 8", 52, BookDeltaEncoder.BLOCK_LENGTH);
        assertEquals(4, BookDeltaEncoder.sentAtMsEncodingOffset());
        assertEquals(44, BookDeltaEncoder.clusterTimeMsEncodingOffset());
        assertEquals(13, BookDeltaEncoder.clusterTimeMsSinceVersion());
    }

    private int encodeSnapshot() {
        final BookSnapshotEncoder e = new BookSnapshotEncoder().wrapAndApplyHeader(buffer, 0, header)
                .marketId(3).sentAtMs(1_800_000_000_000L).bidVersion(5).askVersion(6).bookVersion(4_096)
                .clusterTimeMs(1_700_000_000_500L);
        e.bidsCount(2).next().price(100).quantity(7).orderCount(1).next().price(99).quantity(8).orderCount(2);
        e.asksCount(1).next().price(101).quantity(9).orderCount(3);
        return MessageHeaderEncoder.ENCODED_LENGTH + e.encodedLength();
    }

    private int encodeDelta() {
        final BookDeltaEncoder e = new BookDeltaEncoder().wrapAndApplyHeader(buffer, 0, header)
                .marketId(3).sentAtMs(1_800_000_000_000L).bidVersion(5).askVersion(6).bookVersion(4_224)
                .fromVersion(4_096).clusterTimeMs(1_700_000_000_900L);
        e.changesCount(1).next().price(100).quantity(0).orderCount(0).side(OrderSide.BID)
                .updateType(BookUpdateType.DELETE_LEVEL);
        return MessageHeaderEncoder.ENCODED_LENGTH + e.encodedLength();
    }

    @Test
    public void aV13BookSnapshotThroughTheV12DecoderYieldsEveryV12Field() {
        final int length = encodeSnapshot();
        final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(buffer, 0);
        final com.match.infrastructure.generated.v12.BookSnapshotDecoder old =
                new com.match.infrastructure.generated.v12.BookSnapshotDecoder()
                        .wrap(buffer, 8, h.blockLength(), h.version());
        assertEquals(12, com.match.infrastructure.generated.v12.BookSnapshotDecoder.SCHEMA_VERSION);
        assertEquals(3, old.marketId());
        assertEquals("the v12 reader's timestamp is the wall clock it always was", 1_800_000_000_000L, old.timestamp());
        assertEquals(4_096, old.bookVersion());
        long bids = 0;
        for (final var b : old.bids()) {
            bids += b.price();
        }
        assertEquals(199, bids);
        assertEquals(101, old.asks().next().price());
        assertEquals("the v12 reader skips the appended field by the frame's own block", length, old.limit());
    }

    @Test
    public void aV13BookDeltaThroughTheV12DecoderYieldsEveryV12Field() {
        final int length = encodeDelta();
        final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(buffer, 0);
        final com.match.infrastructure.generated.v12.BookDeltaDecoder old =
                new com.match.infrastructure.generated.v12.BookDeltaDecoder()
                        .wrap(buffer, 8, h.blockLength(), h.version());
        assertEquals(4_224, old.bookVersion());
        assertEquals(4_096, old.fromVersion());
        assertEquals(BookUpdateType.DELETE_LEVEL, old.changes().next().updateType());
        assertEquals(length, old.limit());
    }

    @Test
    public void aV12BookFrameThroughTheV13DecoderYieldsTheSbeNull() {
        encodeSnapshot();
        // A v12 producer: block 36, version 12, the groups straight after the 36-byte root.
        final byte[] v13 = new byte[1024];
        buffer.getBytes(0, v13);
        final UnsafeBuffer v12 = new UnsafeBuffer(new byte[1024]);
        v12.putBytes(0, v13, 0, 8 + 36);
        v12.putBytes(8 + 36, v13, 8 + 44, 1024 - 8 - 44);
        new MessageHeaderEncoder().wrap(v12, 0).blockLength(36).templateId(BookSnapshotEncoder.TEMPLATE_ID)
                .schemaId(1).version(12);
        final BookSnapshotDecoder d = new BookSnapshotDecoder().wrapAndApplyHeader(v12, 0, new MessageHeaderDecoder());
        assertEquals(1_800_000_000_000L, d.sentAtMs());
        assertEquals(4_096, d.bookVersion());
        assertEquals("no cluster time before v13", BookSnapshotDecoder.clusterTimeMsNullValue(), d.clusterTimeMs());
        assertEquals(2, d.bids().count());
    }

    @Test
    public void aV12BookDeltaThroughTheV13DecoderYieldsTheSbeNull() {
        encodeDelta();
        // A v12 producer: block 44, version 12, the changes group straight after the 44-byte root. The test sources
        // carry the v12 decoders only, so the v12 frame is the v13 one without its appended field.
        final byte[] v13 = new byte[1024];
        buffer.getBytes(0, v13);
        final UnsafeBuffer v12 = new UnsafeBuffer(new byte[1024]);
        v12.putBytes(0, v13, 0, 8 + 44);
        v12.putBytes(8 + 44, v13, 8 + 52, 1024 - 8 - 52);
        new MessageHeaderEncoder().wrap(v12, 0).blockLength(44).templateId(BookDeltaEncoder.TEMPLATE_ID)
                .schemaId(1).version(12);
        // the v12 decoder reads it as v12 wrote it: the frame is a real v12 frame
        final com.match.infrastructure.generated.v12.BookDeltaDecoder old =
                new com.match.infrastructure.generated.v12.BookDeltaDecoder().wrap(v12, 8, 44, 12);
        assertEquals(4_224, old.bookVersion());
        assertEquals(BookUpdateType.DELETE_LEVEL, old.changes().next().updateType());
        final BookDeltaDecoder d = new BookDeltaDecoder().wrapAndApplyHeader(v12, 0, new MessageHeaderDecoder());
        assertEquals(1_800_000_000_000L, d.sentAtMs());
        assertEquals(4_224, d.bookVersion());
        assertEquals(4_096, d.fromVersion());
        assertEquals("no cluster time before v13", BookDeltaDecoder.clusterTimeMsNullValue(), d.clusterTimeMs());
        final BookDeltaDecoder.ChangesDecoder changes = d.changes();
        assertEquals(1, changes.count());
        final BookDeltaDecoder.ChangesDecoder change = changes.next();
        assertEquals(100, change.price());
        assertEquals(BookUpdateType.DELETE_LEVEL, change.updateType());
    }

    @Test
    public void aV13BookDeltaRoundTripsItsClusterTime() {
        encodeDelta();
        final BookDeltaDecoder d = new BookDeltaDecoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderDecoder());
        assertEquals(1_700_000_000_900L, d.clusterTimeMs());
        assertEquals(1_800_000_000_000L, d.sentAtMs());
    }
}

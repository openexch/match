// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.infrastructure.generated.DurableOrderCommandEncoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.ReleaseCommandIdsEncoder;
import com.match.infrastructure.generated.ReleaseScope;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteOrder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The ingress frame is exactly its version's layout (strict input): the root block of exactly the template's length,
 * group entries of exactly their length, and no byte past the message. One byte more or less is refused (counted,
 * logged with the session), never applied, and the engine keeps serving. An unknown template is refused the same way:
 * the order schema has no ingress reject message, so the counter and the log line naming the session are the answer.
 */
public class IngressExactShapeTest {

    private static final int HEADER = MessageHeaderEncoder.ENCODED_LENGTH;
    private static final int BLOCK = DurableOrderCommandEncoder.BLOCK_LENGTH;

    private Engine engine;
    private SbeDemuxer demuxer;
    private UnsafeBuffer buffer;
    private long nextOms = 5_000;

    @Before
    public void setUp() {
        engine = com.match.application.engine.TestEngines.withCompiledMarkets();
        demuxer = new SbeDemuxer(engine);
        buffer = new UnsafeBuffer(new byte[512]);
    }

    /** A resting LIMIT bid CREATE on market 1 with a fresh omsOrderId; returns its exact length. */
    private int create() {
        buffer.setMemory(0, buffer.capacity(), (byte) 0);
        final long oms = nextOms++;
        new DurableOrderCommandEncoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .commandIdHigh(oms).commandIdLow(0).userId(100).omsOrderId(oms).oldOrderId(0)
                .price(com.match.domain.FixedPoint.fromDouble(100.0)).quantity(com.match.domain.FixedPoint.fromDouble(1.0))
                .budget(0).marketId(1).commandKind((short) 0).orderType((short) 0).orderSide((short) 0)
                .timeInForce((short) 0).expectedOldRemaining(0).executeBeforeUs(0);
        return HEADER + BLOCK;
    }

    private void dispatch(final int length) {
        demuxer.dispatch(SbeDemuxer.CLASS_FORWARDER, 77L, buffer, 0, length, 1L);
    }

    @Test
    public void theExactFrameIsApplied() {
        dispatch(create());
        assertEquals(1, demuxer.createOrderCount());
        assertEquals(0, demuxer.frameShapeRejectCount());
        assertEquals(0, demuxer.decodeRejectCount());
    }

    @Test
    public void anOrderSentByTwoForwardersCountsOnce() {
        final int order = create();
        dispatch(order);
        dispatch(order);
        assertEquals(1, demuxer.createOrderCount());
        dispatch(create());
        assertEquals(2, demuxer.createOrderCount());
    }

    @Test
    public void aRootOneByteLargerOrShorterIsRefused() {
        final int exact = create();
        buffer.putShort(0, (short) (BLOCK + 1), ByteOrder.LITTLE_ENDIAN); // the frame carries the extra byte
        dispatch(exact + 1);
        create();
        buffer.putShort(0, (short) (BLOCK - 1), ByteOrder.LITTLE_ENDIAN);
        dispatch(exact - 1);
        assertEquals(0, demuxer.createOrderCount());
        assertEquals(2, demuxer.frameShapeRejectCount());
        assertEquals(2, demuxer.decodeRejectCount());
        dispatch(create()); // still serving
        assertEquals(1, demuxer.createOrderCount());
    }

    @Test
    public void aTrailingByteIsRefused() {
        for (final int extra : new int[] {1, 8, 100}) {
            dispatch(create() + extra);
        }
        assertEquals(0, demuxer.createOrderCount());
        assertEquals(3, demuxer.frameShapeRejectCount());
        dispatch(create());
        assertEquals(1, demuxer.createOrderCount());
    }

    @Test
    public void aGroupedFrameEndsExactlyAfterItsEntries() {
        final int entry = ReleaseCommandIdsEncoder.ReleasesEncoder.sbeBlockLength();
        final int root = ReleaseCommandIdsEncoder.BLOCK_LENGTH;
        buffer.setMemory(0, buffer.capacity(), (byte) 0);
        final ReleaseCommandIdsEncoder e = new ReleaseCommandIdsEncoder()
                .wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder()).releaseSeq(1);
        e.releasesCount(1).next().commandIdHigh(1).idLowFloor(0).scope(ReleaseScope.values()[0]);
        final int exact = HEADER + e.encodedLength();
        assertEquals(HEADER + root + 4 + entry, exact);
        dispatch(exact + 1);
        assertEquals("a byte after the last entry", 1, demuxer.frameShapeRejectCount());
        buffer.putShort(HEADER + root, (short) (entry + 1), ByteOrder.LITTLE_ENDIAN);
        dispatch(exact + 1);
        assertEquals("an entry one byte longer than its version's", 2, demuxer.frameShapeRejectCount());
        buffer.putShort(HEADER + root, (short) entry, ByteOrder.LITTLE_ENDIAN);
        dispatch(exact - 1);
        assertEquals("an entry cut short", 3, demuxer.frameShapeRejectCount());
        dispatch(HEADER + root + 3);
        assertEquals("no whole group header", 4, demuxer.frameShapeRejectCount());
    }

    @Test
    public void anUnknownTemplateIsRefusedLoggedWithTheSessionAndNothingIsApplied() {
        final PrintStream err = System.err;
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true));
        try {
            for (final int templateId : new int[] {999, 1, 0, 65_535}) {
                final int len = create();
                buffer.putShort(2, (short) templateId, ByteOrder.LITTLE_ENDIAN);
                dispatch(len);
            }
        } finally {
            System.setErr(err);
        }
        assertEquals(4, demuxer.unknownTemplateDropCount());
        assertEquals(0, demuxer.createOrderCount());
        assertEquals(0, demuxer.applyErrorCount());
        final String log = captured.toString();
        assertTrue(log, log.contains("INGRESS REFUSED (unknown template): templateId=999 version="
                + MessageHeaderEncoder.SCHEMA_VERSION + " length=" + (HEADER + BLOCK) + " clusterSessionId=77"));
        dispatch(create()); // still serving
        assertEquals(1, demuxer.createOrderCount());
    }
}

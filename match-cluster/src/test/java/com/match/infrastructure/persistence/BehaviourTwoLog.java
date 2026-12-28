// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.*;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Test support: order-schema frames for behaviour-2 logs, and a {@link Replica} that
 * applies them through the real {@link SbeDemuxer} the way {@code AppClusteredService} does
 * (log position set from the entry before dispatch, cluster timestamp passed through).
 */
final class BehaviourTwoLog {

    private BehaviourTwoLog() {
    }

    /** One logged entry: the frame, its log position and its cluster timestamp. */
    static final class Entry {
        final byte[] frame;
        final long position;
        final long timestamp;

        Entry(byte[] frame, long position, long timestamp) {
            this.frame = frame;
            this.position = position;
            this.timestamp = timestamp;
        }
    }

    /** A list of frames positioned deterministically: entry i at 64 + 128 * i, timestamp 1000 + i. */
    static List<Entry> positioned(List<byte[]> frames) {
        final List<Entry> out = new ArrayList<>();
        for (int i = 0; i < frames.size(); i++) {
            out.add(new Entry(frames.get(i), 64L + 128L * i, 1_000L + i));
        }
        return out;
    }

    static byte[] engineConfig(long configVersion, long behaviorVersion, long genesisId,
                               long maxWireVersion, long commandLedgerCapacity) {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        final EngineConfigEncoder encoder = new EngineConfigEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .configVersion(configVersion)
                .impl(EngineImpl.ARRAY)
                .bookCapacity(4096)
                .maxMatchesPerOrder(100)
                .maxOrdersPerLevel(0)
                .behaviorVersion(behaviorVersion)
                .commandLedgerCapacity(commandLedgerCapacity)
                .genesisId(genesisId)
                .maxWireVersion((int) maxWireVersion);
        encoder.marketsCount(1).next()
                .marketId(BehaviourTwoHarness.MARKET)
                .symbol("BTC-USD")
                .minPrice(FixedPoint.fromDouble(50_000.0))
                .maxPrice(FixedPoint.fromDouble(150_000.0))
                .tickSize(FixedPoint.fromDouble(1.0));
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength());
    }

    /**
     * An EngineConfig with explicit caps and markets (ids get BTC-like bands with
     * the same min/max/tick as {@link #engineConfig}). {@code direct} writes impl 1, the value of a book that was
     * removed: every build refuses it.
     */
    static byte[] engineConfigWith(long configVersion, long behaviorVersion, long genesisId, long maxWireVersion,
                                   long commandLedgerCapacity, boolean direct, long bookCapacity,
                                   long maxMatchesPerOrder, long maxOrdersPerLevel, int... marketIds) {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[2048]);
        final EngineConfigEncoder encoder = new EngineConfigEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .configVersion(configVersion)
                .impl(EngineImpl.ARRAY)
                .bookCapacity(bookCapacity)
                .maxMatchesPerOrder(maxMatchesPerOrder)
                .maxOrdersPerLevel(maxOrdersPerLevel)
                .behaviorVersion(behaviorVersion)
                .commandLedgerCapacity(commandLedgerCapacity)
                .genesisId(genesisId)
                .maxWireVersion((int) maxWireVersion);
        final EngineConfigEncoder.MarketsEncoder g = encoder.marketsCount(marketIds.length);
        for (int id : marketIds) {
            g.next().marketId(id).symbol("M" + id)
                    .minPrice(FixedPoint.fromDouble(50_000.0))
                    .maxPrice(FixedPoint.fromDouble(150_000.0))
                    .tickSize(FixedPoint.fromDouble(1.0));
        }
        if (direct) {
            buffer.putByte(MessageHeaderEncoder.ENCODED_LENGTH + EngineConfigEncoder.implEncodingOffset(), (byte) 1);
        }
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength());
    }

    /** An AddMarket (template 12, block 56). */
    static byte[] addMarket(long genesisId, long expectedConfigVersion, int marketId, String symbol,
                            long minPrice, long maxPrice, long tickSize) {
        final UnsafeBuffer buffer = new UnsafeBuffer(
                new byte[MessageHeaderEncoder.ENCODED_LENGTH + AddMarketEncoder.BLOCK_LENGTH]);
        new AddMarketEncoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .genesisId(genesisId).expectedConfigVersion(expectedConfigVersion).marketId(marketId)
                .symbol(symbol).minPrice(minPrice).maxPrice(maxPrice).tickSize(tickSize);
        return buffer.byteArray();
    }

    /** {@link #addMarket(long, long, int, String, long, long, long)} with the band of {@link #engineConfig}. */
    static byte[] addMarket(long genesisId, long expectedConfigVersion, int marketId, String symbol) {
        return addMarket(genesisId, expectedConfigVersion, marketId, symbol, FixedPoint.fromDouble(50_000.0),
                FixedPoint.fromDouble(150_000.0), FixedPoint.fromDouble(1.0));
    }

    /** The PrepareMarket (template 13) with the fields of {@code addMarket}. */
    static byte[] prepareMarket(byte[] addMarket) {
        final AddMarketDecoder row = new AddMarketDecoder().wrapAndApplyHeader(new UnsafeBuffer(addMarket), 0,
                new MessageHeaderDecoder());
        final UnsafeBuffer buffer = new UnsafeBuffer(
                new byte[MessageHeaderEncoder.ENCODED_LENGTH + PrepareMarketEncoder.BLOCK_LENGTH]);
        new PrepareMarketEncoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .genesisId(row.genesisId()).expectedConfigVersion(row.expectedConfigVersion()).marketId(row.marketId())
                .symbol(row.symbol()).minPrice(row.minPrice()).maxPrice(row.maxPrice()).tickSize(row.tickSize());
        return buffer.byteArray();
    }

    static byte[] prepareMarket(long genesisId, long expectedConfigVersion, int marketId, String symbol) {
        return prepareMarket(addMarket(genesisId, expectedConfigVersion, marketId, symbol));
    }

    /**
     * A DurableOrderCommand (template 9, block 88) with a core-shaped id:
     * {@code commandIdHigh = omsOrderId} and {@code commandIdLow = attempt << 2 | kind}, the way the
     * core mints it. {@code attempt} is the caller's per-command number; distinct (omsOrderId,
     * attempt) pairs are distinct ids, equal ones are the same id.
     */
    static byte[] durable(long attempt, int kind, long userId, long omsOrderId, long oldOrderId, int side,
                          double price, double qty, int tif, long expectedOldRemaining) {
        return durableRaw(omsOrderId, coreIdLow(attempt, kind), kind, userId, omsOrderId, oldOrderId, side,
                FixedPoint.fromDouble(price), FixedPoint.fromDouble(qty), 0L, 0, tif, expectedOldRemaining);
    }

    /** The core's idLow: {@code attempt << 2 | kind}. */
    static long coreIdLow(long attempt, int kind) {
        return (attempt << 2) | kind;
    }

    /** A DurableOrderCommand with every field explicit (fixed-point price/qty/budget). */
    static byte[] durableRaw(long idHigh, long idLow, int kind, long userId, long omsOrderId, long oldOrderId,
                             int side, long price, long qty, long budget, int orderType, int tif,
                             long expectedOldRemaining) {
        return durableRaw(idHigh, idLow, kind, userId, omsOrderId, oldOrderId, side, price, qty, budget, orderType,
                tif, expectedOldRemaining, BehaviourTwoHarness.MARKET);
    }

    /** {@link #durableRaw} on an explicit market. */
    static byte[] durableRaw(long idHigh, long idLow, int kind, long userId, long omsOrderId, long oldOrderId,
                             int side, long price, long qty, long budget, int orderType, int tif,
                             long expectedOldRemaining, int marketId) {
        return durableRaw(idHigh, idLow, kind, userId, omsOrderId, oldOrderId, side, price, qty, budget, orderType,
                tif, expectedOldRemaining, marketId, 0L);
    }

    /** {@link #durableRaw} on an explicit market with a time limit (0 = none). */
    static byte[] durableRaw(long idHigh, long idLow, int kind, long userId, long omsOrderId, long oldOrderId,
                             int side, long price, long qty, long budget, int orderType, int tif,
                             long expectedOldRemaining, int marketId, long executeBeforeUs) {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);
        new DurableOrderCommandEncoder().wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .commandIdHigh(idHigh).commandIdLow(idLow).userId(userId).omsOrderId(omsOrderId)
                .oldOrderId(oldOrderId).price(price).quantity(qty)
                .budget(budget).marketId(marketId)
                .commandKind((short) kind).orderType((short) orderType).orderSide((short) side)
                .timeInForce((short) tif).expectedOldRemaining(expectedOldRemaining)
                .executeBeforeUs(executeBeforeUs);
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + DurableOrderCommandEncoder.BLOCK_LENGTH);
    }

    /**
     * A ReleaseCommandIds frame (template 10). {@code entries} is a flat list of
     * {@code (commandIdHigh, idLowFloor, scope)} triples; scope 0 UP_TO, 1 ORDER (raw byte, so a
     * test can send an out-of-range scope).
     */
    static byte[] release(long releaseSeq, long... entries) {
        if (entries.length % 3 != 0) {
            throw new IllegalArgumentException("entries are (high, floor, scope) triples");
        }
        final int n = entries.length / 3;
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[64 + n * 17]);
        final ReleaseCommandIdsEncoder encoder = new ReleaseCommandIdsEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder()).releaseSeq(releaseSeq);
        final ReleaseCommandIdsEncoder.ReleasesEncoder g = encoder.releasesCount(n);
        for (int i = 0; i < n; i++) {
            g.next().commandIdHigh(entries[3 * i]).idLowFloor(entries[3 * i + 1]);
            // Raw scope byte at entry offset 16 (so 2 can be encoded): header 8 + root 8 + group 4.
            buffer.putByte(MessageHeaderEncoder.ENCODED_LENGTH + ReleaseCommandIdsEncoder.BLOCK_LENGTH + 4
                    + i * ReleaseCommandIdsEncoder.ReleasesEncoder.sbeBlockLength() + 16, (byte) entries[3 * i + 2]);
        }
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength());
    }

    static byte[] durableCreate(long attempt, long userId, long omsOrderId, int side, double price, double qty) {
        return durable(attempt, 0, userId, omsOrderId, 0L, side, price, qty, 0, 0L);
    }

    /**
     * The retired ingress template ids: 1 CreateOrder, 2 CancelOrder, 3 UpdateOrder (the legacy lane) and 28
     * JournalCommandOutcome. None is in the schema any more; a frame naming one is an unknown-template drop.
     */
    static final int[] RETIRED_TEMPLATES = {1, 2, 3, 7, 28};

    /** A frame of {@code templateId} with this build's schema id and version and a zero 37-byte root block. */
    static byte[] retiredTemplate(int templateId) {
        final int block = 37;
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[MessageHeaderEncoder.ENCODED_LENGTH + block]);
        new MessageHeaderEncoder().wrap(buffer, 0).blockLength(block).templateId(templateId)
                .schemaId(MessageHeaderEncoder.SCHEMA_ID).version(MessageHeaderEncoder.SCHEMA_VERSION);
        return buffer.byteArray();
    }

    /** One frame of every retired template id, in {@link #RETIRED_TEMPLATES} order. */
    static List<byte[]> retiredTemplates() {
        final List<byte[]> out = new ArrayList<>();
        for (int t : RETIRED_TEMPLATES) {
            out.add(retiredTemplate(t));
        }
        return out;
    }

    /**
     * The same frame under another header version, root block and bytes unchanged — what a
     * v{@code version} producer sends for these fields (SBE is append-only).
     */
    static byte[] withHeaderVersion(byte[] frame, int version) {
        final byte[] copy = frame.clone();
        new MessageHeaderEncoder().wrap(new UnsafeBuffer(copy), 0).version(version);
        return copy;
    }

    /** Byte-for-byte equality of two frame lists, with the frame index in the message. */
    static void assertFramesEqual(String what, List<byte[]> expected, List<byte[]> actual) {
        org.junit.Assert.assertEquals(what + ": frame count", expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            org.junit.Assert.assertArrayEquals(what + ": frame " + i, expected.get(i), actual.get(i));
        }
    }

    /** Frame invariant: journalSeq 0 iff meEpoch 0, on every frame. */
    static void assertSeqEpochInvariant(List<byte[]> frames) {
        for (int i = 0; i < frames.size(); i++) {
            final byte[] f = frames.get(i);
            org.junit.Assert.assertEquals("frame " + i + ": (journalSeq == 0) == (meEpoch == 0)",
                    BehaviourTwoHarness.journalSeqOf(f) == 0, BehaviourTwoHarness.meEpochOf(f) == 0);
        }
    }

    /** One replica: harness (engine, publisher, journal, state machine) + the real demuxer. */
    static final class Replica implements AutoCloseable {
        final BehaviourTwoHarness h;
        final SbeDemuxer demuxer;

        Replica() {
            this(Engine.deferredUntilConfig());
        }

        Replica(Engine engine) {
            this(engine, com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION);
        }

        /** A replica of the given shape (journaled, dark, view-less or sink-less). */
        Replica(Engine engine, BehaviourTwoHarness.Shape shape) {
            this(engine, com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION, shape);
        }

        /** A replica whose jar accepts header versions up to {@code jarVersion} (a later jar). */
        Replica(Engine engine, int jarVersion) {
            this(engine, jarVersion, BehaviourTwoHarness.Shape.JOURNALED);
        }

        Replica(Engine engine, int jarVersion, BehaviourTwoHarness.Shape shape) {
            h = new BehaviourTwoHarness(engine, shape);
            demuxer = new SbeDemuxer(engine, jarVersion);
            demuxer.setEngineConfigHandler(config -> h.decisions.add(h.sm.onEngineConfig(config)));
            demuxer.setAddMarketHandler((genesisId, expectedConfigVersion, market) ->
                    h.listings.add(h.sm.onAddMarket(genesisId, expectedConfigVersion, market)));
            demuxer.setPrepareMarketHandler(h.sm::onPrepareMarket);
        }

        /**
         * Dispatch one entry as the service does (its time is the engine's monotone log time after the entry's
         * timestamp); return the journal frames it produced.
         */
        List<byte[]> apply(Entry e) {
            h.engine.setCurrentLogPosition(e.position);
            demuxer.dispatchTrusted(new UnsafeBuffer(e.frame), 0, e.frame.length, h.engine.advanceLogTime(e.timestamp));
            return h.drain();
        }

        /** Dispatch entries [from, to); return every journal frame they produced, in order. */
        List<byte[]> apply(List<Entry> log, int from, int to) {
            final List<byte[]> out = new ArrayList<>();
            for (int i = from; i < to; i++) {
                out.addAll(apply(log.get(i)));
            }
            return out;
        }

        byte[] snapshot() {
            final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
            final int len = SnapshotCodec.serialize(h.engine, java.util.concurrent.TimeUnit.MICROSECONDS, buf);
            return Arrays.copyOf(buf.byteArray(), len);
        }

        /** A new config-mode replica restored from this one's snapshot bytes. */
        static Replica restoredFrom(byte[] image) {
            final Replica r = new Replica();
            // The codec restores the tradeId generator into the engine in place.
            SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, r.h.engine);
            return r;
        }

        @Override
        public void close() {
            h.close();
        }
    }
}

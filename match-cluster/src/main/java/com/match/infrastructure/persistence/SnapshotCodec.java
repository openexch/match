// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.orderbook.MatchingEngine;
import com.openexchange.cluster.SnapshotLayouts;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.Long2LongHashMap;

import java.util.Arrays;

/**
 * Pure serialize / deserialize of matching-engine snapshot state to and from a byte buffer,
 * with NO Aeron dependency.
 *
 * <p>Extracted verbatim from {@code AppClusteredService} so the snapshot format — the thing
 * every restart and failover recovers from — has a single source of truth that can be
 * unit-tested for exact round-trip fidelity and byte-level determinism. The byte layout is
 * unchanged from the inline version, so snapshots written before this extraction still
 * recover.</p>
 *
 * <p><b>BYTE FORMAT (must remain stable — live recovery depends on it):</b></p>
 * <pre>
 *   [orderIdGen   : long]
 *   [tradeIdGen   : long]
 *   [numMarkets   : int]
 *   repeat numMarkets:
 *     [marketId      : int]
 *     [numBidOrders  : int][bidOrders : numBidOrders * 4 longs]   // orderId, userId, price, qty
 *     [numAskOrders  : int][askOrders : numAskOrders * 4 longs]
 *   [timerCorrelationId : long]   // trailing; pre-match#25 snapshots may omit it
 *   [omsMapCount : int]           // v9; orderId -> omsOrderId correlation map
 *   repeat omsMapCount:           // written in ASCENDING orderId order for cross-replica determinism
 *     [orderId : long][omsOrderId : long]
 *   [engineConfigPresent : byte = 1]   // EngineConfig; the WHOLE block below is written ONLY when a
 *     [configVersion : long]           // config is recorded. With no config NOTHING is appended —
 *     [impl : byte]                    // a config-less snapshot stays bit-for-bit identical to
 *     [bookCapacity : int]             // today's (the red line). Deserialize is trailing-
 *     [maxMatchesPerOrder : int]       // tolerant: clean EOF where this block would start = no
 *     [maxOrdersPerLevel : int]        // config (legacy snapshot), NOT an error.
 *     [numConfigMarkets : int]         // impl byte: 0=array, 1=direct (EngineImpl wire values).
 *     repeat numConfigMarkets:         // markets in ASCENDING marketId order (the normalized form).
 *       [marketId : int][symbol : 16 bytes ASCII, NUL-padded]
 *       [minPrice : long][maxPrice : long][tickSize : long]
 * </pre>
 *
 *   [identity marker      : byte = 3]  // ONLY when the recorded behaviorVersion >= 2,
 *     [identityBlockVersion : int = 1]  // immediately after the config block and BEFORE the
 *     [behaviorVersion      : int]      // ledger block (the ledger read consumes to the payload
 *     [commandLedgerCapacity: int]      // end). uint32 values: low 32 bits written, read
 *     [maxWireVersion       : int]      // unsigned. 41 bytes. An image carrying it is ALWAYS
 *     [genesisId            : long]     // wrapped in the durable envelope; with an empty ledger
 *     [meEpoch              : long]     // no marker-2 block follows (the payload ends here).
 *     [nextJournalSeq       : long]
 *   [ledger marker : byte = 2] ...     // DurableCommandLedger v1, at behaviour 1 ALWAYS, 0 entries allowed
 * </pre>
 *
 * <p><b>Note for future tails:</b> every optional block starts with a distinct marker byte:
 * 1 config, 3 identity, 2 ledger v1, 4 ledger v2.</p>
 *
 * <p><b>Time trailer (envelopes 3 and 4).</b> The payload ends, after the ledger block, with</p>
 * <pre>
 *   repeat numBookClocks:              // one per market engine, ASCENDING marketId
 *     [marketId : int][bookVersion : long][bookTime : long]
 *   [numBookClocks : int]
 *   [logTime : long]                   // the engine's monotone log time ({@link Engine#logTime()})
 * </pre>
 * <p>read from the end backwards ({@link #timeTrailerLength}). A book clock is the market's book version and book
 * cluster time ({@link MatchingEngine#getBookVersion()}, {@link MatchingEngine#getBookTime()}), so a restored
 * member publishes a quiet market with the version and time a member that never restarted publishes. Envelope 3
 * is the envelope-1 body plus the trailer (behaviour 1), envelope 4 the envelope-2 body plus the trailer
 * (behaviour 2). Envelopes 1 and 2 are retired (a clean genesis): an image without the trailer cannot restore a
 * member that clamps and labels its books like the others.</p>
 *
 * <p><b>Behaviour 2:</b> at a recorded behaviour >= 2 the image is ALWAYS envelope
 * version 4 and its payload is the positional body (omsMap section included), the config block,
 * the identity block, the ledger v2 block (marker 4, also when empty) and the log time, nothing else.
 * Behaviour 1 is envelope version 3 with the v1 ledger block and the log time, ALWAYS (also with 0 entries and
 * before any config, so no bare image is written and the reader refuses one). The
 * reader accepts envelope 3 only without markers 3 and 4, and envelope 4 only with 1, 3, 4 in that
 * order, and then checks R1-R11 (R11: the omsMap keys and the resting legs are in bijection).</p>
 *
 * <pre>
 *   Durable envelope (always; a payload without it is refused):
 *   [DURABLE_MAGIC : long][envelope version : int = 3 | 4][payload length : int][CRC32C : int][payload]</pre>
 *
 * <p><b>Layouts.</b> The envelope version names the image's layout. {@link #LAYOUTS} is the set this build
 * carries: it reads the current layout and the one before it and refuses every other version by name. The
 * layout it WRITES is the one the recorded behaviour version maps to (no recorded config counts as behaviour
 * 1), never a property of the jar, so members running different builds at one log position write identical
 * bytes. An image whose envelope version is not the one its own recorded behaviour writes is refused.</p>
 *
 * <p>All scalars use the buffer's native byte order (Agrona default), identical to the
 * historical inline encode/decode.</p>
 */
public final class SnapshotCodec {

    // Negative magic cannot be a valid historical order-id generator. Whole-frame length + CRC
    // prevents a truncated ledger suffix being mistaken for a valid legacy snapshot.
    static final long DURABLE_MAGIC = -0x434d444c45444745L;

    /** Marker byte of the identity block. */
    static final byte IDENTITY_MARKER = 3;
    /** The only identity block version. */
    static final int IDENTITY_BLOCK_VERSION = 1;
    /** Marker + version + 3 ints + 3 longs. */
    static final int IDENTITY_BLOCK_LENGTH = 1 + 4 + 4 + 4 + 4 + 8 + 8 + 8;
    /** Retired envelope versions: 1 = behaviour 1 (ledger v1), 2 = behaviour >= 2 (ledger v2), no log time. */
    static final int ENVELOPE_V1 = 1;
    static final int ENVELOPE_V2 = 2;
    /** Envelope versions this build writes: 3 = the envelope-1 body + log time, 4 = the envelope-2 body + log time. */
    static final int ENVELOPE_V3 = 3;
    static final int ENVELOPE_V4 = 4;
    /** The log time, the last field of an envelope-3 or envelope-4 payload. */
    static final int LOG_TIME_LENGTH = 8;
    /** The fixed end of the time trailer: the book clock count and the log time. */
    static final int TIME_TRAILER_FIXED_LENGTH = 4 + LOG_TIME_LENGTH;
    /** One book clock: marketId, bookVersion, bookTime. */
    static final int BOOK_CLOCK_LENGTH = 4 + 8 + 8;
    /** Envelope header: magic (8), version (4), payload length (4), CRC32C (4); the payload follows. */
    static final int ENVELOPE_HEADER_LENGTH = 20;
    /** Offset of the payload length inside the envelope header. */
    static final int ENVELOPE_LENGTH_OFFSET = 12;
    /** Offset of the payload CRC32C inside the envelope header. */
    static final int ENVELOPE_CRC_OFFSET = 16;
    /** Offset of the envelope version, the image's layout tag, inside the envelope header. */
    static final int ENVELOPE_VERSION_OFFSET = 8;

    /** One image layout: its writer and its reader. The envelope version is its tag. */
    public interface Layout {
        /** Write the sealed image of {@code engine} at offset 0 of {@code dst}; returns its length. */
        int write(Engine engine, long timerCorrelationId, MutableDirectBuffer dst);

        /** Decode a sealed image of this layout into {@code engine}. */
        Decoded read(DirectBuffer src, int offset, int length, Engine engine);
    }

    private static Layout envelope(final int version) {
        return new Layout() {
            @Override
            public int write(final Engine engine, final long timerCorrelationId, final MutableDirectBuffer dst) {
                return serializeEnvelope(engine, timerCorrelationId, dst, version);
            }

            @Override
            public Decoded read(final DirectBuffer src, final int offset, final int length, final Engine engine) {
                return deserializeEnvelope(src, offset, length, engine, version);
            }
        };
    }

    /**
     * The layouts this build carries: envelope 4 is written from behaviour 2 on, envelope 3 at behaviour 1. Both
     * carry the log time; envelopes 1 and 2 (the same bodies without it) are retired at this clean genesis. A next
     * layout joins as the current one with the behaviour version that adopts it; envelope 4 then becomes the
     * previous one and envelope 3 is retired.
     */
    public static final SnapshotLayouts<Layout> LAYOUTS = SnapshotLayouts.<Layout>of("matching snapshot")
            .current(ENVELOPE_V4, ENVELOPE_V4, 2L, envelope(ENVELOPE_V4))
            .previous(ENVELOPE_V3, ENVELOPE_V3, 1L, envelope(ENVELOPE_V3))
            .retired(ENVELOPE_V2, ENVELOPE_V2)
            .retired(ENVELOPE_V1, ENVELOPE_V1)
            .build();

    private SnapshotCodec() {
    }

    /** The behaviour version that decides the layout: the recorded one, or 1 while no config is recorded. */
    static long recordedBehavior(final Engine engine) {
        final com.match.application.engine.EngineConfigState config = engine.getEngineConfig();
        return config == null ? com.match.application.engine.EngineConfigState.DEFAULT_BEHAVIOR_VERSION
                : config.behaviorVersion;
    }

    /**
     * The state hash of a sealed image: the CRC32C of its payload that the envelope already carries, as an
     * unsigned value in {@code 0..4294967295}. {@link #serialize} computed it over the payload (the envelope
     * header excluded) and {@link #deserialize} verifies it, so reading it back costs no second pass and no
     * allocation.
     *
     * <p>The payload is a function of replicated state only (books, generators, the sorted omsMap, the
     * normalized config, identity, ledger and the time trailer, whose book versions are log positions of
     * applied commands; not the snapshot's own position, no wall clock, no member id), so two healthy
     * members that snapshot at one log position produce the same value. It is telemetry: 32 bits, so two
     * different states collide with probability 2^-32 per comparison.</p>
     *
     * @param image  the buffer holding the sealed image
     * @param offset where the image starts (the envelope magic)
     * @param length the image length, envelope included, as {@link #serialize} returned it
     * @throws IllegalArgumentException when the bytes are not one whole sealed image of {@code length}
     */
    public static long stateHash(final DirectBuffer image, final int offset, final int length) {
        if (offset < 0 || length < ENVELOPE_HEADER_LENGTH || offset > image.capacity()
                || length > image.capacity() - offset) {
            throw new IllegalArgumentException("not a sealed snapshot image: offset=" + offset + " length=" + length
                    + " capacity=" + image.capacity());
        }
        if (image.getLong(offset) != DURABLE_MAGIC
                || image.getInt(offset + ENVELOPE_LENGTH_OFFSET) != length - ENVELOPE_HEADER_LENGTH) {
            throw new IllegalArgumentException("not a sealed snapshot image of length " + length
                    + ": envelope magic or payload length does not match");
        }
        return Integer.toUnsignedLong(image.getInt(offset + ENVELOPE_CRC_OFFSET));
    }

    /**
     * Scalars recovered from a snapshot. The {@code Engine}'s order-id and trade-id
     * generators are applied in place by {@link #deserialize}; only {@code timerCorrelationId}
     * is for the caller (the timer manager).
     */
    public static final class Decoded {
        /** Order-id generator value (already applied to the engine by {@link #deserialize}). */
        public final long orderIdGenerator;
        /** Trade-id generator value (already applied to the engine by {@link #deserialize}; for logs). */
        public final long tradeIdGenerator;
        /** Legacy timer correlation counter — caller applies only if {@link #timerCorrelationIdPresent}. */
        public final long timerCorrelationId;
        /** False for pre-match#25 snapshots that don't carry the trailing timer counter. */
        public final boolean timerCorrelationIdPresent;
        /** Orders that could NOT be restored (geometry mismatch / unknown market) — state loss; callers must log. */
        public final int rejectedOrders;
        /** Bytes consumed from the payload (for diagnostics). */
        public final int bytesConsumed;
        /** Slice C: true when the snapshot carried an engineConfig block (already restored into
         *  the engine — {@code engine.getEngineConfig()}). False for legacy/config-less snapshots. */
        public final boolean engineConfigPresent;
        /** True when the image carried the identity block (recorded behaviour >= 2); the
         *  identity is then already bound on {@code engine.meIdentity()}. */
        public final boolean identityPresent;

        Decoded(long orderIdGenerator, long tradeIdGenerator, long timerCorrelationId,
                boolean timerCorrelationIdPresent, int rejectedOrders, int bytesConsumed,
                boolean engineConfigPresent, boolean identityPresent) {
            this.identityPresent = identityPresent;
            this.orderIdGenerator = orderIdGenerator;
            this.tradeIdGenerator = tradeIdGenerator;
            this.timerCorrelationId = timerCorrelationId;
            this.timerCorrelationIdPresent = timerCorrelationIdPresent;
            this.rejectedOrders = rejectedOrders;
            this.bytesConsumed = bytesConsumed;
            this.engineConfigPresent = engineConfigPresent;
        }
    }

    /**
     * Serialize engine state plus the externally-held timer counter into {@code dst}.
     *
     * <p>The trade-id generator is engine-owned and read from
     * {@link Engine#getTradeIdGenerator()} (payload offset 8, layout unchanged); the earlier
     * form that took it as an argument is gone, so no second copy can be written.</p>
     *
     * @param engine             matching engine whose order books + id generators are written
     * @param timerCorrelationId current timer correlation counter (held by the timer manager)
     * @param dst                destination buffer (an {@code ExpandableArrayBuffer} grows as needed)
     * @return number of bytes written — offer {@code dst, 0, length}
     */
    public static int serialize(Engine engine, long timerCorrelationId, MutableDirectBuffer dst) {
        return serialize(LAYOUTS, engine, timerCorrelationId, dst);
    }

    /**
     * {@link #serialize(Engine, long, MutableDirectBuffer)} against a given set of layouts: the layout written is
     * the one the engine's recorded behaviour version maps to.
     */
    public static int serialize(SnapshotLayouts<Layout> layouts, Engine engine, long timerCorrelationId,
                                MutableDirectBuffer dst) {
        return layouts.writtenBy(recordedBehavior(engine)).codec().write(engine, timerCorrelationId, dst);
    }

    private static int serializeEnvelope(Engine engine, long timerCorrelationId, MutableDirectBuffer dst,
                                         int envelopeVersion) {
        final long tradeIdGenerator = engine.getTradeIdGenerator();
        int pos = 0;

        dst.putLong(pos, engine.getOrderIdGenerator());
        pos += 8;

        dst.putLong(pos, tradeIdGenerator);
        pos += 8;

        final Int2ObjectHashMap<MatchingEngine> engines = engine.getEngines();
        dst.putInt(pos, engines.size());
        pos += 4;

        // Iterate exactly as the historical inline encoder did — market order is part of the
        // byte format and must stay stable for byte-identical snapshots.
        //
        // This is safe only because Engine's constructor puts every MarketConfig.ALL_MARKETS entry in,
        // in that fixed order, and nothing is ever removed: the table layout is therefore the same on a
        // node that replayed from genesis and one that restored a snapshot. Make markets lazily created,
        // dynamically listed, or removable and that stops holding — the snapshot bytes would start
        // depending on the order markets were first traded, and comparing two nodes' snapshots would
        // report divergence on books that agree. Sort by marketId here if that day comes. (The core
        // had exactly this defect in its account/hold maps; see BalanceSnapshotCodec.)
        final Int2ObjectHashMap<MatchingEngine>.KeyIterator keyIt = engines.keySet().iterator();
        while (keyIt.hasNext()) {
            final int marketId = keyIt.nextInt();
            final MatchingEngine matchingEngine = engines.get(marketId);

            dst.putInt(pos, marketId);
            pos += 4;

            final long[] bidOrders = matchingEngine.getBidOrders();
            dst.putInt(pos, bidOrders.length / 4);
            pos += 4;
            for (long value : bidOrders) {
                dst.putLong(pos, value);
                pos += 8;
            }

            final long[] askOrders = matchingEngine.getAskOrders();
            dst.putInt(pos, askOrders.length / 4);
            pos += 4;
            for (long value : askOrders) {
                dst.putLong(pos, value);
                pos += 8;
            }
        }

        dst.putLong(pos, timerCorrelationId);
        pos += 8;

        // v9: the orderId -> omsOrderId correlation map (maker omsOrderId lookup on a fill).
        // Long2LongHashMap iteration order is NOT deterministic across nodes that inserted in a
        // different sequence, so writing it in native iteration order would fork snapshot bytes
        // between replicas and break byte-determinism / cross-impl tests. Write it in ASCENDING
        // orderId order: collect keys, Arrays.sort, emit (orderId, omsOrderId) pairs. The snapshot
        // is not a hot path, so the sort cost is acceptable.
        final Long2LongHashMap omsMap = engine.getOrderIdToOmsOrderId();
        final int omsMapCount = omsMap.size();
        final long[] sortedOrderIds = new long[omsMapCount];
        int k = 0;
        final Long2LongHashMap.KeyIterator keyIter = omsMap.keySet().iterator();
        while (keyIter.hasNext()) {
            sortedOrderIds[k++] = keyIter.nextValue();
        }
        Arrays.sort(sortedOrderIds);
        dst.putInt(pos, omsMapCount);
        pos += 4;
        for (int i = 0; i < omsMapCount; i++) {
            final long orderId = sortedOrderIds[i];
            dst.putLong(pos, orderId);
            pos += 8;
            dst.putLong(pos, omsMap.get(orderId));
            pos += 8;
        }

        // Slice C: the engineConfig block — appended ONLY when a config is recorded. With no
        // config, NOTHING is written here, so a config-less snapshot is bit-for-bit identical to
        // the pre-EngineConfig format (the red line: no EngineConfig in the log = identical behavior).
        // Markets are already normalized (marketId-ascending) in EngineConfigState, so these
        // bytes are deterministic across replicas and across serialize passes.
        final com.match.application.engine.EngineConfigState config = engine.getEngineConfig();
        if (config != null) {
            dst.putByte(pos, (byte) 1);
            pos += 1;
            dst.putLong(pos, config.configVersion);
            pos += 8;
            dst.putByte(pos, (byte) (com.match.application.engine.EngineConfigState.IMPL_DIRECT
                    .equals(config.impl) ? 1 : 0)); // EngineImpl wire values: 0=array, 1=direct
            pos += 1;
            dst.putInt(pos, (int) config.bookCapacity);
            pos += 4;
            dst.putInt(pos, (int) config.maxMatchesPerOrder);
            pos += 4;
            dst.putInt(pos, (int) config.maxOrdersPerLevel);
            pos += 4;
            dst.putInt(pos, config.markets.length);
            pos += 4;
            for (final com.match.application.engine.EngineConfigState.MarketDef m : config.markets) {
                dst.putInt(pos, m.marketId);
                pos += 4;
                pos = putPaddedSymbol(dst, pos, m.symbol);
                dst.putLong(pos, m.minPrice);
                pos += 8;
                dst.putLong(pos, m.maxPrice);
                pos += 8;
                dst.putLong(pos, m.tickSize);
                pos += 8;
            }
        }

        // The identity block, only at a recorded behaviour >= 2 (a behaviour-1 image is
        // byte-identical to the original serializer). It forces the envelope, so an older jar meets byte 3
        // where it expects the ledger marker and fails closed ("Durable snapshot ledger missing").
        final boolean identityBlock = config != null && config.behaviorVersion >= 2;
        if (envelopeVersion != (identityBlock ? ENVELOPE_V4 : ENVELOPE_V3)) {
            throw new IllegalStateException("[SNAPSHOT] the envelope-" + envelopeVersion + " writer was handed a behaviour-"
                    + recordedBehavior(engine) + " engine: refusing to write a snapshot");
        }
        if (identityBlock) {
            final com.match.application.engine.MeIdentity identity = engine.meIdentity();
            dst.putByte(pos, IDENTITY_MARKER);
            pos += 1;
            dst.putInt(pos, IDENTITY_BLOCK_VERSION);
            pos += 4;
            dst.putInt(pos, (int) config.behaviorVersion); // low 32 bits of the uint32
            pos += 4;
            dst.putInt(pos, (int) config.commandLedgerCapacity);
            pos += 4;
            dst.putInt(pos, (int) config.maxWireVersion);
            pos += 4;
            dst.putLong(pos, config.genesisId);
            pos += 8;
            dst.putLong(pos, identity.meEpoch());
            pos += 8;
            dst.putLong(pos, identity.nextJournalSeq());
            pos += 8;
        }

        if (identityBlock) {
            // The ledger v2 block, always (empty too), and envelope 4.
            final com.match.application.engine.DurableCommandLedgerV2 ledger = engine.ledgerV2();
            if (ledger == null) {
                throw new IllegalStateException("[SNAPSHOT] behaviour " + config.behaviorVersion
                        + " engine without a ledger v2: refusing to write a snapshot");
            }
            if (engine.commandLedger().size() > 0) {
                throw new IllegalStateException("[SNAPSHOT] behaviour " + config.behaviorVersion
                        + " engine holds " + engine.commandLedger().size() + " ledger v1 entries");
            }
            pos = ledger.write(dst, pos);
        } else {
            // The v1 ledger block is ALWAYS written at behaviour 1 (0 entries included),
            // and so is the envelope: a bare image is never written, so the reader can refuse one.
            pos = engine.commandLedger().write(dst, pos);
        }
        // The time trailer ends the payload (envelopes 3 and 4): the book clocks, their count, the log time.
        pos = writeBookClocks(engine, dst, pos);
        dst.putLong(pos, engine.logTime());
        pos += LOG_TIME_LENGTH;
        {
            byte[] payload = new byte[pos]; dst.getBytes(0,payload);
            var crc = new java.util.zip.CRC32C(); crc.update(payload,0,payload.length);
            dst.putLong(0,DURABLE_MAGIC); dst.putInt(ENVELOPE_VERSION_OFFSET, envelopeVersion); dst.putInt(12,pos);
            dst.putInt(ENVELOPE_CRC_OFFSET,(int)crc.getValue()); dst.putBytes(20,payload); pos+=20;
        }
        return pos;
    }

    /** Slice C: fixed 16-byte ASCII symbol, NUL-padded (mirrors the wire's char[16] Symbol type). */
    private static int putPaddedSymbol(MutableDirectBuffer dst, int pos, String symbol) {
        for (int i = 0; i < SYMBOL_LENGTH; i++) {
            dst.putByte(pos + i, i < symbol.length() ? (byte) symbol.charAt(i) : (byte) 0);
        }
        return pos + SYMBOL_LENGTH;
    }

    private static final int SYMBOL_LENGTH =
            com.match.application.engine.EngineConfigState.MAX_SYMBOL_LENGTH;

    /**
     * Decode a complete (reassembled) snapshot payload into {@code engine}, restoring its order
     * books and its order-id and trade-id generators in place. The timer correlation counter is
     * returned in {@link Decoded} for the caller to apply to its timer manager.
     *
     * @param src    source buffer
     * @param offset start of the payload within {@code src}
     * @param length payload length in bytes
     * @param engine engine to restore into (its books are cleared and repopulated)
     */
    public static Decoded deserialize(DirectBuffer src, int offset, int length, Engine engine) {
        return deserialize(LAYOUTS, src, offset, length, engine);
    }

    /** {@link #deserialize(DirectBuffer, int, int, Engine)} against a given set of layouts. */
    public static Decoded deserialize(SnapshotLayouts<Layout> layouts, DirectBuffer src, int offset, int length,
                                      Engine engine) {
        if (offset<0 || length<20 || offset>src.capacity() || length>src.capacity()-offset)
            throw new IllegalStateException("Invalid snapshot frame");
        // The envelope is mandatory, and its version is the layout tag: nothing is decoded for a version this
        // build does not read.
        if (src.getLong(offset) != DURABLE_MAGIC) {
            throw new IllegalStateException("snapshot envelope magic missing (length=" + length
                    + "): refusing a bare or foreign snapshot image");
        }
        final int envelopeVersion = src.getInt(offset + ENVELOPE_VERSION_OFFSET);
        final Decoded decoded = layouts.readerFor(envelopeVersion).codec().read(src, offset, length, engine);
        // the behaviour version the image itself recorded decides which layout it had to be written in
        layouts.requireWrittenBy(envelopeVersion, recordedBehavior(engine));
        return decoded;
    }

    private static Decoded deserializeEnvelope(DirectBuffer src, int offset, int length, Engine engine,
                                               int expectedEnvelopeVersion) {
        if (offset<0 || length<20 || offset>src.capacity() || length>src.capacity()-offset)
            throw new IllegalStateException("Invalid snapshot frame");
        final int originalOffset = offset;
        // The envelope is mandatory. A bare image (the v0.5.0-beta tag layout, or an earlier
        // image with an empty ledger) is byte-identical in shape to a foreign one: refuse it, read nothing.
        if (src.getLong(offset) != DURABLE_MAGIC) {
            throw new IllegalStateException("snapshot envelope magic missing (length=" + length
                    + "): refusing a bare or foreign snapshot image");
        }
        final boolean durableEnvelope = true;
        // Envelope 4 = a behaviour >= 2 image (ledger v2, R1-R11); envelope 3 = behaviour 1 (ledger v1).
        final boolean envelopeV2 = durableEnvelope && src.getInt(offset + 8) == ENVELOPE_V4;
        if (durableEnvelope) {
            final int envelopeVersion = src.getInt(offset + 8);
            if (envelopeVersion != expectedEnvelopeVersion || src.getInt(offset+12)!=length-20)
                throw new IllegalStateException("Unsupported/truncated durable snapshot");
            byte[] payload = new byte[length-20]; src.getBytes(offset+20,payload);
            var crc = new java.util.zip.CRC32C(); crc.update(payload,0,payload.length);
            if ((int)crc.getValue()!=src.getInt(offset+ENVELOPE_CRC_OFFSET)) throw new IllegalStateException("Corrupt durable snapshot");
            offset+=20; length-=20;
        }
        if (length < TIME_TRAILER_FIXED_LENGTH) {
            throw new IllegalStateException("[SNAPSHOT] envelope " + expectedEnvelopeVersion + " payload of " + length
                    + " bytes has no time trailer (corrupt snapshot)");
        }
        // The time trailer, read from the end; every block before it ends at `end`.
        final long logTime = src.getLong(offset + length - LOG_TIME_LENGTH);
        final int bookClockCount = src.getInt(offset + length - TIME_TRAILER_FIXED_LENGTH);
        if (bookClockCount < 0
                || (long) bookClockCount * BOOK_CLOCK_LENGTH > length - TIME_TRAILER_FIXED_LENGTH) {
            throw new IllegalStateException("[SNAPSHOT] book clock count " + bookClockCount + " out of range"
                    + " (corrupt snapshot)");
        }
        int pos = offset;
        final int end = offset + length - TIME_TRAILER_FIXED_LENGTH - bookClockCount * BOOK_CLOCK_LENGTH;

        final long orderIdGen = src.getLong(pos);
        pos += 8;
        engine.setOrderIdGenerator(orderIdGen);

        final long tradeIdGen = src.getLong(pos);
        pos += 8;
        engine.setTradeIdGenerator(tradeIdGen);

        final int numMarkets = src.getInt(pos);
        pos += 4;

        // Slice C: on a config-mode node the engine map is EMPTY here — its engines can only be
        // built from the engineConfig block, which sits AFTER the market books in the byte
        // layout. Park each market's book arrays and restore them once the config has rebuilt
        // the engines. On a legacy node (engines exist) parking never happens and an unknown
        // market keeps today's exact skip behavior.
        final boolean enginesWereEmpty = !engine.hasEngines();
        final java.util.ArrayList<long[][]> parkedBooks = new java.util.ArrayList<>(); // {bid, ask}
        final java.util.ArrayList<Integer> parkedMarketIds = new java.util.ArrayList<>();

        int rejected = 0;
        for (int m = 0; m < numMarkets; m++) {
            final int marketId = src.getInt(pos);
            pos += 4;

            final MatchingEngine matchingEngine = engine.getEngine(marketId);
            if (matchingEngine == null && !enginesWereEmpty) {
                // Unknown market in this build — skip its bytes to keep parsing aligned.
                final int numBidOrders = src.getInt(pos);
                pos += 4;
                pos += numBidOrders * 4 * 8;
                final int numAskOrders = src.getInt(pos);
                pos += 4;
                pos += numAskOrders * 4 * 8;
                continue;
            }

            final int numBidOrders = src.getInt(pos);
            pos += 4;
            final long[] bidOrders = new long[numBidOrders * 4];
            for (int i = 0; i < bidOrders.length; i++) {
                bidOrders[i] = src.getLong(pos);
                pos += 8;
            }

            final int numAskOrders = src.getInt(pos);
            pos += 4;
            final long[] askOrders = new long[numAskOrders * 4];
            for (int i = 0; i < askOrders.length; i++) {
                askOrders[i] = src.getLong(pos);
                pos += 8;
            }

            if (matchingEngine == null) {
                // Config-mode fresh restore: engines don't exist yet — park until the config
                // block (below) has rebuilt them.
                parkedMarketIds.add(marketId);
                parkedBooks.add(new long[][]{bidOrders, askOrders});
                continue;
            }
            rejected += matchingEngine.restoreFromSnapshot(bidOrders, askOrders);
        }

        long timerCorrelationId = 0;
        boolean timerPresent = false;
        if (pos + 8 <= end) {
            timerCorrelationId = src.getLong(pos);
            pos += 8;
            timerPresent = true;
        }

        // v9: restore the orderId -> omsOrderId map, written ascending by serialize(). Cleared
        // first so a reused engine can't retain stale entries. Guarded like the trailing timer field
        // so a hand-built partial buffer (unit tests) or a pre-v9 snapshot lacking this section
        // decodes cleanly; a real v9 snapshot always carries at least the 4-byte count. Restored
        // directly into the engine — no Decoded field is needed.
        // Written through LegIndex (clear + restore per pair), never into the
        // raw map. Envelope 2 (R11): the section is mandatory, its keys strictly ascending and its
        // values >= 1; the bijection with the resting legs is checked once the books are restored.
        final com.match.application.engine.LegIndex legIndex = engine.legIndex();
        legIndex.clear();
        int omsMapCount = -1;
        if (envelopeV2 && end - pos < 4) {
            throw new IllegalStateException("[SNAPSHOT] R11: envelope 4 without the omsMap section (corrupt snapshot)");
        }
        if (pos + 4 <= end) {
            omsMapCount = src.getInt(pos);
            pos += 4;
            if (envelopeV2 && (omsMapCount < 0 || (long) omsMapCount * 16 > end - pos)) {
                throw new IllegalStateException("[SNAPSHOT] R11: omsMap count " + omsMapCount + " out of range (corrupt snapshot)");
            }
            long previousKey = 0;
            for (int i = 0; i < omsMapCount; i++) {
                final long orderId = src.getLong(pos);
                pos += 8;
                final long omsOrderId = src.getLong(pos);
                pos += 8;
                if (envelopeV2) {
                    if (i > 0 && orderId <= previousKey) {
                        throw new IllegalStateException("[SNAPSHOT] R11: omsMap keys not strictly ascending at "
                                + i + " (orderId " + orderId + ") (corrupt snapshot)");
                    }
                    if (omsOrderId < 1) {
                        throw new IllegalStateException("[SNAPSHOT] R11: omsMap value " + omsOrderId + " for orderId "
                                + orderId + " (corrupt snapshot)");
                    }
                    previousKey = orderId;
                }
                legIndex.restore(orderId, omsOrderId);
            }
        }

        // The trailing engineConfig block. TRAILING-TOLERANT: clean EOF here means the
        // snapshot predates EngineConfig or was taken with no config recorded — NOT an error. A
        // present byte of 0 is likewise "explicitly no config". Only present byte 1 carries the
        // block; a truncated block then fails loudly (buffer bounds), which is correct for a
        // corrupt snapshot.
        boolean engineConfigPresent = false;
        boolean identityPresent = false;
        boolean ledgerV2Restored = false;
        if (envelopeV2 && !(pos + 1 <= end && src.getByte(pos) == 1)) {
            throw new IllegalStateException("[SNAPSHOT] envelope 4 without the engineConfig block (marker 1)"
                    + " (corrupt snapshot)");
        }
        if (pos + 1 <= end && src.getByte(pos) == IDENTITY_MARKER) {
            throw new IllegalStateException("[SNAPSHOT] identity block without a preceding engineConfig"
                    + " block (corrupt snapshot)");
        }
        if (pos + 1 <= end && src.getByte(pos) == 1) {
            pos += 1;
            final long configVersion = src.getLong(pos);
            pos += 8;
            final byte implByte = src.getByte(pos);
            pos += 1;
            final long bookCapacity = src.getInt(pos);
            pos += 4;
            final long maxMatchesPerOrder = src.getInt(pos);
            pos += 4;
            final long maxOrdersPerLevel = src.getInt(pos);
            pos += 4;
            final int numConfigMarkets = src.getInt(pos);
            pos += 4;
            final com.match.application.engine.EngineConfigState.MarketDef[] defs =
                    new com.match.application.engine.EngineConfigState.MarketDef[numConfigMarkets];
            for (int i = 0; i < numConfigMarkets; i++) {
                final int marketId = src.getInt(pos);
                pos += 4;
                final String symbol = getPaddedSymbol(src, pos);
                pos += SYMBOL_LENGTH;
                final long minPrice = src.getLong(pos);
                pos += 8;
                final long maxPrice = src.getLong(pos);
                pos += 8;
                final long tickSize = src.getLong(pos);
                pos += 8;
                defs[i] = new com.match.application.engine.EngineConfigState.MarketDef(
                        marketId, symbol, minPrice, maxPrice, tickSize);
            }
            // Reader order: the identity block directly follows the config
            // block and is parsed BEFORE the config is built, so the engines are created from the
            // 10-field config and the identity is bound only after them.
            long behaviorVersion = com.match.application.engine.EngineConfigState.DEFAULT_BEHAVIOR_VERSION;
            long commandLedgerCapacity =
                    com.match.application.engine.EngineConfigState.DEFAULT_COMMAND_LEDGER_CAPACITY;
            long genesisId = com.match.application.engine.EngineConfigState.DEFAULT_GENESIS_ID;
            long maxWireVersion = com.match.application.engine.EngineConfigState.DEFAULT_MAX_WIRE_VERSION;
            long meEpoch = 0;
            long nextJournalSeq = 0;
            if (pos + 1 <= end && src.getByte(pos) == IDENTITY_MARKER) {
                if (!durableEnvelope) {
                    throw new IllegalStateException("[SNAPSHOT] identity block in an image without the"
                            + " durable envelope (no CRC, no end check): corrupt snapshot");
                }
                if (!envelopeV2) {
                    // An envelope-3 image with the identity block is never written.
                    throw new IllegalStateException("[SNAPSHOT] identity block (marker 3) in an envelope-3"
                            + " image: a behaviour >= 2 image is envelope 4 with a ledger v2 block (corrupt or"
                            + " pre-ledger-v2 snapshot)");
                }
                if (end - pos < IDENTITY_BLOCK_LENGTH) {
                    throw new IllegalStateException("[SNAPSHOT] truncated identity block: "
                            + (end - pos) + " of " + IDENTITY_BLOCK_LENGTH + " bytes");
                }
                pos += 1;
                final int blockVersion = src.getInt(pos);
                pos += 4;
                behaviorVersion = src.getInt(pos) & 0xFFFFFFFFL;
                pos += 4;
                commandLedgerCapacity = src.getInt(pos) & 0xFFFFFFFFL;
                pos += 4;
                maxWireVersion = src.getInt(pos) & 0xFFFFFFFFL;
                pos += 4;
                genesisId = src.getLong(pos);
                pos += 8;
                meEpoch = src.getLong(pos);
                pos += 8;
                nextJournalSeq = src.getLong(pos);
                pos += 8;
                if (blockVersion != IDENTITY_BLOCK_VERSION) {
                    throw new IllegalStateException("[SNAPSHOT] unsupported identity block version "
                            + blockVersion);
                }
                if (behaviorVersion < 2) {
                    throw new IllegalStateException("[SNAPSHOT] identity block with behaviorVersion "
                            + behaviorVersion + " < 2 (corrupt snapshot)");
                }
                if (meEpoch != genesisId) {
                    throw new IllegalStateException("[SNAPSHOT] identity block meEpoch " + meEpoch
                            + " != genesisId " + genesisId + " (corrupt snapshot)");
                }
                if (nextJournalSeq < 2) {
                    throw new IllegalStateException("[SNAPSHOT] identity block nextJournalSeq "
                            + nextJournalSeq + " < 2 (corrupt snapshot)");
                }
                identityPresent = true;
            }

            final com.match.application.engine.EngineConfigState config =
                    com.match.application.engine.EngineConfigState.of(configVersion,
                            implByte == 1 ? com.match.application.engine.EngineConfigState.IMPL_DIRECT
                                          : com.match.application.engine.EngineConfigState.IMPL_ARRAY,
                            bookCapacity, maxMatchesPerOrder, maxOrdersPerLevel, defs,
                            behaviorVersion, commandLedgerCapacity, genesisId, maxWireVersion);
            engineConfigPresent = true;

            // A recorded config was validated at accept time (S-a..S-c), so an invalid one here
            // means snapshot corruption: fail the boot loudly in both launch modes rather than
            // build or record a half-wrong engine. A structurally valid but unsupported value
            // (behaviour 3, ceiling 13) is restored; the node-local check then halts the node.
            final String invalid = config.invalidReason();
            if (invalid != null) {
                throw new IllegalStateException(
                        "[SNAPSHOT] engineConfig block is invalid (corrupt snapshot?): " + invalid);
            }

            if (enginesWereEmpty) {
                // Config-mode fresh-from-snapshot: rebuild the engines from the recorded config —
                // identically to the original creation (same normalized market order) — then
                // restore the parked books.
                engine.createEnginesFromConfig(config);
                for (int i = 0; i < parkedMarketIds.size(); i++) {
                    final int marketId = parkedMarketIds.get(i);
                    final MatchingEngine me = engine.getEngine(marketId);
                    final long[][] books = parkedBooks.get(i);
                    if (me == null) {
                        // A market with books in the snapshot but absent from the recorded config
                        // — state loss; count every order loudly, never drop silently.
                        final int lost = books[0].length / 4 + books[1].length / 4;
                        rejected += lost;
                        System.err.println("[SNAPSHOT] ERROR: market " + marketId + " has " + lost
                                + " order(s) in the snapshot but is NOT in the recorded engineConfig"
                                + " — orders dropped (state loss)");
                        continue;
                    }
                    rejected += me.restoreFromSnapshot(books[0], books[1]);
                }
            } else {
                // Legacy-mode (env-built) engines restoring a config-bearing snapshot: record the
                // declared truth without recreating anything (the adopt shape). Whether THIS node
                // matches it is the caller's cross-check (AppClusteredService fail-fast).
                engine.setEngineConfig(config);
            }
            // Only now bind the identity, in both branches.
            if (identityPresent) {
                // Through the engine, which turns dense journalSeq allocation on.
                engine.restoreIdentity(meEpoch, nextJournalSeq, behaviorVersion);
            }
            if (envelopeV2) {
                if (!identityPresent) {
                    throw new IllegalStateException("[SNAPSHOT] envelope 4 without the identity block (marker 3)"
                            + " after the config block (corrupt snapshot)");
                }
                // R1-R10: the ledger v2 block ends the payload.
                engine.restoreLedgerV2(com.match.application.engine.DurableCommandLedgerV2.read(
                        src, pos, end, commandLedgerCapacity));
                pos = end;
                ledgerV2Restored = true;
            }
        } else if (enginesWereEmpty && !parkedMarketIds.isEmpty()) {
            // A deferred node restoring an image that has market books but NO config block: this build
            // creates engines only from a recorded EngineConfig, so there is nothing to restore the books
            // into. Refused (the node stops); the way out is a clean genesis. An image without books
            // (nothing to lose) still restores.
            int lost = 0;
            for (final long[][] books : parkedBooks) {
                lost += books[0].length / 4 + books[1].length / 4;
            }
            throw new IllegalStateException("[SNAPSHOT] refused: the image carries " + lost + " order(s) in "
                    + parkedMarketIds.size() + " market(s) and no engineConfig block; this build creates engines"
                    + " only from a recorded EngineConfig (a clean genesis is required)");
        }

        if (ledgerV2Restored) {
            engine.commandLedger().clear();
            checkLegBijection(engine, omsMapCount, rejected);
        } else if (durableEnvelope && pos < end && src.getByte(pos) == com.match.application.engine.DurableCommandLedgerV2.MARKER) {
            throw new IllegalStateException("[SNAPSHOT] ledger v2 block (marker 4) in an envelope-3 image (corrupt snapshot)");
        } else if (pos < end && src.getByte(pos) == 2) pos = engine.commandLedger().read(src,pos,end);
        else {
            // Inside envelope 3 the v1 ledger block is mandatory (it is why the envelope exists).
            if (durableEnvelope) throw new IllegalStateException("Durable snapshot ledger missing");
            engine.commandLedger().clear();
        }
        if (durableEnvelope && pos!=end) throw new IllegalStateException("Durable snapshot has trailing bytes");
        restoreBookClocks(src, end, bookClockCount, engine, enginesWereEmpty);
        engine.restoreLogTime(logTime);
        return new Decoded(orderIdGen, tradeIdGen, timerCorrelationId, timerPresent,
                rejected, offset + length - originalOffset, engineConfigPresent, identityPresent);
    }

    /** Write one book clock per market engine, ascending marketId, then their count. */
    private static int writeBookClocks(final Engine engine, final MutableDirectBuffer dst, int pos) {
        final Int2ObjectHashMap<MatchingEngine> engines = engine.getEngines();
        final int[] ids = new int[engines.size()];
        int n = 0;
        final Int2ObjectHashMap<MatchingEngine>.KeyIterator keys = engines.keySet().iterator();
        while (keys.hasNext()) {
            ids[n++] = keys.nextInt();
        }
        Arrays.sort(ids);
        for (final int id : ids) {
            final MatchingEngine me = engines.get(id);
            dst.putInt(pos, id);
            pos += 4;
            dst.putLong(pos, me.getBookVersion());
            pos += 8;
            dst.putLong(pos, me.getBookTime());
            pos += 8;
        }
        dst.putInt(pos, ids.length);
        return pos + 4;
    }

    /**
     * Restore the book clocks once the engines exist. Strictly ascending marketIds; on a config-built engine
     * set (the production path) the clocks name exactly the engines, anything else is a corrupt image. Around
     * test-factory engines (the removed legacy mode) a clock of an unknown market is skipped, as its book is.
     */
    private static void restoreBookClocks(final DirectBuffer src, int pos, final int count, final Engine engine,
                                          final boolean enginesWereEmpty) {
        int previous = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            final int marketId = src.getInt(pos);
            final long bookVersion = src.getLong(pos + 4);
            final long bookTime = src.getLong(pos + 12);
            pos += BOOK_CLOCK_LENGTH;
            if (i > 0 && marketId <= previous) {
                throw new IllegalStateException("[SNAPSHOT] book clocks not strictly ascending at " + i
                        + " (market " + marketId + ") (corrupt snapshot)");
            }
            previous = marketId;
            final MatchingEngine me = engine.getEngine(marketId);
            if (me == null) {
                if (enginesWereEmpty) {
                    throw new IllegalStateException("[SNAPSHOT] book clock for market " + marketId
                            + " without a market engine (corrupt snapshot)");
                }
                continue;
            }
            me.setBookVersion(bookVersion);
            me.setBookTime(bookTime);
        }
        if (enginesWereEmpty && count != engine.getEngines().size()) {
            throw new IllegalStateException("[SNAPSHOT] " + count + " book clock(s) for "
                    + engine.getEngines().size() + " market engine(s) (corrupt snapshot)");
        }
    }

    /**
     * The length of the time trailer at the end of a sealed image of {@code imageLength} bytes: the book clocks,
     * their count and the log time. The blocks before it end at {@code imageLength - timeTrailerLength}.
     */
    static int timeTrailerLength(final DirectBuffer image, final int imageLength) {
        return TIME_TRAILER_FIXED_LENGTH + image.getInt(imageLength - TIME_TRAILER_FIXED_LENGTH) * BOOK_CLOCK_LENGTH;
    }

    /** {@link #timeTrailerLength(DirectBuffer, int)} of a whole image. */
    static int timeTrailerLength(final byte[] image) {
        return timeTrailerLength(new org.agrona.concurrent.UnsafeBuffer(image), image.length);
    }

    /**
     * R11 (envelope 4, both directions of the omsMap / resting-leg bijection): every book restored every order, the number
     * of resting orders over all books equals the omsMap count, and every key rests on some book,
     * so keys and resting legs are in bijection (the keys are already strictly ascending).
     */
    private static void checkLegBijection(Engine engine, int omsMapCount, int rejectedOrders) {
        if (rejectedOrders != 0) {
            throw new IllegalStateException("[SNAPSHOT] R11: " + rejectedOrders + " order(s) refused by a book at"
                    + " restore (corrupt snapshot)");
        }
        long resting = 0;
        final Int2ObjectHashMap<MatchingEngine> engines = engine.getEngines();
        final Int2ObjectHashMap<MatchingEngine>.ValueIterator values = engines.values().iterator();
        while (values.hasNext()) {
            final MatchingEngine me = values.next();
            resting += me.getBidOrders().length / 4 + me.getAskOrders().length / 4;
        }
        if (resting != omsMapCount) {
            throw new IllegalStateException("[SNAPSHOT] R11: " + resting + " resting order(s) but " + omsMapCount
                    + " omsMap key(s): a resting leg without a key or a key without a leg (corrupt snapshot)");
        }
        final Long2LongHashMap.KeyIterator keys = engine.getOrderIdToOmsOrderId().keySet().iterator();
        while (keys.hasNext()) {
            final long orderId = keys.nextValue();
            boolean rests = false;
            final Int2ObjectHashMap<MatchingEngine>.ValueIterator it = engines.values().iterator();
            while (it.hasNext() && !rests) {
                final MatchingEngine me = it.next();
                rests = me.restingUserId(orderId, true) != -1L || me.restingUserId(orderId, false) != -1L;
            }
            if (!rests) {
                throw new IllegalStateException("[SNAPSHOT] R11: omsMap key " + orderId + " rests on no book"
                        + " (orphan key) (corrupt snapshot)");
            }
        }
    }

    /** Slice C: read the fixed 16-byte NUL-padded ASCII symbol written by {@link #putPaddedSymbol}. */
    private static String getPaddedSymbol(DirectBuffer src, int pos) {
        final byte[] raw = new byte[SYMBOL_LENGTH];
        src.getBytes(pos, raw);
        int len = 0;
        while (len < SYMBOL_LENGTH && raw[len] != 0) {
            len++;
        }
        return new String(raw, 0, len, java.nio.charset.StandardCharsets.US_ASCII);
    }
}

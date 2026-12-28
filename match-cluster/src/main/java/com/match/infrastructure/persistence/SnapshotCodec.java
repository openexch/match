// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.index.SteadyLongMap;
import com.match.application.orderbook.MatchingEngine;
import com.openexchange.cluster.LongWork;
import com.openexchange.cluster.SnapshotLayouts;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;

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
 *   [omsMapCount : int]           // v9; orderId -> omsOrderId correlation map
 *   repeat omsMapCount:           // written in ASCENDING orderId order for cross-replica determinism
 *     [orderId : long][omsOrderId : long]
 *   [engineConfigPresent : byte = 1]   // EngineConfig; the WHOLE block below is written ONLY when a
 *     [configVersion : long]           // config is recorded (after the genesis). Before the genesis
 *     [impl : byte]                    // the payload ends after the omsMap section (then the time
 *     [bookCapacity : int]             // trailer), and the image must be virgin.
 *     [maxMatchesPerOrder : int]       // impl byte: 0=array (the EngineImpl wire value).
 *     [maxOrdersPerLevel : int]        // markets in ASCENDING marketId order (the normalized form).
 *     [numConfigMarkets : int]
 *     repeat numConfigMarkets:
 *       [marketId : int][symbol : 16 bytes ASCII, NUL-padded]
 *       [minPrice : long][maxPrice : long][tickSize : long]
 *   [identity marker      : byte = 3]  // ALWAYS with the config block, immediately after it and
 *     [identityBlockVersion : int = 1]  // BEFORE the ledger block (the ledger read consumes to the
 *     [behaviorVersion      : int]      // blocks' end). uint32 values: low 32 bits written, read
 *     [commandLedgerCapacity: int]      // unsigned. 41 bytes.
 *     [maxWireVersion       : int]
 *     [genesisId            : long]
 *     [meEpoch              : long]
 *     [nextJournalSeq       : long]
 *   [ledger marker : byte = 4] ...     // DurableCommandLedgerV2, ALWAYS with the config block (empty too)
 * </pre>
 *
 * <p><b>Note for future tails:</b> every optional block starts with a distinct marker byte:
 * 1 config, 3 identity, 4 ledger v2 (2 was the retired ledger v1).</p>
 *
 * <p><b>Time trailer.</b> The payload ends, after the ledger block, with</p>
 * <pre>
 *   repeat numBookClocks:              // one per market engine, ASCENDING marketId
 *     [marketId : int][bookVersion : long][bookTime : long]
 *   [numBookClocks : int]
 *   [termPosition : long]              // log position of the last leadership term event ({@link Engine#termPosition()})
 *   [termLevel : int]                  // the member level of its leader ({@link Engine#termLevel()}); -1/-1 before any
 *   [clusterTimeUnit : byte]           // the unit of every time in the image: 1 ms, 2 us, 3 ns ({@link #unitCode})
 *   [logTime : long]                   // the engine's monotone log time ({@link Engine#logTime()})
 * </pre>
 * <p>read from the end backwards ({@link #timeTrailerLength}). A book clock is the market's book version and book
 * cluster time ({@link MatchingEngine#getBookVersion()}, {@link MatchingEngine#getBookTime()}), so a restored
 * member publishes a quiet market with the version and time a member that never restarted publishes. The unit byte
 * is the cluster time unit the writer had bound from its log; the service refuses an image whose unit differs from
 * the one it bound ({@link #clusterTimeUnit}), before anything is decoded, and the reader refuses an unknown code.
 * Aeron's snapshot marker carries the unit of Aeron's own snapshots; this byte makes our image say it too.
 * The term is in the image because a member restored in mid-term never sees that term's event again, and because a
 * reader that is handed an event the image already holds must not go back to it.</p>
 *
 * <p><b>One layout, envelope 6.</b> This build runs behaviour 2 only, so every image is envelope version 6: the
 * positional body (omsMap section included), then, once a config is recorded, the config block, the identity block
 * and the ledger v2 block (marker 4, also when empty), then the time trailer. Before the genesis the image is the
 * body and the trailer only, and it must be virgin (no market, no order, an empty omsMap, both id generators at 1,
 * no book clock); only the log time may have moved. The reader checks R1-R11 (R11: the omsMap
 * keys and the resting legs are in bijection). Envelopes 1 to 5 are retired and refused by their envelope version
 * before anything is decoded: envelope 3 was the behaviour-1 layout (ledger v1), envelopes 4 and 5 the same body as
 * envelope 6 with a time trailer without the term (and in 4 without the cluster time unit byte). An identity block naming behaviour 1 is refused
 * before anything is installed.</p>
 *
 * <pre>
 *   Durable envelope (always; a payload without it is refused):
 *   [DURABLE_MAGIC : long][envelope version : int = 6][payload length : int][CRC32C : int][payload]</pre>
 *
 * <p><b>Layouts.</b> The envelope version names the image's layout. {@link #LAYOUTS} is the set this build
 * carries; it refuses every other version by name. The layout it WRITES is the one the recorded behaviour version
 * maps to (before the genesis: the first behaviour of the table, which every build of the member generation has),
 * never a property of the jar, so members running different builds
 * at one log position write identical bytes. An image whose envelope version is not the one its own recorded
 * behaviour writes is refused.</p>
 *
 * <p><b>Parse, then install.</b> The reader decodes and checks the whole image before it touches the engine, which
 * must be fresh (virgin): the envelope, the blocks R1-R10, then the books filled into engines built from the
 * recorded config apart from the target (a market the config does not carry, an order a book refuses, the omsMap /
 * resting-leg bijection R11, the book clocks). Any refusal leaves the engine untouched; once the install starts
 * nothing refuses the image. The service's node-local check (supported behaviour, wire ceiling) runs after the
 * install: the image is valid, the jar cannot run it, so the node fails fast and never serves.</p>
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
    /** The impl byte of the config block: the wire value of {@code EngineImpl.ARRAY}, the one book there is. */
    private static final byte IMPL_ARRAY_BYTE = 0;
    /** The only identity block version. */
    static final int IDENTITY_BLOCK_VERSION = 1;
    /** Marker + version + 3 ints + 3 longs. */
    static final int IDENTITY_BLOCK_LENGTH = 1 + 4 + 4 + 4 + 4 + 8 + 8 + 8;
    /**
     * Retired envelope versions: 1 = behaviour 1 (ledger v1), 2 = behaviour >= 2 (ledger v2), both without the
     * log time; 3 = the envelope-1 body + log time (behaviour 1, retired with it); 4 = the envelope-2 body + a time
     * trailer without the cluster time unit byte (the layout before cluster time in microseconds); 5 = envelope 6
     * without the term in the time trailer.
     */
    static final int ENVELOPE_V1 = 1;
    static final int ENVELOPE_V2 = 2;
    static final int ENVELOPE_V3 = 3;
    static final int ENVELOPE_V4 = 4;
    static final int ENVELOPE_V5 = 5;
    /** The envelope version this build writes and reads: the envelope-2 body + the time trailer with the term. */
    static final int ENVELOPE_V6 = 6;
    /** The log time, the last field of an envelope-6 payload. */
    static final int LOG_TIME_LENGTH = 8;
    /** The cluster time unit byte, just before the log time. */
    static final int CLUSTER_TIME_UNIT_LENGTH = 1;
    /** The term, just before the cluster time unit: the position (8) and the leader's member level (4). */
    static final int TERM_LENGTH = 8 + 4;
    /** The fixed end of the time trailer: the book clock count, the term, the cluster time unit and the log time. */
    static final int TIME_TRAILER_FIXED_LENGTH = 4 + TERM_LENGTH + CLUSTER_TIME_UNIT_LENGTH + LOG_TIME_LENGTH;
    /** Unit byte values. 0 and every other value are not a unit (a corrupt image). */
    static final byte UNIT_MILLISECONDS = 1;
    static final byte UNIT_MICROSECONDS = 2;
    static final byte UNIT_NANOSECONDS = 3;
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

    /**
     * Image bytes of one resting order beside the ledger entry of its command: its book entry (4 longs) and its orderId
     * pair (2 longs). For sizing a heap; nothing is encoded with it.
     */
    public static final int IMAGE_BYTES_PER_RESTING_ORDER = 32 + 16;

    /** One image layout: its writer and its reader. The envelope version is its tag. */
    public interface Layout {
        /** Write the sealed image of {@code engine} at offset 0 of {@code dst}; returns its length. */
        int write(Engine engine, java.util.concurrent.TimeUnit clusterTimeUnit, MutableDirectBuffer dst);

        /** Decode a sealed image of this layout into {@code engine}. */
        Decoded read(DirectBuffer src, int offset, int length, Engine engine);
    }

    private static Layout envelope(final int version) {
        return new Layout() {
            @Override
            public int write(final Engine engine, final java.util.concurrent.TimeUnit clusterTimeUnit,
                             final MutableDirectBuffer dst) {
                return serializeEnvelope(engine, clusterTimeUnit, dst, version);
            }

            @Override
            public Decoded read(final DirectBuffer src, final int offset, final int length, final Engine engine) {
                return deserializeEnvelope(src, offset, length, engine, version);
            }
        };
    }

    /**
     * The layouts this build carries: envelope 6, written from behaviour 2 on (and before the genesis). Envelope 5
     * (the trailer without the term), envelope 4
     * (the trailer without the unit byte), envelope 3 (the behaviour-1 layout) and envelopes 1 and 2 (the bodies
     * without the log time) are retired at this clean genesis. A next layout joins as the current one with the
     * behaviour version that adopts it; envelope 6 then becomes the previous one.
     */
    public static final SnapshotLayouts<Layout> LAYOUTS = SnapshotLayouts.<Layout>of("matching snapshot")
            .current(ENVELOPE_V6, ENVELOPE_V6, 2L, envelope(ENVELOPE_V6))
            .retired(ENVELOPE_V5, ENVELOPE_V5)
            .retired(ENVELOPE_V4, ENVELOPE_V4)
            .retired(ENVELOPE_V3, ENVELOPE_V3)
            .retired(ENVELOPE_V2, ENVELOPE_V2)
            .retired(ENVELOPE_V1, ENVELOPE_V1)
            .build();

    private SnapshotCodec() {
    }

    /**
     * The layout an engine's image is written in: its recorded behaviour's. Before the genesis the one of the first
     * behaviour in the table, never the build's current one: a later build may have a newer current layout.
     */
    static SnapshotLayouts.Layout<Layout> layoutFor(final SnapshotLayouts<Layout> layouts, final Engine engine) {
        final com.match.application.engine.EngineConfigState config = engine.getEngineConfig();
        return layouts.writtenBy(config == null ? engine.behaviors().first().behavior() : config.behaviorVersion);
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
     * generators are applied in place by {@link #deserialize}.
     */
    public static final class Decoded {
        /** Order-id generator value (already applied to the engine by {@link #deserialize}). */
        public final long orderIdGenerator;
        /** Trade-id generator value (already applied to the engine by {@link #deserialize}; for logs). */
        public final long tradeIdGenerator;
        /** The cluster time unit the image records (the unit of its log time and book times). */
        public final java.util.concurrent.TimeUnit clusterTimeUnit;
        /** Orders a book could not restore. Always 0 for a returned image: such an order refuses the whole image
         *  (R11) before anything is installed. */
        public final int rejectedOrders;
        /** Bytes consumed from the payload (for diagnostics). */
        public final int bytesConsumed;
        /** Slice C: true when the snapshot carried an engineConfig block (already restored into
         *  the engine — {@code engine.getEngineConfig()}). False for legacy/config-less snapshots. */
        public final boolean engineConfigPresent;
        /** True when the image carried the identity block (always with a config); the
         *  identity is then already bound on {@code engine.meIdentity()}. */
        public final boolean identityPresent;

        Decoded(long orderIdGenerator, long tradeIdGenerator, java.util.concurrent.TimeUnit clusterTimeUnit,
                int rejectedOrders, int bytesConsumed, boolean engineConfigPresent, boolean identityPresent) {
            this.identityPresent = identityPresent;
            this.orderIdGenerator = orderIdGenerator;
            this.tradeIdGenerator = tradeIdGenerator;
            this.clusterTimeUnit = clusterTimeUnit;
            this.rejectedOrders = rejectedOrders;
            this.bytesConsumed = bytesConsumed;
            this.engineConfigPresent = engineConfigPresent;
        }
    }

    /**
     * Serialize engine state and the cluster time unit its times are in into {@code dst}.
     *
     * <p>The trade-id generator is engine-owned and read from
     * {@link Engine#getTradeIdGenerator()} (payload offset 8, layout unchanged); the earlier
     * form that took it as an argument is gone, so no second copy can be written.</p>
     *
     * @param engine             matching engine whose order books + id generators are written
     * @param clusterTimeUnit    the cluster time unit bound from the log (the unit of the log time and book times)
     * @param dst                destination buffer (an {@code ExpandableArrayBuffer} grows as needed)
     * @return number of bytes written — offer {@code dst, 0, length}
     */
    public static int serialize(Engine engine, java.util.concurrent.TimeUnit clusterTimeUnit, MutableDirectBuffer dst) {
        return serialize(LAYOUTS, engine, clusterTimeUnit, dst);
    }

    /**
     * {@link #serialize(Engine, java.util.concurrent.TimeUnit, MutableDirectBuffer)} against a given set of layouts: the layout written is
     * the one the engine's recorded behaviour version maps to (the first behaviour's before the genesis).
     */
    public static int serialize(SnapshotLayouts<Layout> layouts, Engine engine,
                                java.util.concurrent.TimeUnit clusterTimeUnit, MutableDirectBuffer dst) {
        return layoutFor(layouts, engine).codec().write(engine, clusterTimeUnit, dst);
    }

    private static int serializeEnvelope(Engine engine, java.util.concurrent.TimeUnit clusterTimeUnit,
                                         MutableDirectBuffer dst, int envelopeVersion) {
        final byte unitCode = unitCode(clusterTimeUnit);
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
        // This is safe only because the engines are installed from the recorded config, in its normalized
        // (marketId-ascending) order, by the genesis and by a restore alike (Engine.installEngines), and
        // nothing is ever removed: the table layout is therefore the same on a node that replayed from the
        // genesis and one that restored a snapshot. A listing keeps it so: its id is above every recorded one
        // (EngineConfigState.listingRefusal), so the put order is still the config's. Make markets lazily
        // created or removable and that stops holding: the bytes would depend on the history, and comparing two
        // nodes' snapshots would report divergence on books that agree. Sort by marketId here if that day comes.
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
            LongWork.serve();

            final long[] askOrders = matchingEngine.getAskOrders();
            dst.putInt(pos, askOrders.length / 4);
            pos += 4;
            for (long value : askOrders) {
                dst.putLong(pos, value);
                pos += 8;
            }
            LongWork.serve();
        }

        // v9: the orderId -> omsOrderId correlation map (maker omsOrderId lookup on a fill).
        // The order of the map's rows depends on the node's history, so the pairs are written in ASCENDING
        // orderId order, the same bytes on every replica. The snapshot is not a hot path, so the sort cost
        // is acceptable.
        final SteadyLongMap omsMap = engine.getOrderIdToOmsOrderId();
        final int omsMapCount = omsMap.size();
        final long[] sortedOrderIds = omsMap.sortedKeys();
        dst.putInt(pos, omsMapCount);
        pos += 4;
        for (int i = 0; i < omsMapCount; i++) {
            LongWork.step();
            final long orderId = sortedOrderIds[i];
            dst.putLong(pos, orderId);
            pos += 8;
            dst.putLong(pos, omsMap.get(orderId));
            pos += 8;
        }

        // Slice C: the engineConfig block — appended ONLY when a config is recorded. Before the
        // genesis NOTHING is written here (the image is the virgin body and the trailer).
        // Markets are already normalized (marketId-ascending) in EngineConfigState, so these
        // bytes are deterministic across replicas and across serialize passes.
        if (envelopeVersion != ENVELOPE_V6) {
            throw new IllegalStateException("[SNAPSHOT] this build writes envelope 6 only, not " + envelopeVersion);
        }
        final com.match.application.engine.EngineConfigState config = engine.getEngineConfig();
        if (config != null) {
            dst.putByte(pos, (byte) 1);
            pos += 1;
            dst.putLong(pos, config.configVersion);
            pos += 8;
            dst.putByte(pos, IMPL_ARRAY_BYTE);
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

        // The identity block, always with the config block.
        if (config != null) {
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

        if (config != null) {
            // The ledger v2 block, always with the config (empty too).
            final com.match.application.engine.DurableCommandLedgerV2 ledger = engine.ledgerV2();
            if (ledger == null) {
                throw new IllegalStateException("[SNAPSHOT] behaviour " + config.behaviorVersion
                        + " engine without a ledger v2: refusing to write a snapshot");
            }
            LongWork.serve();
            pos = ledger.write(dst, pos);
            LongWork.serve();
        } else if (!engine.isVirgin()) {
            // Before the genesis nothing moves but the log time.
            throw new IllegalStateException("[SNAPSHOT] an engine without a recorded config holds state: refusing to"
                    + " write a snapshot");
        }
        // The time trailer ends the payload: the book clocks, their count, the unit, the log time.
        pos = writeBookClocks(engine, dst, pos);
        dst.putLong(pos, engine.termPosition());
        dst.putInt(pos + 8, engine.termLevel());
        pos += TERM_LENGTH;
        dst.putByte(pos, unitCode);
        pos += CLUSTER_TIME_UNIT_LENGTH;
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
     * books and its order-id and trade-id generators in place. The image's cluster time unit is returned in
     * {@link Decoded}; the service checks it against the unit it bound before calling this
     * ({@link #clusterTimeUnit}).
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
        final SnapshotLayouts.Layout<Layout> carried = layouts.readerFor(envelopeVersion);
        final Decoded decoded = carried.codec().read(src, offset, length, engine);
        // the behaviour version the image itself recorded decides which layout it had to be written in
        if (carried != layoutFor(layouts, engine)) {
            throw new IllegalStateException("matching snapshot layout v" + carried.version() + " does not belong to "
                    + (engine.getEngineConfig() == null ? "an image before the genesis, which is written in v"
                    + layoutFor(layouts, engine).version() : "behaviour " + engine.getEngineConfig().behaviorVersion
                    + ", which writes v" + layoutFor(layouts, engine).version()));
        }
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
        final int envelopeVersion = src.getInt(offset + ENVELOPE_VERSION_OFFSET);
        if (envelopeVersion != expectedEnvelopeVersion || envelopeVersion != ENVELOPE_V6
                || src.getInt(offset + ENVELOPE_LENGTH_OFFSET) != length - ENVELOPE_HEADER_LENGTH)
            throw new IllegalStateException("Unsupported/truncated durable snapshot");
        {
            byte[] payload = new byte[length-20]; src.getBytes(offset+20,payload);
            var crc = new java.util.zip.CRC32C(); crc.update(payload,0,payload.length);
            if ((int)crc.getValue()!=src.getInt(offset+ENVELOPE_CRC_OFFSET)) throw new IllegalStateException("Corrupt durable snapshot");
        }
        offset += ENVELOPE_HEADER_LENGTH;
        length -= ENVELOPE_HEADER_LENGTH;
        // The engine is restored only into a fresh one: nothing it holds can survive or mix with the image.
        if (!engine.isVirgin()) {
            throw new IllegalStateException("[SNAPSHOT] restore needs a fresh engine (no config, no engines, no ledger,"
                    + " unbound identity, initial id generators, empty omsMap)");
        }
        if (length < TIME_TRAILER_FIXED_LENGTH) {
            throw new IllegalStateException("[SNAPSHOT] envelope " + expectedEnvelopeVersion + " payload of " + length
                    + " bytes has no time trailer (corrupt snapshot)");
        }

        // ---- parse (the engine is not touched) ----
        // The time trailer, read from the end; every block before it ends at `end`.
        final long logTime = src.getLong(offset + length - LOG_TIME_LENGTH);
        final java.util.concurrent.TimeUnit clusterTimeUnit =
                unitOf(src.getByte(offset + length - LOG_TIME_LENGTH - CLUSTER_TIME_UNIT_LENGTH));
        final int bookClockCount = src.getInt(offset + length - TIME_TRAILER_FIXED_LENGTH);
        if (bookClockCount < 0
                || (long) bookClockCount * BOOK_CLOCK_LENGTH > length - TIME_TRAILER_FIXED_LENGTH) {
            throw new IllegalStateException("[SNAPSHOT] book clock count " + bookClockCount + " out of range"
                    + " (corrupt snapshot)");
        }
        final int termAt = offset + length - TIME_TRAILER_FIXED_LENGTH + 4;
        final long termPosition = src.getLong(termAt);
        final int termLevel = src.getInt(termAt + 8);
        if (termPosition < 0 ? termPosition != -1L || termLevel != -1
                : termLevel < 0 || termLevel > com.openexchange.cluster.MemberCompat.MAX_LEVEL) {
            throw new IllegalStateException("[SNAPSHOT] leadership term out of range: position " + termPosition
                    + " leader level " + termLevel + " (corrupt snapshot)");
        }
        int pos = offset;
        final int end = offset + length - TIME_TRAILER_FIXED_LENGTH - bookClockCount * BOOK_CLOCK_LENGTH;

        final long orderIdGen = src.getLong(pos);
        pos += 8;
        final long tradeIdGen = src.getLong(pos);
        pos += 8;
        final int numMarkets = src.getInt(pos);
        pos += 4;

        // Each market's book arrays, restored once the config has built the engines (the config block sits
        // AFTER the market books in the byte layout).
        final int[] bookMarketIds = new int[Math.max(0, numMarkets)];
        final long[][] bookBids = new long[bookMarketIds.length][];
        final long[][] bookAsks = new long[bookMarketIds.length][];
        for (int m = 0; m < numMarkets; m++) {
            bookMarketIds[m] = src.getInt(pos);
            pos += 4;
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
            LongWork.serve();
            bookBids[m] = bidOrders;
            bookAsks[m] = askOrders;
        }

        // v9: the orderId -> omsOrderId map, written ascending by serialize(). R11: the section is mandatory, its
        // keys strictly ascending and its values >= 1; the bijection with the resting legs is checked once the books
        // are restored.
        if (end - pos < 4) {
            throw new IllegalStateException("[SNAPSHOT] R11: envelope 6 without the omsMap section (corrupt snapshot)");
        }
        final int omsMapCount = src.getInt(pos);
        pos += 4;
        if (omsMapCount < 0 || (long) omsMapCount * 16 > end - pos) {
            throw new IllegalStateException("[SNAPSHOT] R11: omsMap count " + omsMapCount + " out of range (corrupt snapshot)");
        }
        final long[] omsKeys = new long[omsMapCount];
        final long[] omsValues = new long[omsMapCount];
        for (int i = 0; i < omsMapCount; i++) {
            LongWork.step();
            final long orderId = src.getLong(pos);
            pos += 8;
            final long omsOrderId = src.getLong(pos);
            pos += 8;
            if (i > 0 && orderId <= omsKeys[i - 1]) {
                throw new IllegalStateException("[SNAPSHOT] R11: omsMap keys not strictly ascending at "
                        + i + " (orderId " + orderId + ") (corrupt snapshot)");
            }
            if (omsOrderId < 1) {
                throw new IllegalStateException("[SNAPSHOT] R11: omsMap value " + omsOrderId + " for orderId "
                        + orderId + " (corrupt snapshot)");
            }
            omsKeys[i] = orderId;
            omsValues[i] = omsOrderId;
        }

        if (pos == end) {
            // No config block: an image taken before the genesis. It must be virgin; anything it would restore
            // besides the log time would be state with no config to own it.
            if (orderIdGen != 1L || tradeIdGen != 1L || numMarkets != 0 || omsMapCount != 0 || bookClockCount != 0) {
                throw new IllegalStateException("[SNAPSHOT] refused: an image without an engineConfig block must be"
                        + " virgin, this one holds orderIdGenerator=" + orderIdGen + " tradeIdGenerator=" + tradeIdGen
                        + " markets=" + numMarkets + " omsMap=" + omsMapCount + " bookClocks=" + bookClockCount
                        + " (a clean genesis is required)");
            }
            engine.restoreLogTime(logTime);
            engine.restoreTerm(termPosition, termLevel);
            return new Decoded(orderIdGen, tradeIdGen, clusterTimeUnit, 0,
                    offset + length - originalOffset, false, false);
        }
        if (src.getByte(pos) != 1) {
            throw new IllegalStateException("[SNAPSHOT] envelope 6: byte " + src.getByte(pos) + " where the"
                    + " engineConfig block (marker 1) or the end of the blocks must be (corrupt snapshot)");
        }
        pos += 1;
        final long configVersion = src.getLong(pos);
        pos += 8;
        final byte implByte = src.getByte(pos);
        if (implByte != IMPL_ARRAY_BYTE) {
            throw new IllegalStateException("[SNAPSHOT] refused: the image records engine impl " + implByte
                    + "; this build has the array book (0) only (nothing was installed)");
        }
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
        // The identity block directly follows the config block, always.
        if (!(pos + 1 <= end && src.getByte(pos) == IDENTITY_MARKER)) {
            throw new IllegalStateException("[SNAPSHOT] envelope 6 without the identity block (marker 3)"
                    + " after the config block (corrupt snapshot)");
        }
        if (end - pos < IDENTITY_BLOCK_LENGTH) {
            throw new IllegalStateException("[SNAPSHOT] truncated identity block: "
                    + (end - pos) + " of " + IDENTITY_BLOCK_LENGTH + " bytes");
        }
        pos += 1;
        final int blockVersion = src.getInt(pos);
        pos += 4;
        final long behaviorVersion = src.getInt(pos) & 0xFFFFFFFFL;
        pos += 4;
        final long commandLedgerCapacity = src.getInt(pos) & 0xFFFFFFFFL;
        pos += 4;
        final long maxWireVersion = src.getInt(pos) & 0xFFFFFFFFL;
        pos += 4;
        final long genesisId = src.getLong(pos);
        pos += 8;
        final long meEpoch = src.getLong(pos);
        pos += 8;
        final long nextJournalSeq = src.getLong(pos);
        pos += 8;
        if (blockVersion != IDENTITY_BLOCK_VERSION) {
            throw new IllegalStateException("[SNAPSHOT] unsupported identity block version "
                    + blockVersion);
        }
        if (behaviorVersion < com.match.application.engine.EngineConfigState.MIN_BEHAVIOR_VERSION) {
            throw new IllegalStateException("[SNAPSHOT] refused: the image records behaviorVersion "
                    + behaviorVersion + "; behaviour 1 is retired and this build restores behaviour "
                    + com.match.application.engine.EngineConfigState.MIN_BEHAVIOR_VERSION
                    + " or later only (nothing was installed)");
        }
        if (meEpoch != genesisId) {
            throw new IllegalStateException("[SNAPSHOT] identity block meEpoch " + meEpoch
                    + " != genesisId " + genesisId + " (corrupt snapshot)");
        }
        if (nextJournalSeq < 2) {
            throw new IllegalStateException("[SNAPSHOT] identity block nextJournalSeq "
                    + nextJournalSeq + " < 2 (corrupt snapshot)");
        }

        final com.match.application.engine.EngineConfigState config =
                com.match.application.engine.EngineConfigState.of(configVersion,
                        com.match.application.engine.EngineConfigState.IMPL_ARRAY,
                        bookCapacity, maxMatchesPerOrder, maxOrdersPerLevel, defs,
                        behaviorVersion, commandLedgerCapacity, genesisId, maxWireVersion);
        // A recorded config was validated at accept time, so an invalid one here means snapshot corruption: fail
        // the boot loudly rather than build or record a half-wrong engine. A structurally valid but unsupported
        // value (a behaviour or ceiling above the jar's) is restored; the node-local check then halts the node.
        final String invalid = config.invalidReason();
        if (invalid != null) {
            throw new IllegalStateException(
                    "[SNAPSHOT] engineConfig block is invalid (corrupt snapshot?): " + invalid);
        }
        // R1-R10: the ledger v2 block ends the blocks.
        final com.match.application.engine.DurableCommandLedgerV2 ledger =
                com.match.application.engine.DurableCommandLedgerV2.read(src, pos, end, commandLedgerCapacity);

        // The books, built and filled apart from the engine: a market the config does not carry, an order a book
        // refuses (R11), a broken leg bijection (R11) or a wrong book clock refuses the image here, before the
        // engine is touched.
        final Int2ObjectHashMap<MatchingEngine> books = Engine.buildEngines(config);
        for (int m = 0; m < numMarkets; m++) {
            final MatchingEngine me = books.get(bookMarketIds[m]);
            if (me == null) {
                throw new IllegalStateException("[SNAPSHOT] market " + bookMarketIds[m] + " has "
                        + (bookBids[m].length / 4 + bookAsks[m].length / 4) + " order(s) in the snapshot but is not"
                        + " in the recorded engineConfig (corrupt snapshot)");
            }
            LongWork.serve();
            final int refused = me.restoreFromSnapshot(bookBids[m], bookAsks[m]);
            if (refused != 0) {
                throw new IllegalStateException("[SNAPSHOT] R11: " + refused + " order(s) refused by the book of"
                        + " market " + bookMarketIds[m] + " at restore (corrupt snapshot)");
            }
        }
        checkLegBijection(books, omsKeys);
        restoreBookClocks(src, end, bookClockCount, books);

        // ---- install (the image parsed and checked whole; nothing below refuses it) ----
        engine.setOrderIdGenerator(orderIdGen);
        engine.setTradeIdGenerator(tradeIdGen);
        final com.match.application.engine.LegIndex legIndex = engine.legIndex();
        for (int i = 0; i < omsMapCount; i++) {
            LongWork.step();
            legIndex.restore(omsKeys[i], omsValues[i]);
        }
        // The engines in the recorded config's normalized market order, as the original creation did.
        engine.installEngines(config, books);
        // Only now bind the identity, through the engine, then install the ledger.
        engine.restoreIdentity(meEpoch, nextJournalSeq, behaviorVersion);
        engine.restoreLedgerV2(ledger);
        engine.restoreLogTime(logTime);
        engine.restoreTerm(termPosition, termLevel);
        return new Decoded(orderIdGen, tradeIdGen, clusterTimeUnit,
                0, offset + length - originalOffset, true, true);
    }

    /** The unit byte of {@code unit}; a unit with no byte (seconds and longer) is refused. */
    static byte unitCode(final java.util.concurrent.TimeUnit unit) {
        switch (unit) {
            case MILLISECONDS:
                return UNIT_MILLISECONDS;
            case MICROSECONDS:
                return UNIT_MICROSECONDS;
            case NANOSECONDS:
                return UNIT_NANOSECONDS;
            default:
                throw new IllegalArgumentException("[SNAPSHOT] " + unit + " is not a cluster time unit");
        }
    }

    /** The unit of a unit byte; any other value is a corrupt image. */
    static java.util.concurrent.TimeUnit unitOf(final byte code) {
        switch (code) {
            case UNIT_MILLISECONDS:
                return java.util.concurrent.TimeUnit.MILLISECONDS;
            case UNIT_MICROSECONDS:
                return java.util.concurrent.TimeUnit.MICROSECONDS;
            case UNIT_NANOSECONDS:
                return java.util.concurrent.TimeUnit.NANOSECONDS;
            default:
                throw new IllegalStateException("[SNAPSHOT] cluster time unit byte " + code
                        + " is not a unit (corrupt snapshot)");
        }
    }

    /**
     * The cluster time unit a sealed image records, read before anything is decoded so the service can refuse an
     * image of another unit by name. The envelope is verified first with the refusals {@link #deserialize} gives
     * (the magic, then the layout tag through {@link #LAYOUTS}, then the payload length and CRC32C), so a foreign,
     * retired or corrupt image is reported as such, not as a unit.
     */
    public static java.util.concurrent.TimeUnit clusterTimeUnit(final DirectBuffer src, final int offset,
                                                              final int length) {
        if (offset < 0 || length < ENVELOPE_HEADER_LENGTH || offset > src.capacity()
                || length > src.capacity() - offset) {
            throw new IllegalStateException("Invalid snapshot frame");
        }
        if (src.getLong(offset) != DURABLE_MAGIC) {
            throw new IllegalStateException("snapshot envelope magic missing (length=" + length
                    + "): refusing a bare or foreign snapshot image");
        }
        LAYOUTS.readerFor(src.getInt(offset + ENVELOPE_VERSION_OFFSET)); // a retired or unknown tag, by name
        if (src.getInt(offset + ENVELOPE_LENGTH_OFFSET) != length - ENVELOPE_HEADER_LENGTH
                || length < ENVELOPE_HEADER_LENGTH + TIME_TRAILER_FIXED_LENGTH) {
            throw new IllegalStateException("Unsupported/truncated durable snapshot");
        }
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        for (int i = ENVELOPE_HEADER_LENGTH; i < length; i++) {
            crc.update(src.getByte(offset + i));
        }
        if ((int) crc.getValue() != src.getInt(offset + ENVELOPE_CRC_OFFSET)) {
            throw new IllegalStateException("Corrupt durable snapshot");
        }
        return unitOf(src.getByte(offset + length - LOG_TIME_LENGTH - CLUSTER_TIME_UNIT_LENGTH));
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
     * Set the book clocks on the books built from the config (not yet installed). Strictly ascending marketIds;
     * the clocks name exactly the config-built engines, anything else is a corrupt image.
     */
    private static void restoreBookClocks(final DirectBuffer src, int pos, final int count,
                                          final Int2ObjectHashMap<MatchingEngine> books) {
        if (count != books.size()) {
            throw new IllegalStateException("[SNAPSHOT] " + count + " book clock(s) for "
                    + books.size() + " market engine(s) (corrupt snapshot)");
        }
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
            final MatchingEngine me = books.get(marketId);
            if (me == null) {
                throw new IllegalStateException("[SNAPSHOT] book clock for market " + marketId
                        + " without a market engine (corrupt snapshot)");
            }
            me.setBookVersion(bookVersion);
            me.setBookTime(bookTime);
        }
    }

    /**
     * The length of the time trailer at the end of a sealed image of {@code imageLength} bytes: the book clocks,
     * their count, the term, the unit byte and the log time. The blocks before it end at {@code imageLength - timeTrailerLength}.
     */
    static int timeTrailerLength(final DirectBuffer image, final int imageLength) {
        return TIME_TRAILER_FIXED_LENGTH + image.getInt(imageLength - TIME_TRAILER_FIXED_LENGTH) * BOOK_CLOCK_LENGTH;
    }

    /** {@link #timeTrailerLength(DirectBuffer, int)} of a whole image. */
    static int timeTrailerLength(final byte[] image) {
        return timeTrailerLength(new org.agrona.concurrent.UnsafeBuffer(image), image.length);
    }

    /**
     * R11 (both directions of the omsMap / resting-leg bijection) over the restored books, before anything is
     * installed: the number of resting orders over all books equals the omsMap count, and every key rests on some
     * book, so keys and resting legs are in bijection (the keys are already strictly ascending).
     */
    private static void checkLegBijection(final Int2ObjectHashMap<MatchingEngine> engines, final long[] omsKeys) {
        final int omsMapCount = omsKeys.length;
        long resting = 0;
        final Int2ObjectHashMap<MatchingEngine>.ValueIterator values = engines.values().iterator();
        while (values.hasNext()) {
            final MatchingEngine me = values.next();
            resting += me.getBidOrders().length / 4 + me.getAskOrders().length / 4;
        }
        if (resting != omsMapCount) {
            throw new IllegalStateException("[SNAPSHOT] R11: " + resting + " resting order(s) but " + omsMapCount
                    + " omsMap key(s): a resting leg without a key or a key without a leg (corrupt snapshot)");
        }
        for (final long orderId : omsKeys) {
            LongWork.step();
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

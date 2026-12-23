// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.OrderRejectReason;
import com.match.infrastructure.generated.EngineConfigEncoder;
import com.match.infrastructure.generated.EngineImpl;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.MARKET;
import static com.match.application.engine.BehaviourTwoHarness.record3;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Prices far below the band and quantities near the largest long, through the member's apply path. A log with them
 * gives the same journal, snapshot and published top on every replay and across a snapshot restore at every entry.
 */
public class BoundedInputsDeterminismTest {

    private static final long TICK = 10_000L;
    private static final long MIN = 5_000_000L; // 0.05
    private static final long BIG = Long.MAX_VALUE - 10;
    private static final int BID = 0, ASK = 1;

    private static byte[] config(final boolean array) {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[1024]);
        final EngineConfigEncoder e = new EngineConfigEncoder();
        e.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder()).configVersion(1)
                .impl(array ? EngineImpl.ARRAY : EngineImpl.DIRECT).bookCapacity(array ? 256 : 0).maxMatchesPerOrder(100)
                .maxOrdersPerLevel(array ? 0 : 64).behaviorVersion(2).commandLedgerCapacity(64).genesisId(G).maxWireVersion(14);
        e.marketsCount(1).next().marketId(MARKET).symbol("LOW-USD").minPrice(MIN).maxPrice(MIN + 100 * TICK).tickSize(TICK);
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + e.encodedLength());
    }

    private static byte[] limit(final long h, final int side, final long price, final long quantity) {
        return durableRaw(h, CREATE, CREATE, 100 + h, h, 0L, side, price, quantity, 0L, LIMIT, 0, 0L);
    }

    /** The lowest price that is a whole number of ticks from MIN when the distance is computed in 64 bits. */
    private static long farBelow() {
        long price = Long.MIN_VALUE;
        while ((price - MIN) % TICK != 0) {
            price++;
        }
        return price;
    }

    private static List<byte[]> log(final boolean array) {
        final List<byte[]> f = new ArrayList<>();
        f.add(config(array));
        f.add(limit(1, BID, MIN, BIG));                       // order 1
        f.add(limit(2, ASK, farBelow(), 10_000_000L));        // order 2: refused, it must not reach the bid
        f.add(limit(3, ASK, Long.MIN_VALUE, 1_000_000_000L)); // order 3: refused
        f.add(limit(4, BID, MIN, BIG));                       // order 4: the level is above the largest long
        f.add(limit(5, BID, MIN + TICK, 1_000_000_000L));     // order 5
        f.add(durableRaw(5, 6, UPDATE, 105, 5, 5, BID, farBelow(), 10_000_000L, 0L, LIMIT, 0, 1_000_000_000L)); // refused
        f.add(limit(6, ASK, MIN, 3_000_000_000L));            // fills order 5 and part of order 1
        f.add(cancel(4, 1, 104, 4));                          // the level fits again
        return f;
    }

    private static long[] top(final Replica r) {
        final MatchingEngine me = r.h.engine.getEngine(MARKET);
        if (me == null) {
            return new long[0];
        }
        me.publishTopOfBook();
        me.collectTopLevels(5);
        return Arrays.copyOf(me.getTopBidQuantities(), me.getTopBidCount());
    }

    @Test
    public void anOrderFarBelowTheBandIsRefusedAndTheTopNeverWraps() {
        for (final boolean array : new boolean[] {true, false}) {
            try (Replica r = new Replica()) {
                final List<Entry> log = positioned(log(array));
                final List<byte[]> frames = new ArrayList<>();
                final List<long[]> tops = new ArrayList<>();
                for (final Entry e : log) {
                    frames.addAll(r.apply(e));
                    tops.add(top(r));
                }
                final List<String> refused = new ArrayList<>();
                for (final byte[] f : BehaviourTwoHarness.ofTemplate(frames, 3)) {
                    if (record3(f).status() == 4) {
                        refused.add(record3(f).commandIdHigh() + ":" + record3(f).reason());
                    }
                }
                final int out = OrderRejectReason.PRICE_OUT_OF_RANGE;
                assertEquals("array " + array, List.of("2:" + out, "3:" + out, "5:" + out), refused);
                assertArrayEquals(new long[] {BIG}, tops.get(3));
                assertArrayEquals(new long[] {Long.MAX_VALUE}, tops.get(4));
                assertArrayEquals(new long[] {1_000_000_000L, Long.MAX_VALUE}, tops.get(6));
                assertArrayEquals(new long[] {BIG - 2_000_000_000L}, tops.get(8));
                assertEquals(0, r.demuxer.applyErrorCount());
            }
        }
    }

    @Test
    public void aReplayAndARestoreAtEveryEntryGiveTheSameJournalSnapshotAndTop() {
        for (final boolean array : new boolean[] {true, false}) {
            final List<Entry> log = positioned(log(array));
            final List<byte[]> whole;
            final byte[] image;
            final long[] top;
            try (Replica a = new Replica()) {
                whole = a.apply(log, 0, log.size());
                image = a.snapshot();
                top = top(a);
            }
            assertTrue("the log journals", whole.size() > log.size());
            try (Replica again = new Replica()) {
                assertFramesEqual("replay", whole, again.apply(log, 0, log.size()));
                assertArrayEquals("replay", image, again.snapshot());
            }
            for (int cut = 1; cut < log.size(); cut++) {
                final List<byte[]> spliced = new ArrayList<>();
                final byte[] at;
                final long[] topAt;
                try (Replica a = new Replica()) {
                    spliced.addAll(a.apply(log, 0, cut));
                    at = a.snapshot();
                    topAt = top(a);
                }
                try (Replica b = Replica.restoredFrom(at)) {
                    assertArrayEquals("array " + array + " cut " + cut + ": the restored top", topAt, top(b));
                    spliced.addAll(b.apply(log, cut, log.size()));
                    assertArrayEquals("array " + array + " cut " + cut, image, b.snapshot());
                    assertArrayEquals("array " + array + " cut " + cut, top, top(b));
                }
                assertFramesEqual("array " + array + " cut " + cut, whole, spliced);
            }
        }
    }
}

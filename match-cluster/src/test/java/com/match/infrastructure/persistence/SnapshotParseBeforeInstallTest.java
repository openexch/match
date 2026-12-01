// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static org.junit.Assert.*;

/**
 * The snapshot reader parses and checks the whole image before it touches the engine: a refused image installs
 * nothing, so the target is still virgin afterwards. And a restore needs a fresh engine: an engine that already
 * moved is refused before anything is read into it.
 */
public class SnapshotParseBeforeInstallTest {

    private static final int MARKET_A = 1, MARKET_B = 2;
    private static final int CLOCK = 20; // [marketId int][bookVersion long][bookTime long]
    private static final int PAIR = 16;

    /** A two-market behaviour-2 image: a bid resting on A (orderId 1, oms 11), an ask on B (orderId 2, oms 12). */
    private static byte[] reference() {
        try (Run r = freshWith(engineConfigWith(1, 2, G, 13, 50, false, 4096, 100, 0, MARKET_A, MARKET_B))) {
            assertEquals(1L, appliedOrderId(r.send(createOn(MARKET_A, 11, 0, 100, 0, 59_000, 1))));
            assertEquals(2L, appliedOrderId(r.send(createOn(MARKET_B, 12, 0, 101, 1, 61_000, 1))));
            return r.r.snapshot();
        }
    }

    /** The state a virgin engine holds; a refused restore must leave exactly this. */
    private static String state(final Engine e) {
        return "virgin=" + e.isVirgin() + " config=" + e.getEngineConfig() + " engines=" + e.getEngines().size()
                + " omsMap=" + e.legIndex().size() + " identity=" + e.meIdentity() + " ledger=" + e.ledgerV2()
                + " orderIdGen=" + e.getOrderIdGenerator() + " tradeIdGen=" + e.getTradeIdGenerator()
                + " logTime=" + e.logTime();
    }

    private static void deserialize(final byte[] image, final Engine target) {
        SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, target);
    }

    /** Envelope length and CRC32C recomputed over a whole image edited in place. */
    private static byte[] reseal(final byte[] image) {
        final UnsafeBuffer b = new UnsafeBuffer(image);
        b.putInt(12, image.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(image, SnapshotCodec.ENVELOPE_HEADER_LENGTH, image.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        b.putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());
        return image;
    }

    /** Offset of the first book clock in a whole image (two markets: two clocks, the count, the unit, the log time). */
    private static int firstClock(final byte[] image) {
        final int at = image.length - SnapshotCodec.timeTrailerLength(image);
        assertEquals("two book clocks", 2, new UnsafeBuffer(image).getInt(image.length - SnapshotCodec.TIME_TRAILER_FIXED_LENGTH));
        return at;
    }

    /** Offset of the first market section's first order price (its bid, else its ask) in a payload. */
    private static int firstOrderPrice(final byte[] payload) {
        final UnsafeBuffer b = new UnsafeBuffer(payload);
        final int bids = b.getInt(24);
        if (bids >= 1) {
            return 28 + 16; // orderId, userId, price
        }
        assertTrue("an order on the first market", b.getInt(28) >= 1);
        return 32 + 16;
    }

    @Test
    public void eachRefusedImageInstallsNothing() {
        final byte[] good = reference();
        final byte[] p = SnapshotLedgerV2Test.payload(good);
        final UnsafeBuffer pb = new UnsafeBuffer(p);
        assertEquals("two markets", 2, pb.getInt(16));
        final int oms = SnapshotLedgerV2Test.omsMapOffset(p);
        assertEquals("two omsMap pairs", 2, pb.getInt(oms));

        final Map<String, String> expected = new LinkedHashMap<>();
        final Map<String, byte[]> cases = new LinkedHashMap<>();
        final java.util.function.BiConsumer<String, UnaryOperator<byte[]>> payloadCase = (name, f) ->
                cases.put(name, SnapshotLedgerV2Test.envelope(good, f.apply(p.clone()), SnapshotCodec.ENVELOPE_V5));
        final java.util.function.BiConsumer<String, UnaryOperator<byte[]>> imageCase = (name, f) ->
                cases.put(name, reseal(f.apply(good.clone())));

        expected.put("a book market the config does not carry", "not in the recorded engineConfig");
        payloadCase.accept("a book market the config does not carry", x -> {
            new UnsafeBuffer(x).putInt(20, 999);
            return x;
        });
        expected.put("an order the book refuses", "R11: 1 order(s) refused by the book");
        payloadCase.accept("an order the book refuses", x -> {
            new UnsafeBuffer(x).putLong(firstOrderPrice(x), 1);
            return x;
        });
        expected.put("an orphan omsMap key", "orphan key");
        payloadCase.accept("an orphan omsMap key", x -> {
            final UnsafeBuffer b = new UnsafeBuffer(x);
            b.putLong(oms + 4 + PAIR, b.getLong(oms + 4 + PAIR) + 1_000);
            return x;
        });
        expected.put("a resting leg without an omsMap key", "R11: 2 resting order(s) but 1 omsMap key(s)");
        payloadCase.accept("a resting leg without an omsMap key", x -> {
            new UnsafeBuffer(x).putInt(oms, 1);
            final byte[] y = new byte[x.length - PAIR];
            System.arraycopy(x, 0, y, 0, oms + 4 + PAIR);
            System.arraycopy(x, oms + 4 + 2 * PAIR, y, oms + 4 + PAIR, x.length - (oms + 4 + 2 * PAIR));
            return y;
        });
        expected.put("book clocks not ascending", "book clocks not strictly ascending");
        imageCase.accept("book clocks not ascending", x -> {
            final int c = firstClock(x);
            final byte[] first = Arrays.copyOfRange(x, c, c + CLOCK);
            System.arraycopy(x, c + CLOCK, x, c, CLOCK);
            System.arraycopy(first, 0, x, c + CLOCK, CLOCK);
            return x;
        });
        expected.put("a book clock for a market without an engine", "book clock for market 999 without a market engine");
        imageCase.accept("a book clock for a market without an engine", x -> {
            new UnsafeBuffer(x).putInt(firstClock(x) + CLOCK, 999);
            return x;
        });
        expected.put("one book clock for two markets", "1 book clock(s) for 2 market engine(s)");
        imageCase.accept("one book clock for two markets", x -> {
            final int c = firstClock(x);
            final byte[] y = new byte[x.length - CLOCK];
            System.arraycopy(x, 0, y, 0, c);
            System.arraycopy(x, c + CLOCK, y, c, x.length - (c + CLOCK));
            new UnsafeBuffer(y).putInt(y.length - SnapshotCodec.TIME_TRAILER_FIXED_LENGTH, 1);
            return y;
        });

        // Control: the reference image restores, and installs what it carries.
        final Engine control = Engine.deferredUntilConfig();
        deserialize(good, control);
        assertTrue(control.configured());
        assertEquals(2, control.legIndex().size());

        final List<String> failures = new ArrayList<>();
        for (Map.Entry<String, byte[]> c : cases.entrySet()) {
            final Engine target = Engine.deferredUntilConfig();
            final String before = state(target);
            try {
                deserialize(c.getValue(), target);
                failures.add(c.getKey() + ": accepted");
                continue;
            } catch (IllegalStateException refused) {
                if (refused.getMessage() == null || !refused.getMessage().contains(expected.get(c.getKey()))) {
                    failures.add(c.getKey() + ": refused for another reason: " + refused.getMessage());
                }
            }
            if (!before.equals(state(target))) {
                failures.add(c.getKey() + ": installed state before refusing: " + state(target));
            }
        }
        assertEquals("every refusal leaves the engine as it was (virgin)", List.of(), failures);
        assertEquals("all cases ran", 7, cases.size());
    }

    /**
     * The guard "restore needs a fresh engine": an engine whose id generators already moved takes neither a
     * config-less (pre-genesis) image nor a config-bearing one, and keeps what it held.
     */
    @Test
    public void aRestoreIntoAnEngineThatMovedIsRefused() {
        final byte[] configBearing = reference();
        final byte[] configLess;
        try (Replica beforeGenesis = new Replica()) {
            beforeGenesis.apply(new Entry(durableCreate(0, 100, 9001, 0, 59_000, 1), 64L, 1_000L)); // refused, log time moves
            configLess = beforeGenesis.snapshot();
        }
        assertTrue("the config-less image restores into a fresh engine", restores(configLess));
        assertTrue("the config-bearing image restores into a fresh engine", restores(configBearing));

        for (byte[] image : new byte[][]{configLess, configBearing}) {
            for (boolean tradeId : new boolean[]{false, true}) {
                final Engine moved = Engine.deferredUntilConfig();
                if (tradeId) {
                    moved.setTradeIdGenerator(7);
                } else {
                    moved.setOrderIdGenerator(7);
                }
                assertFalse("not virgin", moved.isVirgin());
                final String before = state(moved);
                final IllegalStateException refused = assertThrows(IllegalStateException.class,
                        () -> deserialize(image, moved));
                assertTrue(refused.getMessage(), refused.getMessage().contains("restore needs a fresh engine"));
                assertEquals("nothing read into it", before, state(moved));
            }
        }
    }

    private static boolean restores(final byte[] image) {
        final Engine fresh = Engine.deferredUntilConfig();
        deserialize(image, fresh);
        return true;
    }
}

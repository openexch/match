// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.DurableCommandLedgerV2;
import com.match.application.engine.Engine;
import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.OrderRejectReason;
import com.match.application.publisher.OrderStatusType;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.domain.commands.DurableOrderIntent;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.Engine.CMD_CANCEL;
import static com.match.application.engine.Engine.CMD_CREATE;
import static com.match.application.engine.Engine.CMD_UPDATE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * No more than commandLedgerCapacity orders rest over all books, although the release of their creates takes them out of
 * the command ledger. Every create here is released as soon as it is applied, so the ledger itself never fills.
 */
public class RestingOrderLimitTest {

    private static final int LIMIT = 8;
    private static final long ONE = 100_000_000L;
    private static final long LOW = 59_000 * ONE, MID = 60_000 * ONE, HIGH = 61_000 * ONE;
    private static final int BUY = 0, SELL = 1;
    private static final int LIMIT_ORDER = 0, MARKET = 1, LIMIT_MAKER = 2;
    private static final int GTC = 0, IOC = 1, FOK = 2;

    /** One member, and what the core does after each command: it releases it. */
    private static final class Member implements AutoCloseable {
        final BehaviourTwoHarness h = BehaviourTwoHarness.configMode();
        final Engine engine = h.engine;
        long next = 1;
        long logTime = 1_000;

        Member(final int capacity) {
            h.apply(BehaviourTwoHarness.config(1, 2, G, 15, capacity), 64);
        }

        Member(final byte[] image) {
            SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(image), 0, image.length, engine);
            engine.setCurrentLogPosition(64);
        }

        DurableCommandOutcome create(final int type, final int tif, final int side, final long price, final long quantity) {
            final long id = next++;
            return send(new DurableOrderIntent(id, CMD_CREATE, 7, id, 0, price, quantity * ONE,
                    type == MARKET && side == BUY ? price / ONE * quantity * ONE * 2 : 0, 1, CMD_CREATE, type, side, tif, 0));
        }

        DurableCommandOutcome cancel(final DurableCommandOutcome resting, final long attempt) {
            final long id = resting.intent().idHigh();
            return send(new DurableOrderIntent(id, attempt << 2 | CMD_CANCEL, 7, id, resting.orderId(), 0, 0, 0, 1,
                    CMD_CANCEL, 0, 0, 0, 0));
        }

        DurableCommandOutcome amend(final DurableCommandOutcome resting, final long attempt, final int type,
                                    final int side, final long price, final long quantity, final long left) {
            final long id = resting.intent().idHigh();
            return send(new DurableOrderIntent(id, attempt << 2 | CMD_UPDATE, 7, id, resting.orderId(), price,
                    quantity * ONE, 0, 1, CMD_UPDATE, type, side, 0, left * ONE));
        }

        DurableCommandOutcome send(final DurableOrderIntent c) {
            final DurableCommandOutcome o = engine.acceptDurable(c, logTime);
            engine.applyRelease(1, 1, new long[]{c.idHigh()}, new long[]{c.idLow()},
                    new int[]{DurableCommandLedgerV2.SCOPE_UP_TO});
            h.drain();
            return o;
        }

        int resting() {
            int n = 0;
            int most = 0;
            int market = 0;
            for (final int id : engine.getEngines().keySet().stream().sorted().toList()) {
                final MatchingEngine book = engine.getEngine(id);
                final int bids = book.getBidOrders().length / 4;
                final int asks = book.getAskOrders().length / 4;
                n += bids + asks;
                if (Math.max(bids, asks) > most) {
                    most = Math.max(bids, asks);
                    market = id;
                }
            }
            assertEquals("the gauge", n, engine.restingOrdersGauge());
            assertEquals("the fullest side", most, engine.fullestBookSideOrders());
            assertEquals("its market", market, engine.fullestBookSideMarket());
            return n;
        }

        byte[] image() {
            final ExpandableArrayBuffer b = new ExpandableArrayBuffer();
            final byte[] image = new byte[SnapshotCodec.serialize(engine, TimeUnit.MICROSECONDS, b)];
            b.getBytes(0, image);
            return image;
        }

        @Override
        public void close() {
            h.close();
        }
    }

    private static void ends(final DurableCommandOutcome o, final int status, final int reason) {
        assertEquals("status", status, o.status());
        assertEquals("reason", reason, o.reason());
    }

    /** {@link #LIMIT} resting bids. */
    private static List<DurableCommandOutcome> full(final Member m) {
        final List<DurableCommandOutcome> out = new ArrayList<>();
        for (int i = 0; i < LIMIT; i++) {
            out.add(m.create(i % 2 == 0 ? LIMIT_ORDER : LIMIT_MAKER, GTC, BUY, LOW + i * ONE, 2));
            ends(out.get(i), OrderStatusType.NEW, OrderRejectReason.NONE);
        }
        assertEquals(LIMIT, m.resting());
        assertEquals("the ledger is empty all the time", 0, m.engine.ledgerV2().size());
        return out;
    }

    @Test
    public void theLastPlaceIsTakenAndTheNextOrderIsRejectedAsAtAFullBook() {
        try (Member m = new Member(LIMIT)) {
            full(m);
            assertEquals(0, m.engine.restingLimitCount());
            for (final int type : new int[]{LIMIT_ORDER, LIMIT_MAKER}) {
                for (final int side : new int[]{BUY, SELL}) {
                    final DurableCommandOutcome o = m.create(type, GTC, side, side == BUY ? LOW : HIGH, 1);
                    ends(o, OrderStatusType.REJECTED, OrderRejectReason.BOOK_FULL);
                    assertEquals("a recorded answer, not CAPACITY", 1, o.result());
                }
            }
            assertEquals(LIMIT, m.resting());
            assertEquals(4, m.engine.restingLimitCount());
            assertEquals(0, m.engine.capacityCount());
        }
    }

    /** A command from before the start is replayed: it was counted when it was new. Its answer is the same. */
    @Test
    public void theCounterLeavesOutWhatIsOlderThanTheStart() {
        for (final TimeUnit unit : new TimeUnit[]{TimeUnit.MICROSECONDS, TimeUnit.MILLISECONDS}) {
            try (Member m = new Member(LIMIT)) {
                full(m);
                final long before = unit.convert(System.currentTimeMillis(), TimeUnit.MILLISECONDS) - 1;
                AppClusteredService.withEngine(m.engine).bindClusterTime(unit, "test");
                final long after = unit.convert(System.currentTimeMillis(), TimeUnit.MILLISECONDS);
                for (final long logTime : new long[]{before, after}) {
                    m.logTime = logTime;
                    ends(m.create(LIMIT_ORDER, GTC, BUY, LOW, 1), OrderStatusType.REJECTED, OrderRejectReason.BOOK_FULL);
                    ends(m.create(LIMIT_MAKER, GTC, BUY, LOW, 1), OrderStatusType.REJECTED, OrderRejectReason.BOOK_FULL);
                    assertEquals(logTime == before ? 0 : 2, m.engine.restingLimitCount());
                }
            }
        }
    }

    @Test
    public void aCancelPassesAndLeavesAPlace() {
        try (Member m = new Member(LIMIT)) {
            final List<DurableCommandOutcome> resting = full(m);
            ends(m.cancel(resting.get(3), 1), OrderStatusType.CANCELLED, OrderRejectReason.NONE);
            assertEquals(LIMIT - 1, m.resting());
            ends(m.create(LIMIT_ORDER, GTC, SELL, HIGH, 1), OrderStatusType.NEW, OrderRejectReason.NONE);
            ends(m.create(LIMIT_ORDER, GTC, SELL, HIGH, 1), OrderStatusType.REJECTED, OrderRejectReason.BOOK_FULL);
        }
    }

    @Test
    public void anAmendNeitherPassesTheLimitNorIsLostByIt() {
        try (Member m = new Member(LIMIT)) {
            final List<DurableCommandOutcome> resting = full(m);
            for (int i = 0; i < LIMIT; i++) {
                final DurableCommandOutcome o = m.amend(resting.get(i), 1, i % 2 == 0 ? LIMIT_ORDER : LIMIT_MAKER, BUY,
                        LOW - i * ONE, 3, 2);
                ends(o, OrderStatusType.NEW, OrderRejectReason.NONE);
                assertEquals(LIMIT, m.resting());
            }
            assertEquals(0, m.engine.restingLimitCount());
        }
    }

    /** Whoever crosses with something left has emptied a maker, and takes its place. */
    @Test
    public void aRemainderRestsInThePlaceOfTheMakerItFilled() {
        try (Member m = new Member(LIMIT)) {
            full(m);
            final DurableCommandOutcome o = m.create(LIMIT_ORDER, GTC, SELL, LOW + 7 * ONE, 5);
            ends(o, OrderStatusType.PARTIALLY_FILLED, OrderRejectReason.NONE);
            assertEquals(LIMIT, m.resting());
            assertEquals(3 * ONE, m.engine.getEngine(1).restingRemaining(o.orderId(), false));
            assertEquals(0, m.engine.restingLimitCount());
        }
    }

    /**
     * A remainder without a place needs more orders than the limit, which no log of this engine makes: the leg index gets
     * two that rest nowhere. The fills stand and the rest ends.
     */
    @Test
    public void aRemainderWithoutAPlaceEndsWithItsFills() {
        try (Member m = new Member(LIMIT)) {
            full(m);
            m.engine.legIndex().restore(1_000_001, 1_000_001);
            m.engine.legIndex().restore(1_000_002, 1_000_002);
            final DurableCommandOutcome o = m.create(LIMIT_ORDER, GTC, SELL, LOW + 7 * ONE, 5);
            ends(o, OrderStatusType.CANCELLED, OrderRejectReason.BOOK_FULL);
            assertEquals("nothing of it rests", -1, m.engine.getEngine(1).restingUserId(o.orderId(), false));
            assertEquals("the maker is gone", -1, m.engine.getEngine(1).restingUserId(o.orderId() - 1, true));
            assertEquals(1, m.engine.restingLimitCount());
        }
    }

    @Test
    public void ordersThatNeverRestDoNotMeetIt() {
        try (Member m = new Member(LIMIT)) {
            full(m);
            ends(m.create(LIMIT_ORDER, IOC, SELL, HIGH, 1), OrderStatusType.CANCELLED, OrderRejectReason.IOC_REMAINDER);
            ends(m.create(LIMIT_ORDER, IOC, SELL, LOW, 1), OrderStatusType.FILLED, OrderRejectReason.NONE);
            ends(m.create(LIMIT_ORDER, FOK, SELL, HIGH, 1), OrderStatusType.CANCELLED, OrderRejectReason.FOK_UNFILLABLE);
            ends(m.create(MARKET, GTC, BUY, HIGH, 1), OrderStatusType.REJECTED, OrderRejectReason.NO_LIQUIDITY);
            assertEquals("a filled limit order", LIMIT, m.resting());
            ends(m.create(LIMIT_ORDER, GTC, SELL, LOW, 1), OrderStatusType.FILLED, OrderRejectReason.NONE);
            assertEquals(LIMIT - 1, m.resting());
            assertEquals(0, m.engine.restingLimitCount());
        }
    }

    /** A random mix at the limit: a model says when it answers, and members restored on the way answer the same. */
    @Test
    public void aRestoredMemberDecidesTheSame() {
        for (long seed = 1; seed <= 30; seed++) {
            final Random random = new Random(seed);
            int atLimit = 0, rejected = 0;
            Member restored = null;
            try (Member m = new Member(LIMIT)) {
                final List<DurableCommandOutcome> known = new ArrayList<>();
                for (int i = 0; i < 600; i++) {
                    if (i % 50 == 49) {
                        final long next = m.next;
                        if (restored != null) {
                            assertArrayEquals(restored.image(), m.image());
                            restored.close();
                        }
                        restored = new Member(m.image());
                        restored.next = next;
                        assertEquals(m.resting(), restored.resting());
                    }
                    final int before = m.resting();
                    final int pick = random.nextInt(10);
                    final int side = random.nextInt(2);
                    final long price = MID + (side == BUY ? -1 : 1) * (random.nextInt(12) - 2) * ONE;
                    final long quantity = 1 + random.nextInt(3);
                    final DurableCommandOutcome o, r;
                    if (pick < 7 || known.isEmpty()) {
                        final int type = pick == 0 ? LIMIT_MAKER : LIMIT_ORDER;
                        o = m.create(type, GTC, side, price, quantity);
                        r = restored == null ? o : restored.create(type, GTC, side, price, quantity);
                        final boolean full = o.reason() == OrderRejectReason.BOOK_FULL;
                        if (o.status() == OrderStatusType.NEW) {
                            assertTrue("seed " + seed + " rested as one too many", before < LIMIT);
                        }
                        if (full) {
                            assertEquals("seed " + seed + " refused with a place left", LIMIT, before);
                            rejected++;
                        }
                    } else {
                        final DurableCommandOutcome leg = known.get(random.nextInt(known.size()));
                        if (pick < 8) {
                            o = m.cancel(leg, 1_000 + i);
                            r = restored == null ? o : restored.cancel(leg, 1_000 + i);
                        } else {
                            o = m.amend(leg, 1_000 + i, LIMIT_ORDER, leg.intent().side(), price, quantity, 3);
                            r = restored == null ? o : restored.amend(leg, 1_000 + i, LIMIT_ORDER, leg.intent().side(), price,
                                    quantity, 3);
                        }
                        assertFalse("seed " + seed, o.reason() == OrderRejectReason.BOOK_FULL);
                    }
                    assertEquals("seed " + seed, o, r);
                    if (o.status() == OrderStatusType.NEW || o.status() == OrderStatusType.PARTIALLY_FILLED) {
                        known.add(o);
                    }
                    final int now = m.resting();
                    assertTrue("seed " + seed + ": " + now, now <= LIMIT);
                    atLimit += now == LIMIT ? 1 : 0;
                }
                assertArrayEquals(restored.image(), m.image());
                assertTrue("seed " + seed + " was at the limit " + atLimit + " times and refused " + rejected,
                        atLimit > 20 && rejected > 5);
            } finally {
                if (restored != null) {
                    restored.close();
                }
            }
        }
    }
}

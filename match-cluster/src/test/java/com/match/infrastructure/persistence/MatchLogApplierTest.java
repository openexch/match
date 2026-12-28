// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.application.engine.PreparedMarket;
import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.auth.ClusterPrincipal;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.codecs.CloseReason;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** An image and the log after it give the state the whole log gives, the classes of the open sessions included. */
public class MatchLogApplierTest {

    /** An applier around an engine of its own, as a restore has one: no publisher, no preparer. */
    private static final class Rig implements AutoCloseable {
        final Engine engine = Engine.deferredUntilConfig();
        final MatchLogApplier applier;

        Rig() {
            this(TimeUnit.MICROSECONDS);
        }

        Rig(final TimeUnit unit) {
            final EngineConfigStateMachine config = new EngineConfigStateMachine(engine,
                    () -> { throw new AssertionError("fail-fast"); }, created -> { }, (e, j, r, d) -> { },
                    new EngineConfigStateMachine.MarketAddedOutput() {
                        @Override
                        public void startPublisher(final EngineConfigState.MarketDef market,
                                                   final PreparedMarket prepared) {
                        }

                        @Override
                        public void journalMarketAdded(final long egressSeq, final long journalSeq,
                                                       final long configVersion,
                                                       final EngineConfigState.MarketDef market) {
                        }
                    });
            final SbeDemuxer demuxer = new SbeDemuxer(engine);
            demuxer.setEngineConfigHandler(config::onEngineConfig);
            demuxer.setAddMarketHandler(config::onAddMarket);
            demuxer.setPrepareMarketHandler(config::onPrepareMarket);
            applier = new MatchLogApplier(engine, demuxer, config, new MatchLogApplier.Host() {
                @Override
                public TimeUnit clusterTimeUnit() {
                    return unit;
                }

                @Override
                public String clusterTimeSource() {
                    return "test";
                }
            });
        }

        byte[] image() {
            final ExpandableArrayBuffer b = new ExpandableArrayBuffer();
            final byte[] out = new byte[applier.serialize(b)];
            b.getBytes(0, out);
            return out;
        }

        void restore(final byte[] image) {
            applier.restore(new UnsafeBuffer(image), image.length);
        }

        @Override
        public void close() {
            engine.close();
        }
    }

    private static void message(final MatchLogApplier a, final long session, final long position, final byte[] frame) {
        a.onSessionMessage(session, position, 1_000 + position, new UnsafeBuffer(frame), 0, frame.length);
    }

    private static void open(final MatchLogApplier a, final long session, final long position,
                             final ClusterSessionClass c) {
        a.onSessionOpen(session, position, 1_000 + position, ClusterPrincipal.anyUser(c, 1).encode());
    }

    /**
     * A term, a config, two forwarders of which one leaves, a gateway whose orders are refused, trades, market orders,
     * a cancel, a replaced order, releases, a listing.
     */
    private static List<Consumer<MatchLogApplier>> log() {
        final List<Consumer<MatchLogApplier>> log = new ArrayList<>();
        log.add(a -> a.onNewLeadershipTermEvent(0, 32, 1_032, TimeUnit.MICROSECONDS, MemberCompat.of(8, 0).appVersion()));
        log.add(a -> open(a, 1, 64, ClusterSessionClass.ADMIN));
        log.add(a -> message(a, 1, 96, BehaviourTwoLog.engineConfig(1, 2, 77, 15, 1_000)));
        log.add(a -> open(a, 9, 128, ClusterSessionClass.FORWARDER));
        log.add(a -> open(a, 4, 160, ClusterSessionClass.REPLICA));
        long position = 192;
        for (int i = 1; i <= 40; i++) {
            final long p = position += 32;
            final byte[] order = DurableLedgerV2Test.create(i, 0, 100 + i % 2, i % 2, 59_000, 1 + i % 3);
            final long session = i % 5 == 0 ? 4 : 9; // a replica trades nothing: only its class says so
            log.add(a -> message(a, session, p, order));
        }
        // user 100 buys at 58,000, where nobody sells
        for (int i = 0; i < 3; i++) {
            final long h = 200 + i;
            log.add(a -> message(a, 9, 1_504 + 32 * (h - 200), DurableLedgerV2Test.create(h, 0, 100, 0, 58_000, 2)));
        }
        final long first = legOf(log, 200);
        final long second = legOf(log, 201);
        log.add(a -> message(a, 9, 1_600, DurableLedgerV2Test.cancel(200, 1, 100, first)));
        log.add(a -> message(a, 9, 1_632, DurableLedgerV2Test.amend(201, 1, 100, second, 0, 57_000, 1,
                DurableLedgerV2Test.LIMIT, DurableLedgerV2Test.fp(2))));
        log.add(a -> message(a, 9, 1_664, DurableLedgerV2Test.createOfType(210, 0, 101, 1, 50_000, 1,
                DurableLedgerV2Test.MARKET)));
        log.add(a -> message(a, 9, 1_696, DurableLedgerV2Test.releaseFrame(1, DurableLedgerV2Test.upTo(200, 5))));
        log.add(a -> message(a, 9, 1_728, DurableLedgerV2Test.releaseFrame(2, DurableLedgerV2Test.order(1))));
        log.add(a -> a.onTimerEvent(5, 2_000, 3_000));
        log.add(a -> message(a, 1, 2_032, BehaviourTwoLog.addMarket(77, 1, 2, "NEW")));
        log.add(a -> a.onSessionClose(1, 2_064, 3_064, CloseReason.CLIENT_ACTION));
        log.add(a -> a.onNewLeadershipTermEvent(1, 2_096, 2_000, TimeUnit.MICROSECONDS,
                MemberCompat.of(8, 0).appVersion())); // a leader whose clock is behind
        log.add(a -> message(a, 9, 2_128, DurableLedgerV2Test.createOn(2, 99, 0, 100, 0, 59_000, 2)));
        return log;
    }

    /** The leg of {@code omsOrderId} that rests after {@code log}. */
    private static long legOf(final List<Consumer<MatchLogApplier>> log, final long omsOrderId) {
        try (Rig r = new Rig()) {
            log.forEach(e -> e.accept(r.applier));
            for (final long leg : r.engine.getOrderIdToOmsOrderId().sortedKeys()) {
                if (r.engine.getOrderIdToOmsOrderId().get(leg) == omsOrderId) {
                    return leg;
                }
            }
        }
        throw new AssertionError("order " + omsOrderId + " does not rest");
    }

    /** The premise of the next test: each kind of command in the log does its work. */
    @Test
    public void everyCommandOfTheLogChangesTheState() {
        final List<Consumer<MatchLogApplier>> log = log();
        try (Rig r = new Rig()) {
            final List<Integer> resting = new ArrayList<>();
            final List<Integer> ledger = new ArrayList<>();
            for (final Consumer<MatchLogApplier> entry : log) {
                entry.accept(r.applier);
                resting.add(r.engine.getOrderIdToOmsOrderId().size());
                ledger.add(r.engine.ledgerV2() == null ? 0 : r.engine.ledgerV2().size());
            }
            final int cancel = 5 + 40 + 3; // after the frames before the orders, the orders and three more
            assertEquals("cancel", resting.get(cancel - 1) - 1, (int)resting.get(cancel));
            assertEquals("replace", resting.get(cancel), resting.get(cancel + 1));
            assertTrue("the replacing order rests", legOf(log, 201) > legOf(log.subList(0, cancel), 201));
            assertTrue("a market order takes a leg", resting.get(cancel + 2) <= resting.get(cancel + 1));
            assertEquals("and is recorded", ledger.get(cancel + 1) + 1, (int)ledger.get(cancel + 2));
            assertEquals("release up to: the create and the cancel", ledger.get(cancel + 2) - 2,
                    (int)ledger.get(cancel + 3));
            assertTrue("release of one order", ledger.get(cancel + 4) <= ledger.get(cancel + 3));
        }
    }

    /** What moves the log's time and term, entry by entry: the live service does the same with each. */
    @Test
    public void timersAndTermsMoveTheTimeAndARepeatedTermDoesNot() {
        try (Rig r = new Rig()) {
            final MatchLogApplier a = r.applier;
            a.onNewLeadershipTermEvent(3, 320, 1_000, TimeUnit.MICROSECONDS, MemberCompat.of(8, 0).appVersion());
            assertEquals(320, r.engine.termPosition());
            assertEquals(1_000, r.engine.logTime());
            a.onTimerEvent(1, 352, 2_000);
            assertEquals("a timer", 2_000, r.engine.logTime());
            open(a, 9, 1_500, ClusterSessionClass.FORWARDER);
            assertEquals("an opened session", 2_500, r.engine.logTime());
            a.onSessionClose(9, 1_600, 2_600, CloseReason.CLIENT_ACTION);
            assertEquals("a closed session", 2_600, r.engine.logTime());
            a.onNewLeadershipTermEvent(3, 320, 9_000, TimeUnit.MICROSECONDS, MemberCompat.of(9, 0).appVersion());
            assertEquals("a repeat", 2_600, r.engine.logTime());
            assertEquals(MemberCompat.of(8, 0).level(), r.engine.termLevel());
            a.onNewLeadershipTermEvent(4, 1_700, 2_000, TimeUnit.MICROSECONDS, MemberCompat.of(9, 0).appVersion());
            assertEquals("a leader whose clock is behind", 2_600, r.engine.logTime());
            assertEquals(1_700, r.engine.termPosition());
            assertEquals(MemberCompat.of(9, 0).level(), r.engine.termLevel());
        }
    }

    @Test
    public void anImageOfAnotherTimeUnitIsRefused() {
        final byte[] image;
        try (Rig a = new Rig()) {
            log().subList(0, 10).forEach(e -> e.accept(a.applier));
            image = a.image();
        }
        try (Rig b = new Rig(TimeUnit.NANOSECONDS)) {
            final String message = assertThrows(IllegalStateException.class, () -> b.restore(image)).getMessage();
            assertTrue(message, message.contains("cluster time unit MICROSECONDS != bound NANOSECONDS"));
            assertTrue(b.engine.isVirgin());
        }
    }

    /** Both ways serve the client of the thread they run on, for every 1,024 orders, and the bytes stay the same. */
    @Test
    public void aLongImageServesTheClient() {
        final int orders = 4_096;
        try (Rig a = new Rig(); Rig b = new Rig(); Rig c = new Rig()) {
            log().subList(0, 2).forEach(e -> e.accept(a.applier));
            message(a.applier, 1, 96, BehaviourTwoLog.engineConfig(1, 2, 77, 15, 10_000));
            open(a.applier, 9, 128, ClusterSessionClass.FORWARDER);
            for (int i = 1; i <= orders; i++) {
                message(a.applier, 9, 192 + 32L * i, DurableLedgerV2Test.create(i, 0, 100, 0, 58_000 - i % 50, 1));
            }
            assertEquals(orders, a.engine.getOrderIdToOmsOrderId().size());
            final byte[] plain = a.image();
            final byte[][] served = {null};
            final int[] calls = {0};
            com.openexchange.cluster.LongWork.serving(() -> calls[0]++, () -> served[0] = a.image());
            assertArrayEquals(plain, served[0]);
            assertEquals("writing", 8, calls[0]);
            calls[0] = 0;
            com.openexchange.cluster.LongWork.serving(() -> calls[0]++, () -> b.restore(plain));
            assertEquals("reading the legs, checking them and installing them", 14, calls[0]);
            assertArrayEquals(plain, b.image());
            c.restore(plain);
            assertArrayEquals(plain, c.image());
        }
    }

    @Test
    public void anImageAtAnyEntryAndTheLogAfterItGiveTheStateOfTheWholeLog() {
        final List<Consumer<MatchLogApplier>> log = log();
        final List<byte[]> images = new ArrayList<>();
        final byte[] end;
        try (Rig whole = new Rig()) {
            for (final Consumer<MatchLogApplier> entry : log) {
                entry.accept(whole.applier);
                images.add(whole.image());
            }
            end = whole.image();
            assertEquals(2, whole.applier.sessionCount());
            assertTrue("orders were applied", whole.engine.meIdentity().journalHead() > 20);
        }
        for (int cut = 0; cut < log.size(); cut++) {
            try (Rig restored = new Rig()) {
                restored.restore(images.get(cut));
                assertArrayEquals("restored at entry " + cut, images.get(cut), restored.image());
                log.subList(cut + 1, log.size()).forEach(e -> e.accept(restored.applier));
                assertArrayEquals("from entry " + cut + " on", end, restored.image());
            }
        }
    }

    /** The control: with another class in the table the same log gives another state. */
    @Test
    public void theClassInTheTableDecides() {
        final List<Consumer<MatchLogApplier>> log = log();
        final byte[] right;
        final byte[] wrong;
        try (Rig a = new Rig(); Rig b = new Rig()) {
            log.subList(0, 5).forEach(e -> e.accept(a.applier));
            b.restore(a.image());
            b.applier.sessionOpened(4, ClusterSessionClass.FORWARDER.code());
            log.subList(5, log.size()).forEach(e -> {
                e.accept(a.applier);
                e.accept(b.applier);
            });
            b.applier.sessionOpened(4, ClusterSessionClass.REPLICA.code());
            right = a.image();
            wrong = b.image();
        }
        assertFalse(java.util.Arrays.equals(right, wrong));
    }

    @Test
    public void aBadTableIsRefusedBeforeTheEngineHasAState() {
        final byte[] image;
        try (Rig a = new Rig()) {
            log().subList(0, 10).forEach(e -> e.accept(a.applier));
            image = a.image();
        }
        final int table = MatchLogApplier.imageLength(new UnsafeBuffer(image), image.length);
        final List<Consumer<UnsafeBuffer>> damages = List.of(
                b -> b.putLong(table, 1),                                    // no table
                b -> b.putInt(table + 8, 2),                                 // another version
                b -> b.putInt(table + 12, 4),                                // more sessions than bytes
                b -> b.putInt(table + 16 + 8, 0),                            // a session without a class
                b -> b.putInt(table + 16 + 8, 99),                           // an unknown class
                b -> b.putLong(table + 16 + 12, b.getLong(table + 16)));     // one session twice
        for (int i = 0; i < damages.size(); i++) {
            final byte[] copy = image.clone();
            damages.get(i).accept(new UnsafeBuffer(copy));
            try (Rig b = new Rig()) {
                assertThrows("damage " + i, IllegalStateException.class, () -> b.restore(copy));
                assertTrue("damage " + i + " installed nothing", b.engine.isVirgin());
            }
        }
        try (Rig b = new Rig()) {
            assertThrows("cut off behind the image", IllegalStateException.class,
                    () -> b.restore(java.util.Arrays.copyOf(image, table)));
            assertTrue(b.engine.isVirgin());
        }
    }

    @Test
    public void aMessageOfASessionThatIsNotOpenStopsTheReplay() {
        try (Rig a = new Rig()) {
            log().subList(0, 3).forEach(e -> e.accept(a.applier));
            assertThrows(IllegalStateException.class,
                    () -> message(a.applier, 9, 128, DurableLedgerV2Test.create(1, 0, 100, 0, 59_000, 1)));
            assertTrue(a.applier.failed());
        }
    }

    /** The full snapshot's bytes serve the image beside it: one encoding, the same result. */
    @Test
    public void theImageAtHandIsTheImage() {
        try (Rig a = new Rig()) {
            log().forEach(e -> e.accept(a.applier));
            final byte[] encoded = a.image();
            final ExpandableArrayBuffer full = new ExpandableArrayBuffer();
            a.applier.imageAtHand(full, a.applier.encodeImage(full));
            assertArrayEquals(encoded, a.image());
            a.applier.clearImageAtHand();
            assertArrayEquals(encoded, a.image());
        }
    }
}

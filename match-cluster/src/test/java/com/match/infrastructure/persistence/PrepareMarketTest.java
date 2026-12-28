// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine.Listing;
import com.match.application.orderbook.MatchingEngine;
import com.match.infrastructure.PreparedMarketHash;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.LongSupplier;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.G2;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.createOn;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * PrepareMarket changes no replicated state, and AddMarket gives the same bytes whatever this node prepared: the parts,
 * nothing, a failure, another row, or a build it has to wait for.
 */
public class PrepareMarketTest {

    private static final int PREPARE = 11;
    private static final int ADD = 22;

    /** A replica with a preparer whose build a test can hold or break. */
    private static final class Node implements AutoCloseable {
        final Replica r;
        final MarketPreparer preparer;
        volatile CountDownLatch gate = new CountDownLatch(0);
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile Error failure;
        volatile long room = Long.MAX_VALUE;
        volatile MatchingEngine lastBook;

        Node(final Replica replica) {
            r = replica;
            final LongSupplier roomNow = () -> room;
            preparer = new MarketPreparer(this::build, roomNow);
            r.h.sm.setPreparer(preparer);
            preparer.start();
        }

        Node() {
            this(new Replica());
        }

        private MatchingEngine build(final EngineConfigState config, final EngineConfigState.MarketDef m) {
            lastBook = Engine.buildBook(config, m);
            entered.countDown();
            try {
                gate.await();
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            if (failure != null) {
                throw failure;
            }
            return lastBook;
        }

        long shown() {
            return preparer.state().marketId();
        }

        void awaitShown(final long market) throws Exception {
            final long deadline = System.nanoTime() + 20_000_000_000L;
            while (shown() != market) {
                assertTrue("shows " + shown() + ", not " + market, System.nanoTime() < deadline);
                Thread.sleep(1);
            }
        }

        void awaitAttempts(final long attempts) throws Exception {
            final long deadline = System.nanoTime() + 20_000_000_000L;
            while (preparer.state().attempts() != attempts) {
                assertTrue(preparer.state().attempts() + " attempts, not " + attempts, System.nanoTime() < deadline);
                Thread.sleep(1);
            }
        }

        void send(final byte[] frame) {
            r.demuxer.dispatchTrusted(new UnsafeBuffer(frame), 0, frame.length, 1_000);
        }

        @Override
        public void close() {
            gate.countDown();
            preparer.close();
            r.close();
        }
    }

    private static byte[] add(final String symbol) {
        return addMarket(G, 5, 3, symbol);
    }

    /** A mixed log: a genesis of two markets, {@code prepare} at one entry, a listing later, orders all along. */
    private static List<Entry> log(final byte[] prepare) {
        final List<byte[]> f = new ArrayList<>();
        f.add(engineConfigWith(5, 2, G, 15, 1_000, false, 4096, 100, 0, 1, 2));
        for (int i = 1; i < 45; i++) {
            f.add(i == PREPARE ? prepare : i == ADD ? add("NEW")
                    : createOn(1 + i % (i > ADD ? 3 : 2), 1_000 + i, 0, 100 + i % 5, i / 3 % 2, 59_000 + i % 3, 1 + i % 3));
        }
        return positioned(f);
    }

    private record Run(List<List<byte[]>> records, List<byte[]> images) { }

    /** The records and the image after every entry of the log without the preparation; its place stays empty. */
    private static Run control() {
        final Run run = new Run(new ArrayList<>(), new ArrayList<>());
        final List<Entry> log = log(prepareMarket(add("NEW")));
        try (Replica r = new Replica()) {
            for (int i = 0; i < log.size(); i++) {
                run.records.add(i == PREPARE ? List.of() : r.apply(log.get(i)));
                run.images.add(r.snapshot());
            }
        }
        return run;
    }

    private interface Step {
        void at(int entry) throws Exception;
    }

    /** {@code node} applies entries [from, end) with the same records as the control and the same images. */
    private static void assertAsControl(final String what, final Run control, final Node node, final List<Entry> log,
                                        final int from, final Step before) throws Exception {
        for (int i = from; i < log.size(); i++) {
            before.at(i);
            assertFramesEqual(what + ", entry " + i, control.records.get(i), node.r.apply(log.get(i)));
            final byte[] image = node.r.snapshot();
            if (i == PREPARE) {
                // The log time moved with the entry, as it does with every entry. Nothing else did.
                assertArrayEquals(what + ", state after the preparation",
                        LaunchModeServices.stateWithoutLogTime(control.images.get(i)),
                        LaunchModeServices.stateWithoutLogTime(image));
            } else {
                assertArrayEquals(what + ", image " + i, control.images.get(i), image);
            }
        }
    }

    @Test
    public void theBytesAreTheSameWhateverIsPrepared() throws Exception {
        final Run control = control();
        final List<Entry> log = log(prepareMarket(add("NEW")));

        try (Node n = new Node()) {
            assertAsControl("prepared", control, n, log, 0, i -> {
                if (i == ADD) {
                    n.awaitShown(3);
                }
            });
            assertSame("the prepared book is the market's", n.lastBook, n.r.h.engine.getEngine(3));
            assertEquals("taken", 0, n.shown());
        }

        try (Node n = new Node()) {
            n.gate = new CountDownLatch(1);
            final Thread service = Thread.currentThread();
            final Thread opener = new Thread(() -> { // opens once the service thread waits in AddMarket
                while (service.getState() != Thread.State.WAITING) {
                    Thread.onSpinWait();
                }
                n.gate.countDown();
            });
            assertAsControl("half prepared", control, n, log, 0, i -> {
                if (i == ADD) {
                    n.entered.await();
                    assertEquals("under way", 0, n.shown());
                    opener.start();
                }
            });
            opener.join();
            assertSame("it waited for the book", n.lastBook, n.r.h.engine.getEngine(3));
        }

        try (Node n = new Node()) {
            n.room = 0;
            assertAsControl("no room", control, n, log, 0, i -> {
                if (i == ADD) {
                    n.awaitShown(-1);
                }
            });
            assertNull("nothing was allocated", n.lastBook);
        }

        try (Node n = new Node()) {
            n.failure = new OutOfMemoryError("test");
            assertAsControl("out of memory", control, n, log, 0, i -> {
                if (i == ADD) {
                    n.awaitShown(-1);
                }
            });
            assertNotSame(n.lastBook, n.r.h.engine.getEngine(3));
        }

        try (Node n = new Node()) {
            assertAsControl("another row", control, n, log(prepareMarket(add("OTHER"))), 0, i -> {
                if (i == ADD) {
                    n.awaitShown(3);
                }
            });
            assertNotSame("never the book of another row", n.lastBook, n.r.h.engine.getEngine(3));
            assertEquals("dropped", 0, n.shown());
        }

        for (int cut = PREPARE; cut < ADD; cut++) {
            try (Node n = new Node(Replica.restoredFrom(control.images.get(cut)))) {
                assertAsControl("restored at " + cut, control, n, log, cut + 1, i -> { });
                assertNull("a restored member holds nothing", n.lastBook);
            }
        }
    }

    /** A row AddMarket would not accept now is not prepared, and the AddMarket counters do not move. */
    @Test
    public void aRowThatMayNotBeListedIsNotPrepared() {
        try (Node n = new Node()) {
            n.send(prepareMarket(add("NEW"))); // before the genesis
            n.r.apply(positioned(List.of(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2))), 0, 1);
            n.send(prepareMarket(addMarket(G2, 5, 3, "NEW")));
            n.send(prepareMarket(addMarket(G, 4, 3, "NEW")));
            n.send(prepareMarket(addMarket(G, 5, 2, "M2")));
            n.send(prepareMarket(addMarket(G, 5, 4, "NEW")));
            assertEquals(0, n.preparer.state().attempts());
            assertEquals(0, n.r.h.sm.listingRejectCount() + n.r.h.sm.listingStaleCount()
                    + n.r.h.sm.listingDuplicateCount());
            assertTrue(n.r.h.listings.isEmpty());
        }
    }

    @Test
    public void onlyAnAdminSessionMaySendIt() {
        try (Node n = new Node()) {
            n.r.apply(positioned(List.of(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2))), 0, 1);
            final byte[] c = prepareMarket(add("NEW"));
            for (final int cls : new int[]{0, 1, 2, 3, 5, 6, 7}) {
                n.r.demuxer.dispatch(cls, new UnsafeBuffer(c), 0, c.length, 1_000);
            }
            assertEquals(7, n.r.demuxer.unauthorizedRejectCount());
            assertEquals(0, n.preparer.state().attempts());
            n.r.demuxer.dispatch(SbeDemuxer.CLASS_ADMIN, new UnsafeBuffer(c), 0, c.length, 1_000);
            assertEquals(1, n.preparer.state().attempts());
        }
    }

    /** A member without a preparer, such as the offline verifier, applies the same log. */
    @Test
    public void aMemberThatPreparesNothingGivesTheSameBytes() {
        final Run control = control();
        final List<Entry> log = log(prepareMarket(add("NEW")));
        try (Replica r = new Replica()) {
            for (int i = 0; i < log.size(); i++) {
                assertFramesEqual("entry " + i, control.records.get(i), r.apply(log.get(i)));
            }
            assertArrayEquals(control.images.get(log.size() - 1), r.snapshot());
        }
    }

    // ---- what the metrics show ----

    @Test
    public void theGaugesFollowTheBuilds() throws Exception {
        try (Node n = new Node()) {
            n.r.apply(positioned(List.of(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2))), 0, 1);
            n.gate = new CountDownLatch(1);
            n.send(prepareMarket(add("NEW")));
            n.entered.await();
            assertShown(n, 0, 0, 1);
            n.send(prepareMarket(add("NEW")));
            assertShown(n, 0, 0, 1); // it is being built already
            n.gate.countDown();
            n.awaitShown(3);
            final long hash = PreparedMarketHash.of(G, 5, 3, "NEW", fp(50_000), fp(150_000), fp(1));
            assertShown(n, 3, hash, 1);
            n.send(prepareMarket(add("NEW")));
            assertShown(n, 3, hash, 1); // it is prepared already

            n.room = 0;
            n.gate = new CountDownLatch(1);
            n.send(prepareMarket(add("OTHER")));
            n.awaitShown(-1);
            assertShown(n, -1, 0, 2);
            n.room = -1; // unknown is not room
            n.send(prepareMarket(add("OTHER")));
            n.awaitAttempts(3);
            n.awaitShown(-1);
            n.room = Long.MAX_VALUE;
            n.gate.countDown();
            n.send(prepareMarket(add("OTHER"))); // the same row again after a failure
            n.awaitShown(3);
            assertShown(n, 3, PreparedMarketHash.of(G, 5, 3, "OTHER", fp(50_000), fp(150_000), fp(1)), 4);
        }
    }

    private static long fp(final double v) {
        return com.match.domain.FixedPoint.fromDouble(v);
    }

    private static void assertShown(final Node n, final long market, final long hash, final long attempts) {
        final var s = n.preparer.state();
        assertEquals("market", market, s.marketId());
        assertEquals("hash", hash, s.hash());
        assertEquals("attempts", attempts, s.attempts());
    }

    /** A config recorded without it, here a raise of the version, drops it: no AddMarket can take it any more. */
    @Test
    public void aConfigThatMovedOnDropsIt() throws Exception {
        try (Node n = new Node()) {
            n.r.apply(positioned(List.of(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2))), 0, 1);
            n.send(prepareMarket(add("NEW")));
            n.awaitShown(3);
            n.preparer.configChanged(n.r.h.engine.getEngineConfig());
            assertEquals("the same config", 3, n.shown());
            n.send(engineConfigWith(6, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2));
            n.preparer.configChanged(n.r.h.engine.getEngineConfig());
            assertShown(n, 0, 0, 1);
            n.send(addMarket(G, 6, 3, "NEW"));
            assertEquals(List.of(Listing.ACCEPTED), n.r.h.listings);
            assertNotSame(n.lastBook, n.r.h.engine.getEngine(3));
        }
    }

    /**
     * AddMarket of another row builds its own book, but only after the builder stopped allocating: the sender judged
     * the room for one market.
     */
    @Test
    public void aListingNeverAllocatesBesideTheBuilder() throws Exception {
        try (Node n = new Node()) {
            n.r.apply(positioned(List.of(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2))), 0, 1);
            n.gate = new CountDownLatch(1);
            n.send(prepareMarket(add("NEW")));
            n.entered.await();
            n.preparer.configChanged(changed(n.r.h.engine.getEngineConfig())); // dropped meanwhile
            assertEquals(0, n.shown());
            final Thread listing = new Thread(() -> n.send(add("OTHER")));
            listing.start();
            while (listing.getState() != Thread.State.WAITING) {
                assertTrue(listing.isAlive());
                Thread.onSpinWait();
            }
            assertNull("nothing is built meanwhile", n.r.h.engine.getEngine(3));
            n.gate.countDown();
            listing.join(20_000);
            assertEquals(List.of(Listing.ACCEPTED), n.r.h.listings);
            assertNotSame(n.lastBook, n.r.h.engine.getEngine(3));
            assertEquals("a dropped build is never shown", 0, n.shown());
        }
    }

    private static EngineConfigState changed(final EngineConfigState c) {
        return EngineConfigState.of(c.configVersion + 1, c.impl, c.bookCapacity, c.maxMatchesPerOrder,
                c.maxOrdersPerLevel, c.markets, c.behaviorVersion, c.commandLedgerCapacity, c.genesisId, c.maxWireVersion);
    }
}

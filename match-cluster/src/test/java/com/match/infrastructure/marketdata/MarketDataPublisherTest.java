// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.engine.Engine;
import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.publisher.MarketDataAudience;
import com.match.domain.FixedPoint;
import com.match.infrastructure.marketdata.PublisherRig.BookFrame;
import org.agrona.DirectBuffer;
import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The one thread that sends every market: the order of the markets, its hand-over with the service thread, its faults. */
public class MarketDataPublisherTest {

    private static final long TICK = FixedPoint.fromDouble(1.0);

    private MarketDataPublisher publisher;
    private final List<ArrayMatchingEngine> books = new ArrayList<>();
    private final AtomicBoolean stop = new AtomicBoolean();
    private Thread service;
    private final java.util.concurrent.atomic.AtomicReference<Runnable> command =
            new java.util.concurrent.atomic.AtomicReference<>();
    private MarketPublisher uncounted; // the last one added

    @After
    public void close() throws Exception {
        publisher.close();
        stop.set(true);
        if (service != null) {
            service.join();
        }
    }

    private void markets(final int n, final MarketDataAudience audience) {
        publisher = new MarketDataPublisher(audience, com.match.infrastructure.TransportConfig.IdleMode.SLEEP);
        for (int i = 1; i <= n; i++) {
            final ArrayMatchingEngine book = new ArrayMatchingEngine(TICK, 1_000 * TICK, TICK, 256);
            change(book, 1);
            books.add(book);
            uncounted = new MarketPublisher(i, book, Engine.deferredUntilConfig().versions(), audience);
            publisher.add(uncounted);
        }
    }

    private static void change(final ArrayMatchingEngine book, final long version) {
        book.setBookVersion(version);
        book.addOrderNoMatch(version, 1, true, (1 + version % 900) * TICK, 5);
    }

    /** The service thread of a member without orders. */
    private void serve() {
        serve(false);
    }

    /** @param trading every book changes all the time, between two views */
    private void serve(final boolean trading) {
        service = new Thread(() -> {
            for (long version = 2; !stop.get(); version++) {
                if (trading) {
                    for (final ArrayMatchingEngine book : books) {
                        book.clear();
                        change(book, version);
                    }
                }
                final Runnable next = command.getAndSet(null);
                if (next != null) {
                    next.run();
                }
                if (publisher.fillOne() == 0) {
                    Thread.onSpinWait();
                }
            }
        });
        service.start();
    }

    private static void await(final String what, final java.util.function.BooleanSupplier done) throws Exception {
        for (final long end = System.nanoTime() + 15_000_000_000L; !done.getAsBoolean(); Thread.sleep(2)) {
            assertTrue(what, System.nanoTime() < end);
        }
    }

    /** Room for {@code perRound} frames, given back between two rounds. */
    private static final class NarrowReader implements MarketDataAudience.Reader {
        final Set<Integer> markets = new TreeSet<>();
        int room;

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean offer(final DirectBuffer buffer, final int offset, final int length) {
            if (room == 0) {
                return false;
            }
            room--;
            final byte[] frame = new byte[length];
            buffer.getBytes(offset, frame);
            markets.add(PublisherRig.marketOf(frame));
            return true;
        }
    }

    /**
     * All 64 markets owe a full book to a reader with room for ten frames a round, and every book changes every round,
     * so the markets that got theirs want the room again. Each market has its turn as the first one of a round.
     */
    @Test
    public void noMarketIsAlwaysTheOneLeftOut() {
        final NarrowReader narrow = new NarrowReader();
        markets(64, new RecordingAudience(narrow));
        publisher.spacingNs = 0;
        serve();
        int rounds = 0;
        while (narrow.markets.size() < 64) {
            narrow.room = 10;
            final long version = 2 + rounds;
            publisher.round();
            // between two rounds nothing is asked for, so this thread may write the books
            books.forEach(book -> change(book, version));
            assertTrue("after " + rounds + " rounds only " + narrow.markets, ++rounds <= 64);
        }
        assertTrue("non-vacuous: " + rounds, rounds > 6);
    }

    /** The control: without the turn the same markets take the room every time. */
    @Test
    public void controlAFixedStartStarvesTheLastMarkets() {
        final NarrowReader narrow = new NarrowReader();
        markets(64, new RecordingAudience(narrow));
        publisher.rotate = false;
        publisher.spacingNs = 0;
        serve();
        for (int rounds = 0; rounds < 200; rounds++) {
            narrow.room = 10;
            final long version = 2 + rounds;
            publisher.round();
            books.forEach(book -> change(book, version));
        }
        assertTrue(narrow.markets.toString(), narrow.markets.size() < 64);
    }

    /** The service thread that does not come by for a while costs time only: it holds nothing back and loses nothing. */
    @Test
    public void aServiceThreadThatIsBusyIsWaitedFor() throws Exception {
        final RecordingAudience.RecordingReader reader = new RecordingAudience.RecordingReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        markets(3, audience);
        publisher.start();
        Thread.sleep(400);
        assertEquals("no view, no frame", 0, reader.offers);
        assertTrue("and the gauge says so: " + publisher.oldestUnsentMs(), publisher.oldestUnsentMs() >= 300);
        serve();
        await("three books", () -> reader.offers == 3);
        await("nothing is owed", () -> publisher.oldestUnsentMs() == 0);
        assertEquals(0, audience.counters().publisherRestarts.get());
        publisher.close();
        assertEquals(List.of(1, 2, 3), reader.books().stream().map(f -> f.marketId).sorted().toList());
        assertTrue(reader.books().stream().allMatch(BookFrame::isSnapshot));
    }

    /** Throws for the frames of one market while {@code broken}, and counts what it took. */
    private static final class PoisonedReader implements MarketDataAudience.Reader {
        final java.util.concurrent.atomic.AtomicLongArray taken = new java.util.concurrent.atomic.AtomicLongArray(4);
        volatile boolean broken = true;

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean offer(final DirectBuffer buffer, final int offset, final int length) {
            final byte[] frame = new byte[length];
            buffer.getBytes(offset, frame);
            final int market = PublisherRig.marketOf(frame);
            if (broken && market == 2) {
                throw new IllegalStateException("injected");
            }
            taken.incrementAndGet(market);
            return true;
        }
    }

    /** One market that throws every time: the others flow in the same rounds, and it comes back by itself. */
    @Test
    public void aMarketThatAlwaysThrowsLeavesTheOthersAlone() throws Exception {
        final PoisonedReader reader = new PoisonedReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        markets(3, audience);
        serve(true);
        publisher.start();
        await("the other two", () -> reader.taken.get(1) > 20 && reader.taken.get(3) > 20);
        assertEquals(0, reader.taken.get(2));
        assertTrue("tried again every round: " + audience.counters().flushErrors, audience.counters().flushErrors.get() > 15);
        assertEquals(1, publisher.failingMarkets());
        assertTrue("the gauge grows: " + publisher.oldestUnsentMs(), publisher.oldestUnsentMs() > 200);
        assertEquals("the thread itself never failed", 0, audience.counters().publisherRestarts.get());
        reader.broken = false;
        await("the third", () -> reader.taken.get(2) > 5);
        await("nothing fails", () -> publisher.failingMarkets() == 0);
    }

    /** A book that cannot be read: the service thread, which finds out, goes on, and so do the other markets. */
    @Test
    public void aBookThatCannotBeReadNeverReachesTheServiceThread() throws Exception {
        final RecordingAudience.RecordingReader reader = new RecordingAudience.RecordingReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        markets(2, audience);
        final com.match.application.orderbook.MatchingEngine unreadable =
                (com.match.application.orderbook.MatchingEngine) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[]{com.match.application.orderbook.MatchingEngine.class}, (proxy, method, args) -> {
                            if (method.getName().equals("top")) {
                                throw new IllegalStateException("injected");
                            }
                            return method.invoke(books.get(0), args);
                        });
        publisher.add(new MarketPublisher(3, unreadable, Engine.deferredUntilConfig().versions(), audience));
        serve();
        publisher.start();
        await("the other two", () -> reader.offers == 2);
        await("failures", () -> audience.counters().flushErrors.get() > 3);
        assertTrue("the service thread lives", service.isAlive());
        assertEquals(1, publisher.failingMarkets());
    }

    /** The control: a failure nothing catches inside the round stops the healthy markets too. */
    @Test
    public void controlAFailureOutsideTheMarketsStopsAllOfThem() throws Exception {
        final PoisonedReader reader = new PoisonedReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        markets(3, audience);
        publisher.beforeRound = () -> {
            throw new IllegalStateException("injected");
        };
        serve(true);
        publisher.start();
        Thread.sleep(500);
        assertEquals(0, reader.taken.get(1) + reader.taken.get(3));
        assertTrue(audience.counters().publisherRestarts.get() > 0);
    }

    /** The thread's work ends in the middle of its life: after a pause every reader gets full books again. */
    @Test
    public void aFailedPublisherComesBackWithFullBooks() throws Exception {
        final RecordingAudience.RecordingReader reader = new RecordingAudience.RecordingReader();
        final RecordingAudience audience = new RecordingAudience(reader);
        markets(3, audience);
        serve();
        publisher.start();
        await("three books", () -> reader.offers == 3);
        final java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(3);
        publisher.beforeRound = () -> {
            if (left.getAndDecrement() > 0) {
                throw new StackOverflowError("injected");
            }
        };
        await("three more", () -> reader.offers == 6);
        publisher.close();
        assertEquals("a pause after each", 3, audience.counters().publisherRestarts.get());
        assertTrue(reader.books().stream().allMatch(BookFrame::isSnapshot));
        assertEquals(List.of(1, 1, 2, 2, 3, 3), reader.books().stream().map(f -> f.marketId).sorted().toList());
        assertEquals("they count as repaired", 3, audience.counters().forcedSnapshots.get());
    }

    /** A round that ended between giving a view away and counting it: the next one does not wait for that view forever. */
    @Test
    public void aViewGivenAwayUncountedIsStillFilledIn() throws Exception {
        final RecordingAudience.RecordingReader reader = new RecordingAudience.RecordingReader();
        markets(1, new RecordingAudience(reader)); // another market's count would hide it
        assertTrue(uncounted.ask());
        serve();
        publisher.start();
        await("the book", () -> reader.offers == 1);
    }

    /** An interrupt neither ends the thread nor makes it spin. */
    @Test
    public void anInterruptChangesNothing() throws Exception {
        final RecordingAudience audience = new RecordingAudience(new RecordingAudience.RecordingReader());
        markets(1, audience);
        final java.util.concurrent.atomic.AtomicInteger rounds = new java.util.concurrent.atomic.AtomicInteger();
        publisher.beforeRound = () -> {
            rounds.incrementAndGet();
            Thread.currentThread().interrupt();
        };
        serve();
        publisher.start();
        Thread.sleep(1_000);
        assertTrue(rounds + " rounds in a second", rounds.get() > 10 && rounds.get() <= 1_000);
    }

    /** The median time in microseconds from a command on a quiet market to its frame. */
    private long medianDelayUs(final long lookNs) throws Exception {
        final AtomicReader reader = new AtomicReader();
        markets(2, new RecordingAudience(reader));
        if (lookNs > 0) {
            publisher.lookNs = lookNs;
        }
        serve();
        publisher.start();
        await("both books", () -> reader.taken == 2);
        final long[] delays = new long[25];
        for (int i = 0; i < delays.length; i++) {
            Thread.sleep(30 + i % 7); // quiet for longer than the spacing, at no fixed phase
            final int before = reader.taken;
            final long version = 10 + i;
            final long[] at = new long[1];
            command.set(() -> {
                change(books.get(0), version);
                at[0] = System.nanoTime();
            });
            await("the change", () -> reader.taken > before);
            delays[i] = (reader.atNs - at[0]) / 1_000;
        }
        java.util.Arrays.sort(delays);
        return delays[delays.length / 2];
    }

    private static final class AtomicReader implements MarketDataAudience.Reader {
        volatile long atNs;
        volatile int taken; // one writer, after the time

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean offer(final DirectBuffer buffer, final int offset, final int length) {
            atNs = System.nanoTime();
            taken = taken + 1;
            return true;
        }
    }

    /** The first change after a quiet time does not wait for a fixed beat. */
    @Test
    public void theFirstChangeAfterAQuietTimeGoesOutAtOnce() throws Exception {
        final long us = medianDelayUs(0);
        assertTrue(us + " us", us < 4_000);
    }

    /** The control: looking every 20 ms only, it does. */
    @Test
    public void controlAFixedBeatDelaysIt() throws Exception {
        final long us = medianDelayUs(20_000_000);
        assertTrue(us + " us", us > 4_000);
    }

    private int framesInASecond(final long spacingNs) throws Exception {
        final AtomicReader reader = new AtomicReader();
        markets(1, new RecordingAudience(reader));
        publisher.spacingNs = spacingNs;
        serve(true);
        publisher.start();
        await("the first", () -> reader.taken > 0);
        final int before = reader.taken;
        final long from = System.nanoTime();
        Thread.sleep(1_000);
        final int frames = reader.taken - before;
        return (int) (frames * 1_000_000_000L / (System.nanoTime() - from));
    }

    /** A market that changes all the time is sent every 20 ms at most. */
    @Test
    public void aBusyMarketKeepsItsDistance() throws Exception {
        final int frames = framesInASecond(MarketDataPublisher.SPACING_MS * 1_000_000L);
        assertTrue(frames + " frames", frames >= 10 && frames <= 51);
    }

    /** The control: without the distance it is sent at every look. */
    @Test
    public void controlWithoutTheDistanceItIsSentAtEveryLook() throws Exception {
        final int frames = framesInASecond(0);
        assertTrue(frames + " frames", frames > 100);
    }
}

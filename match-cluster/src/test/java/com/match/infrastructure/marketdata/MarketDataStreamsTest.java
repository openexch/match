// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.TestPorts;
import com.match.application.publisher.MarketDataAudience.Lead;
import com.match.infrastructure.marketdata.MarketDataStreams.Session;
import com.match.infrastructure.persistence.LineBudget;
import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Which streams are open, on a real media driver: by leadership, by session and by what a client sent as its channel. */
public class MarketDataStreamsTest {

    private MediaDriver driver;
    private Aeron aeron;
    private final java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
    private final MarketDataStreams streams = new MarketDataStreams();

    @Before
    public void setUp() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(io.aeron.CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED).errorHandler(t -> errors.incrementAndGet()).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        streams.start(driver.aeronDirectoryName(), 0);
    }

    @After
    public void tearDown() {
        streams.close();
        org.agrona.CloseHelper.quietCloseAll(aeron, driver);
    }

    private static void await(final String what, final BooleanSupplier done) throws InterruptedException {
        final long end = System.nanoTime() + 10_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue(what, System.nanoTime() < end);
            Thread.sleep(5);
        }
    }

    private static String channel() {
        return "aeron:udp?endpoint=localhost:" + TestPorts.port();
    }

    @Test
    public void onlyTheLeaderHasStreamsAndASessionThatClosesLosesIts() throws Exception {
        final String a = channel();
        final String b = channel();
        final Subscription subscription = aeron.addSubscription(a, MarketDataStreams.STREAM_ID);
        streams.sessions(new Session[]{new Session(1, a), new Session(2, b)});
        Thread.sleep(300);
        assertEquals("a follower opens nothing", 0, streams.readers().length);
        streams.lead(new Lead(3, 9));
        await("two streams", () -> streams.readers().length == 2);
        await("one of them has a reader", () -> streams.readersConnected() == 1 && subscription.isConnected());
        streams.sessions(new Session[]{new Session(2, b)});
        await("the closed session's stream is closed", () -> streams.readers().length == 1
                && !subscription.isConnected());
        streams.lead(null);
        await("a deposed leader closes every stream", () -> streams.readers().length == 0);
        assertEquals(0, streams.openFailures());
    }

    /** Nothing a client writes beside the address acts on this member's driver: a foreign tag, a term length, a window. */
    @Test
    public void onlyTheAddressOfTheClientsChannelIsUsed() throws Exception {
        final String a = channel();
        final String b = channel();
        final Subscription subscription = aeron.addSubscription(b, MarketDataStreams.STREAM_ID);
        streams.lead(new Lead(3, 9));
        streams.sessions(new Session[]{new Session(1, a + "|tags=7"), new Session(2, b + "|tags=7|term-length=64k|mtu=65504")});
        await("both streams, though the clients chose the same tag", () -> streams.readers().length == 2);
        await("connected", subscription::isConnected);
        assertEquals(MarketDataStreams.TERM_LENGTH, subscription.imageAtIndex(0).termBufferLength());
        assertEquals(0, streams.openFailures());
        assertEquals("the kept channel", "aeron:udp?endpoint=h:1|term-length=4194304|sparse=false|mtu=1408|pub-wnd=262144|alias=match-market-data",
                MarketDataStreams.channelTo(MarketDataStreams.endpointOf("aeron:udp?tags=7|endpoint=h:1|linger=0")));
    }

    @Test
    public void aChannelWithNoAddressIsCountedAndTheOthersGoOn() throws Exception {
        for (final String unusable : new String[]{"aeron:ipc", "aeron:udp?endpoint=localhost:0", "aeron:udp", "nonsense", ""}) {
            assertNull(unusable, MarketDataStreams.endpointOf(unusable));
        }
        streams.lead(new Lead(3, 9));
        streams.sessions(new Session[]{new Session(1, "aeron:ipc"), new Session(2, "nonsense"), new Session(3, channel())});
        await("the usable one", () -> streams.readers().length == 1);
        Thread.sleep(2_500); // two retry intervals
        assertEquals("each of them once", 2, streams.openFailures());
    }

    /**
     * A reader's process dies unread and comes back on its address while its former session is still open: it gets the
     * newer session's stream, and of the former one at most what its own driver takes in one receive window. Those few
     * can still be read after its first new frame, which is why a reader drops a version below the one it holds.
     */
    @Test
    public void aReaderThatCameBackIsNotSentTheFormerBacklog() throws Exception {
        final String a = channel();
        streams.lead(new Lead(3, 9));
        streams.sessions(new Session[]{new Session(1, a)});
        final UnsafeBuffer frame = new UnsafeBuffer(new byte[1_000]);
        try (Aeron dies = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            dies.addSubscription(a, MarketDataStreams.STREAM_ID);
            await("connected", () -> streams.readersConnected() == 1);
            int backlog = 0;
            while (streams.readers()[0].offer(frame, 0, 1_000)) {
                backlog++;
            }
            assertTrue("more than the reader's driver holds: " + backlog, backlog > 200);
        }
        final Object former = streams.readers()[0];
        try (Subscription subscription = aeron.addSubscription(a, MarketDataStreams.STREAM_ID)) {
            streams.sessions(new Session[]{new Session(1, a), new Session(2, a)});
            await("the newer session's stream", () -> streams.readers().length == 1 && streams.readers()[0] != former);
            frame.putInt(0, 1);
            await("connected", () -> streams.readers()[0].isConnected());
            assertTrue(streams.readers()[0].offer(frame, 0, 1_000));
            final int[] seen = new int[2]; // new frames, old frames
            final long end = System.nanoTime() + 1_500_000_000L;
            while (System.nanoTime() < end) {
                subscription.poll((b, offset, length, h) -> {
                    if (b.getInt(offset) == 1) {
                        seen[0]++;
                    } else {
                        seen[1]++;
                    }
                }, 10);
            }
            assertEquals("its own stream", 1, seen[0]);
            assertTrue("old frames: " + seen[1], seen[1] <= 128);
        }
    }

    /** A member that steps down and lives on drops the backlog of its streams; it does not deliver it later. */
    @Test
    public void aDeposedLeaderDropsItsBacklog() throws Exception {
        final String a = channel();
        final int[] seen = new int[1];
        try (Subscription subscription = aeron.addSubscription(a, MarketDataStreams.STREAM_ID)) {
            streams.lead(new Lead(3, 9));
            streams.sessions(new Session[]{new Session(1, a)});
            await("connected", () -> streams.readersConnected() == 1);
            final UnsafeBuffer frame = new UnsafeBuffer(new byte[1_000]);
            int backlog = 0;
            while (streams.readers()[0].offer(frame, 0, 1_000)) {
                backlog++;
            }
            streams.lead(null);
            await("closed", () -> streams.readers().length == 0);
            Thread.sleep(500); // it reads again only after the streams have ended
            final long end = System.nanoTime() + 1_500_000_000L;
            while (System.nanoTime() < end) {
                subscription.poll((b, offset, length, h) -> seen[0]++, 10);
            }
            assertTrue(seen[0] + " of " + backlog + " frames came", backlog > 200 && seen[0] <= 128);
        }
    }

    /** The driver takes the whole memory of a stream when it opens it: none of it can be missing later. */
    @Test
    public void aStreamHasItsMemoryFromTheStart() throws Exception {
        final java.nio.file.Path logs = java.nio.file.Path.of(driver.aeronDirectoryName(), "publications");
        streams.lead(new Lead(3, 9));
        streams.sessions(new Session[]{new Session(1, channel())});
        await("open", () -> streams.readers().length == 1);
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(logs)) {
            final java.nio.file.Path log = files.toList().get(0);
            assertEquals("what the check counts with", MarketDataStreams.LOG_LENGTH, java.nio.file.Files.size(log));
            final Process du = new ProcessBuilder("du", "--block-size=1", log.toString()).start();
            final long allocated = Long.parseLong(new String(du.getInputStream().readAllBytes()).split("\\s")[0]);
            assertTrue("allocated " + allocated, allocated >= MarketDataStreams.LOG_LENGTH);
        }
    }

    /** No room: the driver is not asked, each look counts once for all sessions, and the pause doubles up to 60 s. */
    @Test
    public void withoutRoomTheDriverIsNotAskedAndTheLooksGetSeldom() {
        final long reserve = 1_000_000;
        final long[] free = {MarketDataStreams.LOG_LENGTH + reserve};
        try (MarketDataStreams own = new MarketDataStreams()) {
            own.in(driver.aeronDirectoryName(), reserve);
            own.freeBytes = () -> free[0];
            own.lead(new Lead(3, 9));
            own.sessions(new Session[]{new Session(1, channel())});
            own.reconcile(0);
            assertEquals("just enough", 1, own.readers().length);
            free[0]--;
            own.sessions(new Session[]{new Session(1, channel()), new Session(2, channel()), new Session(3, channel())});
            final java.util.List<Long> looks = new java.util.ArrayList<>();
            for (long s = 0; s <= 400; s++) {
                final long before = own.openFailures();
                own.reconcile(s * 1_000_000_000L);
                if (own.openFailures() > before) {
                    assertEquals(before + 1, own.openFailures());
                    looks.add(s);
                }
            }
            assertEquals(java.util.List.of(0L, 1L, 3L, 7L, 15L, 31L, 63L, 123L, 183L, 243L, 303L, 363L), looks);
            assertEquals("the open stream stays", 1, own.readers().length);
            assertEquals("the driver has no error to report", 0, errors.get());
            free[0]++;
            own.reconcile(422_000_000_000L);
            assertEquals("not before the pause is over", 1, own.readers().length);
            own.reconcile(423_000_000_000L);
            assertEquals("room again: all of them", 3, own.readers().length);
        }
    }

    /** What the driver itself refuses is tried again with the same growing pause, each session on its own. */
    @Test
    public void aRefusalOfTheDriverIsTriedAgainMoreAndMoreSeldom() {
        try (MarketDataStreams own = new MarketDataStreams()) {
            own.in(driver.aeronDirectoryName(), 0);
            own.lead(new Lead(3, 9));
            own.sessions(new Session[]{new Session(1, "aeron:udp?endpoint=no-such-host.invalid:4000")});
            for (long s = 0; s <= 70; s++) {
                own.reconcile(s * 1_000_000_000L);
            }
            assertEquals("at 0, 1, 3, 7, 15, 31 and 63 s", 7, own.openFailures());
            own.sessions(new Session[]{new Session(1, "aeron:udp?endpoint=no-such-host.invalid:4000"), new Session(2, channel())});
            own.reconcile(71_000_000_000L);
            assertEquals("the other session does not wait", 1, own.readers().length);
        }
    }

    /** A client that connects and goes in a loop is served each time, and its lines are bounded. */
    @Test
    public void aClientThatConnectsInALoopWritesABoundedNumberOfLines() {
        final java.io.PrintStream out = System.out;
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (MarketDataStreams own = new MarketDataStreams()) {
            own.in(driver.aeronDirectoryName(), 0);
            own.lead(new Lead(3, 9));
            System.setOut(new java.io.PrintStream(bytes, true));
            final String channel = channel();
            for (int i = 1; i <= 50; i++) {
                own.sessions(new Session[]{new Session(i, channel)});
                own.reconcile(i);
                assertEquals(1, own.readers().length);
                own.sessions(new Session[0]);
                own.reconcile(i);
            }
            assertEquals(bytes.toString(), LineBudget.LINES, bytes.toString().lines().count());
            bytes.reset();
            own.sessions(new Session[]{new Session(51, channel)});
            own.reconcile(10_000_000_001L);
            assertEquals("MARKET-DATA: opened the stream of session 51 [80 such lines left out before this one]",
                    bytes.toString().strip());
        } finally {
            System.setOut(out);
        }
    }

    /** The reserve holds the largest log the member itself opens later. */
    @Test
    public void theReserveIsTheMembersLargestLog() {
        final String[] names = {"transport.log.term.length", "transport.snapshot.term.length", "transport.term.length",
                "transport.journal.term.length"};
        final String[] before = new String[names.length];
        for (int i = 0; i < names.length; i++) {
            before[i] = System.getProperty(names[i]);
        }
        try {
            final long rest = 16 * 1024 * 1024 + 4096;
            for (int large = 0; large < names.length; large++) {
                for (int i = 0; i < names.length; i++) {
                    System.setProperty(names[i], i == large ? "8m" : "1m");
                }
                assertEquals(names[large], 3 * (8 << 20) + rest, MarketDataStreams.reserveBytes(true));
            }
            assertEquals("no journal, no replay of it", 3 * (1 << 20) + rest, MarketDataStreams.reserveBytes(false));
        } finally {
            for (int i = 0; i < names.length; i++) {
                if (before[i] == null) {
                    System.clearProperty(names[i]);
                } else {
                    System.setProperty(names[i], before[i]);
                }
            }
        }
    }

    /** The service thread closes it when the member stops, while its thread may wait for a driver that is not there. */
    @Test
    public void aStreamThreadThatHangsDoesNotHoldBackTheStop() throws Exception {
        final java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("no-driver");
        final MarketDataStreams own = new MarketDataStreams();
        own.start(dir.toString(), 0);
        own.lead(new Lead(3, 9));
        own.sessions(new Session[]{new Session(1, channel())});
        final Thread thread = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("market-data-streams") && inConnect(t)).findFirst().orElseGet(() -> {
                    final long end = System.nanoTime() + 5_000_000_000L;
                    while (System.nanoTime() < end) {
                        for (final Thread t : Thread.getAllStackTraces().keySet()) {
                            if (t.getName().equals("market-data-streams") && inConnect(t)) {
                                return t;
                            }
                        }
                    }
                    throw new AssertionError("the thread never waited for the driver");
                });
        final long start = System.nanoTime();
        own.close();
        final long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue("the thread did hang", thread.isAlive());
        assertTrue("took " + tookMs + " ms", tookMs < 1_000);
        thread.join(15_000);
        java.nio.file.Files.delete(dir);
    }

    private static boolean inConnect(final Thread thread) {
        for (final StackTraceElement frame : thread.getStackTrace()) {
            if (frame.getClassName().equals("io.aeron.Aeron") && frame.getMethodName().equals("connect")) {
                return true;
            }
        }
        return false;
    }

    /** The control of a refused offer: a reader that does not read fills its window, and the offer says so at once. */
    @Test
    public void anOfferToAReaderThatDoesNotReadIsRefusedWithoutWaiting() throws Exception {
        final String a = channel();
        try (Subscription subscription = aeron.addSubscription(a + "|rcv-wnd=4k", MarketDataStreams.STREAM_ID)) {
            streams.lead(new Lead(3, 9));
            streams.sessions(new Session[]{new Session(1, a)});
            await("connected", () -> streams.readersConnected() == 1);
            final UnsafeBuffer frame = new UnsafeBuffer(new byte[1_000]);
            int taken = 0;
            final long start = System.nanoTime();
            while (streams.readers()[0].offer(frame, 0, 1_000)) {
                assertTrue("a window of 4 KB took " + ++taken + " frames of 1 KB", taken < 10_000);
            }
            assertTrue("refused at once", System.nanoTime() - start < 2_000_000_000L);
            assertTrue(taken > 0);
        }
    }
}

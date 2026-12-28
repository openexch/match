// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.cluster.service.ClientSession;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static com.match.infrastructure.persistence.TifFrames.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** What a client can cause as often as it likes is counted and does not fill the log of the member. */
public class ClientLogLinesTest {

    private static String printed(final Runnable r) {
        final PrintStream out = System.out;
        final PrintStream err = System.err;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final PrintStream both = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        System.setOut(both);
        System.setErr(both);
        try {
            r.run();
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** Four makers of 1 on the side the taker takes from, and a cap of two matches an order. */
    private static Run ladder(final int takerSide) {
        final Run r = freshWith(config(2));
        for (int j = 0; j < 4; j++) {
            r.send(limit(1 + j, 0, 100 + j, 1 - takerSide, takerSide == BID ? 60_000 + j : 60_003 - j, 1, GTC));
        }
        return r;
    }

    private static void endsAtTheLimit(final Run r, final byte[] frame, final long count) {
        final String text = printed(() -> {
            final List<byte[]> f = r.send(frame);
            final CommandOutcomeDecoder o = outcome(f);
            assertEquals(CANCELLED, o.status());
            assertEquals(MATCH_LIMIT, o.reason());
            assertEquals(2, of(f, 1).size());
        });
        assertEquals("nothing is printed for it", "", text);
        assertEquals(count, r.engine().matchLimitCount());
    }

    @Test
    public void everyKindOfOrderThatEndsAtTheMatchLimitIsCountedAndNotPrinted() {
        for (final int side : new int[]{BID, ASK}) {
            final double far = side == BID ? 60_010 : 59_990;
            try (Run r = ladder(side)) {
                endsAtTheLimit(r, limit(9, 0, 200, side, far, 4, GTC), 1);
            }
            try (Run r = ladder(side)) {
                endsAtTheLimit(r, limit(9, 0, 200, side, far, 4, IOC), 1);
            }
            try (Run r = ladder(side)) {
                endsAtTheLimit(r, marketAt(9, 0, 200, side, fp(far), 4, side == BID ? 10_000_000 : 0, GTC), 1);
            }
            try (Run r = ladder(side)) {
                final long resting = appliedOrderId(r.send(limit(9, 0, 200, side, side == BID ? 59_000 : 61_000, 4, GTC)));
                assertEquals(0, r.engine().matchLimitCount());
                endsAtTheLimit(r, amendRaw(9, 1, 200, resting, side, far, 4, LIMIT, GTC, fp(4)), 1);
            }
        }
    }

    @Test
    public void whatDoesNotEndAtTheLimitIsNotCounted() {
        try (Run r = ladder(BID)) {
            final CommandOutcomeDecoder fok = outcome(r.send(limit(9, 0, 200, BID, 60_010, 4, FOK)));
            assertEquals("a FOK beyond the limit is refused before the book", FOK_UNFILLABLE, fok.reason());
            assertEquals(FILLED, outcome(r.send(limit(10, 0, 200, BID, 60_010, 2, GTC))).status());
            assertEquals(0, r.engine().matchLimitCount());
        }
    }

    /** A command from before the start is replayed: it was counted when it was new. */
    @Test
    public void aReplayedOrderIsNotCountedAgain() {
        try (Run r = ladder(BID)) {
            r.engine().countLimitsFrom(Long.MAX_VALUE);
            endsAtTheLimit(r, limit(9, 0, 200, BID, 60_010, 4, GTC), 0);
        }
    }

    @Test
    public void anOrderThatEndsAtTheLimitAllocatesNothing() {
        final com.sun.management.ThreadMXBean mx =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        final ArrayMatchingEngine book = new ArrayMatchingEngine(fp(100), fp(200), fp(1), 1024, 1);
        final long one = fp(1);
        final long two = fp(2);
        final long price = fp(150);
        final long budget = fp(100_000);
        book.addOrderNoMatch(1, 7, false, price, one);
        long id = 2;
        long allocated = -1;
        for (int round = 0; round < 12; round++) { // the last round is measured, the others warm it up
            final long before = mx.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < 10_000; i++) {
                book.addOrderNoMatch(id++, 7, false, price, one);
                book.processLimitOrderNoRest(id++, 8, true, price, two);
                if (!book.wasMatchLimitReached()) {
                    throw new AssertionError("limit order");
                }
                book.addOrderNoMatch(id++, 7, false, price, one);
                book.processMarketOrder(id++, 8, true, price, two, budget);
                if (!book.wasMatchLimitReached()) {
                    throw new AssertionError("market buy");
                }
            }
            allocated = mx.getCurrentThreadAllocatedBytes() - before;
        }
        assertTrue("20000 capped orders allocated " + allocated + " bytes", allocated < 20_000);
    }

    @Test
    public void aClientThatConnectsInALoopWritesABoundedNumberOfLines() {
        for (final TimeUnit unit : new TimeUnit[]{TimeUnit.MICROSECONDS, TimeUnit.MILLISECONDS}) {
            final MeStubCluster cluster = new MeStubCluster();
            cluster.unit = unit;
            final AppClusteredService s = MeStubCluster.attach(new AppClusteredService(), cluster);
            final long second = unit.convert(1, TimeUnit.SECONDS);
            final long start = 1_000 * second;
            final int[] id = {1};
            final Runnable connect = () -> {
                final ClientSession c = TestAuth.session(id[0]++, ClusterSessionClass.ADMIN);
                final long at = start + (id[0] > 1_001 ? 10 * second : 0);
                s.onSessionOpen(c, at);
                s.onSessionClose(c, at, CloseReason.CLIENT_ACTION);
            };
            final String flood = printed(() -> {
                for (int i = 0; i < 1_000; i++) {
                    connect.run();
                }
            });
            assertEquals(unit + ": " + flood, LineBudget.LINES, sessionLines(flood));
            final String later = printed(connect);
            assertEquals(unit + ": " + later, 2, sessionLines(later));
            assertTrue(later, later.contains("[" + (2_000 - LineBudget.LINES) + " such lines left out before this one]"));
        }
    }

    @Test
    public void aStormOfRefusedFramesWritesABoundedNumberOfLines() {
        try (Run r = freshWith(config(2))) {
            final SbeDemuxer d = new SbeDemuxer(r.engine());
            final org.agrona.concurrent.UnsafeBuffer tooShort = new org.agrona.concurrent.UnsafeBuffer(new byte[3]);
            final int storm = 1_000 * (LineBudget.LINES + 30);
            final String text = printed(() -> {
                for (int i = 0; i < storm; i++) {
                    d.dispatch(SbeDemuxer.CLASS_FORWARDER, 3L, tooShort, 0, tooShort.capacity(), 1);
                }
            });
            assertEquals(storm, d.decodeRejectCount());
            assertEquals("the first one and the budget", 1 + LineBudget.LINES, text.lines().count());
            r.engine().advanceLogTime(r.engine().logTime() + 10_000_000);
            assertEquals("a new window", 1, printed(() -> {
                for (int i = 0; i < 1_000; i++) {
                    d.dispatch(SbeDemuxer.CLASS_FORWARDER, 3L, tooShort, 0, tooShort.capacity(), 1);
                }
            }).lines().count());
        }
    }

    private static long sessionLines(final String text) {
        return text.lines().filter(l -> l.startsWith("New client session connected")
                || l.startsWith("Client session closed")).count();
    }
}

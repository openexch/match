// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.TestPorts;
import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.publisher.MarketDataAudience.Lead;
import com.match.domain.FixedPoint;
import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.marketdata.MarketDataStreams.Session;
import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** One market on real streams: a reader that stops reading, beside one that reads. */
public class SlowReaderTest {

    private static final long BASE = FixedPoint.fromDouble(100.0);
    private static final long TICK = FixedPoint.fromDouble(1.0);

    /** A strict reader: a delta that does not extend what it holds is a break. */
    private static final class StrictReader {
        final String channel = "aeron:udp?endpoint=localhost:" + TestPorts.port();
        final Subscription subscription;
        long version = -1;
        int snapshots;
        int deltas;
        int breaks;
        private final MessageHeaderDecoder header = new MessageHeaderDecoder();
        private final BookSnapshotDecoder snapshot = new BookSnapshotDecoder();
        private final BookDeltaDecoder delta = new BookDeltaDecoder();
        private final FragmentAssembler assembler = new FragmentAssembler((b, offset, length, h) -> {
            header.wrap(b, offset);
            if (header.templateId() == BookSnapshotDecoder.TEMPLATE_ID) {
                version = snapshot.wrapAndApplyHeader(b, offset, header).bookVersion();
                snapshots++;
            } else if (header.templateId() == BookDeltaDecoder.TEMPLATE_ID) {
                delta.wrapAndApplyHeader(b, offset, header);
                breaks += delta.fromVersion() == version ? 0 : 1;
                version = delta.bookVersion();
                deltas++;
            }
        });

        StrictReader(final Aeron aeron, final String own) {
            subscription = aeron.addSubscription(channel + own, MarketDataStreams.STREAM_ID);
        }

        void readAll() {
            while (subscription.poll(assembler, 256) > 0) {
                // until nothing is left
            }
        }
    }

    private static boolean run(final boolean snapshotAfterMiss) throws Exception {
        final MarketDataStreams streams = new MarketDataStreams();
        final ArrayMatchingEngine book = new ArrayMatchingEngine(BASE, BASE + 1_000 * TICK, TICK, 1_024);
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(io.aeron.CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            final StrictReader fast = new StrictReader(aeron, "");
            final StrictReader slow = new StrictReader(aeron, "|rcv-wnd=4k");
            streams.start(driver.aeronDirectoryName(), 0);
            streams.lead(new Lead(3, 9));
            streams.sessions(new Session[]{new Session(1, fast.channel), new Session(2, slow.channel)});
            final Runnable flush = MarketPublisherAccess.flushOf(book, streams, snapshotAfterMiss);
            for (final long end = System.nanoTime() + 10_000_000_000L; streams.readersConnected() < 2; Thread.sleep(5)) {
                assertTrue("two readers", System.nanoTime() < end);
            }
            long version = 0;
            final long start = System.nanoTime();
            int i = 0;
            int reading = 200; // changes the slow reader sees after it reads again
            for (; i < 20_000 && reading > 0; i++) {
                version += 64;
                book.setBookVersion(version);
                // a bid level comes, then an ask takes it
                book.processLimitOrder(version, 7, i % 2 == 0, BASE + (1 + i / 2 % 20) * TICK, FixedPoint.fromDouble(1.0));
                flush.run();
                java.util.concurrent.locks.LockSupport.parkNanos(50_000); // the fast one's driver keeps up
                fast.readAll();
                if (streams.counters().failedOffers.get() >= 20) {
                    slow.readAll();
                    reading--;
                }
            }
            assertTrue("the slow reader's window never filled", streams.counters().failedOffers.get() >= 20);
            for (final long end = System.nanoTime() + 10_000_000_000L;
                    fast.version != version || slow.version != version; Thread.sleep(1)) {
                if (System.nanoTime() > end) {
                    break;
                }
                flush.run();
                fast.readAll();
                slow.readAll();
            }
            assertEquals("the fast reader has every state", version, fast.version);
            assertTrue("and no full book beyond the first and one every 10 s: " + fast.snapshots,
                    fast.snapshots <= 1 + (System.nanoTime() - start) / 10_000_000_000L);
            assertEquals(0, fast.breaks);
            assertEquals(version, slow.version);
            assertEquals("a miss is followed by a full book", snapshotAfterMiss, slow.snapshots > 1);
            return slow.breaks == 0;
        } finally {
            streams.close();
        }
    }

    @Test
    public void aReaderThatStopsReadingGetsAFullBookAndTheOtherMissesNothing() throws Exception {
        assertTrue("the slow reader was sent a delta it cannot use", run(true));
    }

    /** The same script with the rule off: the strict reader finds the hole. */
    @Test
    public void controlAForgottenMissBreaksTheSlowReader() throws Exception {
        assertEquals(false, run(false));
    }
}

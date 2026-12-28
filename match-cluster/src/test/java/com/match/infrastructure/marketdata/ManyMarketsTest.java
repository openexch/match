// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.TestPorts;
import com.match.application.engine.Engine;
import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.publisher.MarketDataAudience.Lead;
import com.match.infrastructure.TransportConfig;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** As many markets as an exchange can have, with full books, on real streams. */
public class ManyMarketsTest {

    private static final int MARKETS = 64;
    private static final long TICK = 100_000_000L;

    /** Four readers connect at once: each gets the full book of every market, the last ones included. */
    @Test
    public void everyNewReaderGetsEveryMarket() throws Exception {
        final String dir = CommonContext.generateRandomDirName();
        final AtomicBoolean stop = new AtomicBoolean();
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir)
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(dir));
             MarketDataStreams streams = new MarketDataStreams();
             MarketDataPublisher publisher = new MarketDataPublisher(streams, TransportConfig.IdleMode.SLEEP)) {
            streams.start(dir, 0);
            for (int m = 1; m <= MARKETS; m++) {
                final ArrayMatchingEngine book = new ArrayMatchingEngine(TICK, 1_000 * TICK, TICK, 256);
                for (int i = 0; i < 20; i++) {
                    book.addOrderNoMatch(2 * i + 1, 1, true, (100 - i) * TICK, 5);
                    book.addOrderNoMatch(2 * i + 2, 1, false, (200 + i) * TICK, 5);
                }
                book.setBookVersion(m);
                publisher.add(new MarketPublisher(m, book, Engine.deferredUntilConfig().versions(), streams));
            }
            final Thread service = new Thread(() -> {
                while (!stop.get()) {
                    if (publisher.fillOne() == 0) {
                        Thread.onSpinWait();
                    }
                }
            });
            service.start();
            publisher.start();
            streams.lead(new Lead(3, 9));

            final int readers = 4;
            final List<Subscription> subscriptions = new ArrayList<>();
            final List<TreeSet<Integer>> got = new ArrayList<>();
            final MarketDataStreams.Session[] sessions = new MarketDataStreams.Session[readers];
            for (int i = 0; i < readers; i++) {
                final String channel = "aeron:udp?endpoint=localhost:" + TestPorts.port();
                subscriptions.add(aeron.addSubscription(channel, MarketDataStreams.STREAM_ID));
                got.add(new TreeSet<>());
                sessions[i] = new MarketDataStreams.Session(i + 1, channel);
            }
            streams.sessions(sessions);
            final MessageHeaderDecoder header = new MessageHeaderDecoder();
            final BookSnapshotDecoder snapshot = new BookSnapshotDecoder();
            final List<FragmentAssembler> handlers = new ArrayList<>();
            for (final TreeSet<Integer> markets : got) {
                handlers.add(new FragmentAssembler((buffer, offset, length, h) -> {
                    header.wrap(buffer, offset);
                    if (header.templateId() == BookSnapshotDecoder.TEMPLATE_ID) {
                        snapshot.wrapAndApplyHeader(buffer, offset, header);
                        assertEquals(20, snapshot.bids().count());
                        markets.add(snapshot.marketId());
                    }
                }));
            }
            long connectedNs = 0;
            final long end = System.nanoTime() + 5_000_000_000L; // well before the periodic full books
            while (got.stream().anyMatch(markets -> markets.size() < MARKETS)) {
                for (int i = 0; i < readers; i++) {
                    subscriptions.get(i).poll(handlers.get(i), 64);
                }
                if (connectedNs == 0 && streams.readersConnected() == readers) {
                    connectedNs = System.nanoTime();
                }
                assertTrue("only " + got, System.nanoTime() < end);
            }
            System.out.println("MANY-MARKETS all " + readers + " readers complete "
                    + (System.nanoTime() - connectedNs) / 1_000_000 + " ms after the last one connected, "
                    + streams.counters().failedOffers.get() + " offers not taken");
            stop.set(true);
            service.join();
        } finally {
            stop.set(true);
        }
    }
}

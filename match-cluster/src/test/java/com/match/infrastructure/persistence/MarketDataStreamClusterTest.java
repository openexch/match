// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.LastTradeDecoder;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.addMarket;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.BehaviourTwoLog.prepareMarket;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.createOn;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The market data stream on real members: who gets it, and what a reader holds after each thing that can go wrong. */
public class MarketDataStreamClusterTest {

    private static final int PORT_BASE = 22_500;

    /** A client process: a cluster session and the market data stream on the same address. */
    private static final class Client implements AutoCloseable {
        final MarketDataReader reader;
        final AeronCluster session;
        boolean reads = true;

        Client(final MeClusterHarness h, final ClusterSessionClass sessionClass, final MarketDataReader reader)
                throws Exception {
            this.reader = reader;
            this.session = h.connect(TestAuth.credentials(sessionClass), (s, t, b, o, l, x) -> { }, 60_000,
                    reader.channel);
        }

        void poll() {
            session.pollEgress();
            session.sendKeepAlive();
            if (reads) {
                reader.poll();
            }
        }

        /** The process dies: no session close reaches the cluster. */
        void crash() {
            session.context().aeron().close();
            reader.close();
        }

        @Override
        public void close() {
            org.agrona.CloseHelper.quietCloseAll(session, reader);
        }
    }

    private final List<Client> clients = new ArrayList<>();
    private long nextId = 1;

    /** Before the harness closes their media driver, or a failed test ends in Aeron's exit of this JVM. */
    private void closeClients() {
        clients.forEach(Client::close);
        clients.clear();
    }

    private void await(final String what, final BooleanSupplier done) throws InterruptedException {
        final long end = System.nanoTime() + 30_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue(what + ": " + clients.stream().map(c -> c.reader.frames.size() + " frames, the last "
                    + c.reader.frames.subList(Math.max(0, c.reader.frames.size() - 3), c.reader.frames.size())).toList(),
                    System.nanoTime() < end);
            clients.forEach(Client::poll);
            Thread.sleep(1);
        }
    }

    private static void offer(final AeronCluster client, final byte[] frame) {
        assertTrue(MeClusterHarness.offer(client, frame, 20_000) > 0);
    }

    private void bid(final Client from, final int market, final double price) {
        final long id = nextId++;
        offer(from.session, createOn(market, id, 0, 100, 0, price, 1));
    }

    private static long version(final MeClusterHarness.Member m, final int market) {
        final var book = m.engine().getEngine(market);
        return book == null ? 0 : book.getBookVersion();
    }

    /** {@code client} holds the state of the leader after everything offered so far. */
    private void awaitBook(final String what, final MeClusterHarness.Member leader, final Client client, final int market,
                           final long above) throws InterruptedException {
        await(what, () -> version(leader, market) > above
                && client.reader.bookVersion(market) == version(leader, market));
        assertEquals(what, List.of(), MarketDataReader.breaks(client.reader.frames));
    }

    private static void genesis(final MeClusterHarness h, final long genesisId) throws InterruptedException {
        try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
            offer(admin, engineConfig(1, 2, genesisId, 15, 1_000));
            assertTrue(MeClusterHarness.await(admin,
                    () -> Arrays.stream(h.members).allMatch(m -> m.engine().configured()), 20_000));
        }
    }

    private Client client(final MeClusterHarness h, final ClusterSessionClass c, final MarketDataReader r) throws Exception {
        final Client client = new Client(h, c, r);
        clients.add(client);
        return client;
    }

    @Test
    public void aReaderHoldsTheRightBookThroughEverything() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "market-data-stream");
             AutoCloseable last = this::closeClients) {
            h.startAll();
            final MeClusterHarness.Member first = h.awaitLeader(null, 30_000);
            genesis(h, G);
            final Client a = client(h, ClusterSessionClass.FORWARDER, new MarketDataReader(h.clientDirectory()));
            bid(a, 1, 59_000);
            awaitBook("the first order", first, a, 1, 0);
            assertTrue(a.reader.frames.get(0).template() == BookSnapshotDecoder.TEMPLATE_ID);
            assertTrue(a.reader.frames.stream().allMatch(f -> f.meEpoch() == G && f.version() == 15));

            // A second reader joins; an ADMIN session gets no stream; followers have none.
            final Client b = client(h, ClusterSessionClass.GATEWAY, new MarketDataReader(h.clientDirectory()));
            final Client admin = client(h, ClusterSessionClass.ADMIN, new MarketDataReader(h.clientDirectory()));
            awaitBook("a reader that joins later, without a new order", first, b, 1, 0);
            assertFalse("no stream for an ADMIN session", admin.reader.isConnected());
            for (final MeClusterHarness.Member m : h.members) {
                assertEquals("streams of member " + m.id, m == first ? 2 : 0,
                        m.service.marketDataStreams().readers().length);
            }

            // A market is listed while they read.
            offer(admin.session, prepareMarket(addMarket(G, 1, 2, "NEW")));
            await("prepared", () -> first.metrics().contains("\nmatch_listing_prepared_market 2\n"));
            offer(admin.session, addMarket(G, 1, 2, "NEW"));
            await("listed", () -> first.engine().getEngine(2) != null); // another session's order may overtake it
            bid(a, 2, 59_000);
            awaitBook("the new market", first, a, 2, 0);
            awaitBook("the new market", first, b, 2, 0);

            // A trade.
            offer(a.session, createOn(1, nextId++, 0, 101, 1, 59_000, 1));
            await("the last trade", () -> clients.stream().filter(c -> c != admin)
                    .allMatch(c -> c.reader.of(LastTradeDecoder.TEMPLATE_ID, 1).size() > 0));

            // The reader's process dies and comes back on its address before its former session has timed out.
            final String address = b.reader.channel;
            clients.remove(b);
            b.crash();
            final Client b2 = client(h, ClusterSessionClass.GATEWAY, new MarketDataReader(h.clientDirectory(), address));
            awaitBook("a reader that restarted", first, b2, 1, 0);
            assertEquals("and the last trade with the book", 1, b2.reader.of(LastTradeDecoder.TEMPLATE_ID, 1).size());

            // Another leader. The sessions stay, their streams come from the new one, under its term.
            final long oldTerm = first.service.marketDataStreams().lead().leadershipTermId();
            first.close();
            final MeClusterHarness.Member second = h.awaitLeader(first, 30_000);
            final long atChange = version(second, 1);
            await("the readers get the new term", () -> List.of(a, b2).stream().allMatch(
                    c -> c.reader.frames.get(c.reader.frames.size() - 1).term() > oldTerm));
            bid(a, 1, 56_000);
            for (final Client c : List.of(a, b2)) {
                awaitBook("after the leader change", second, c, 1, atChange);
                long term = 0;
                long bookTerm = 0;
                for (final MarketDataReader.Frame f : c.reader.frames) {
                    assertTrue("the terms only rise", f.term() >= term);
                    term = f.term();
                    if (f.template() == LastTradeDecoder.TEMPLATE_ID) {
                        continue; // it goes before its book
                    }
                    if (term > bookTerm) {
                        assertEquals("the books of a term start with a full one", BookSnapshotDecoder.TEMPLATE_ID,
                                f.template());
                    }
                    bookTerm = term;
                }
            }
            first.start();
            assertTrue(h.awaitJoined(first, second, a.session, 30_000));
            assertEquals("a member that came back as a follower has no stream", 0,
                    first.service.marketDataStreams().readers().length);
        }
    }

    /** The whole cluster stops and starts; then a new exchange with another epoch takes its place on the same ports. */
    @Test
    public void aRestartOfEveryMemberAndANewExchange() throws Exception {
        final String[] address = new String[1];
        final List<MarketDataReader.Frame> frames = new ArrayList<>();
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "market-data-restart");
             AutoCloseable last = this::closeClients) {
            h.startAll();
            MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            genesis(h, G);
            final Client a = client(h, ClusterSessionClass.FORWARDER, new MarketDataReader(h.clientDirectory()));
            address[0] = a.reader.channel;
            bid(a, 1, 59_000);
            awaitBook("before", leader, a, 1, 0);
            final long version = version(leader, 1);
            final long term = leader.service.marketDataStreams().lead().leadershipTermId();
            closeClients();
            for (final MeClusterHarness.Member m : h.members) {
                m.close();
            }
            for (final MeClusterHarness.Member m : h.members) {
                m.start();
            }
            leader = h.awaitLeader(null, 60_000);
            final Client again = client(h, ClusterSessionClass.FORWARDER,
                    new MarketDataReader(h.clientDirectory(), address[0]));
            awaitBook("the book of the log, without a new order", leader, again, 1, 0);
            assertEquals("the same version", version, again.reader.bookVersion(1));
            assertTrue("a later term", again.reader.frames.get(0).term() > term);
        }
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "market-data-regenesis");
             AutoCloseable last = this::closeClients) {
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            final Client a = client(h, ClusterSessionClass.FORWARDER,
                    new MarketDataReader(h.clientDirectory(), address[0]));
            await("connected before the genesis", a.reader::isConnected);
            for (int i = 0; i < 300; i++) {
                a.poll();
                Thread.sleep(1);
            }
            assertEquals("no epoch, no frame", List.of(), a.reader.frames);
            genesis(h, G + 1);
            bid(a, 1, 59_000);
            awaitBook("the new exchange", leader, a, 1, 0);
            assertTrue(a.reader.frames.stream().allMatch(f -> f.meEpoch() == G + 1));
        }
    }

    /** One order a second, offered to received: the bound is far above a loaded machine and far below the former timer. */
    @Test
    public void aBookChangeInAQuietMarketWaitsForNoTimer() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "market-data-quiet");
             AutoCloseable last = this::closeClients) {
            h.startAll();
            h.awaitLeader(null, 30_000);
            genesis(h, G);
            final Client a = client(h, ClusterSessionClass.FORWARDER, new MarketDataReader(h.clientDirectory()));
            bid(a, 1, 59_000);
            await("the first book", () -> a.reader.bookVersion(1) > 0);
            final int orders = 20;
            final double[] ms = new double[orders];
            for (int i = 0; i < orders; i++) {
                final long next = System.nanoTime() + 1_000_000_000L + i * 7_000_000L; // against any fixed grid
                while (System.nanoTime() < next) {
                    a.poll();
                    Thread.sleep(1);
                }
                final long before = a.reader.bookVersion(1);
                final long start = System.nanoTime();
                bid(a, 1, 58_000 + i); // each better than the last: always among the levels a reader sees
                while (a.reader.bookVersion(1) == before) {
                    a.poll();
                    Thread.onSpinWait();
                    assertTrue(System.nanoTime() - start < 5_000_000_000L);
                }
                ms[i] = (a.reader.frames.get(a.reader.frames.size() - 1).receivedNs() - start) / 1e6;
            }
            Arrays.sort(ms);
            System.out.printf("QUIET-MARKET offer to received, 1 order/s, n=%d: p50 %.1f ms, max %.1f ms%n", orders,
                    ms[orders / 2], ms[orders - 1]);
            assertTrue("p50 " + ms[orders / 2] + " ms", ms[orders / 2] < 60);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.application.engine.EngineConfigStateMachine.Listing;
import com.match.infrastructure.mejournal.generated.MarketAddedDecoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.G2;
import static com.match.application.engine.BehaviourTwoHarness.journalSeqOf;
import static com.match.application.engine.BehaviourTwoHarness.record3;
import static com.match.application.engine.BehaviourTwoHarness.record5;
import static com.match.application.engine.BehaviourTwoHarness.record6;
import static com.match.application.engine.BehaviourTwoHarness.templateId;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.createOn;
import static org.junit.Assert.*;

/** One AddMarket through the demuxer, the state machine, the engine, the journal and the snapshot. */
public class AddMarketTest {

    private static final long P = 128L;

    private static Entry at(byte[] frame, int i) {
        return new Entry(frame, 64L + P * i, 1_000L + i);
    }

    /** Without market data. */
    private static Replica viewless(Engine engine) {
        return new Replica(engine, BehaviourTwoHarness.Shape.VIEWLESS);
    }

    private static Replica withGenesis() {
        final Replica r = new Replica();
        assertEquals(1, r.apply(at(engineConfig(5, 2, G, 15, 1_000), 0)).size());
        return r;
    }

    /** The command got {@code expected}, wrote no record and left the replicated state as it was. */
    private static void assertChangesNothing(Replica r, Listing expected, byte[] command) {
        final byte[] before = r.snapshot();
        final EngineConfigState config = r.h.engine.getEngineConfig();
        final int answers = r.h.listings.size();
        final long time = r.h.engine.advanceLogTime(0);
        r.h.engine.setCurrentLogPosition(6_400);
        r.demuxer.dispatchTrusted(new UnsafeBuffer(command), 0, command.length, time);
        assertEquals("no record", 0, r.h.drain().size());
        assertEquals(answers + 1, r.h.listings.size());
        assertEquals(expected, r.h.listings.get(answers));
        assertSame(config, r.h.engine.getEngineConfig());
        assertArrayEquals(before, r.snapshot());
        assertEquals("the member goes on", 0, r.h.failFast.get());
    }

    // ---- the table ----

    @Test
    public void row1BeforeAGenesisOrForAnotherOneIsRejected() {
        try (Replica r = new Replica()) {
            assertChangesNothing(r, Listing.REJECTED, addMarket(G, 0, 1, "NEW"));
            assertTrue("a genesis is still possible", r.h.engine.isVirgin());
            r.apply(at(engineConfig(5, 2, G, 15, 1_000), 0));
            assertChangesNothing(r, Listing.REJECTED, addMarket(G2, 5, 2, "NEW"));
            // the identical row of another genesis is no duplicate
            assertChangesNothing(r, Listing.REJECTED, addMarket(G2, 5, 1, "BTC-USD"));
            assertEquals(3, r.h.sm.listingRejectCount());
        }
    }

    @Test
    public void row2ARecordedRowIsADuplicateAtEveryExpectedVersion() {
        try (Replica r = withGenesis()) {
            assertChangesNothing(r, Listing.DUPLICATE, addMarket(G, 5, 1, "BTC-USD"));
            r.apply(at(addMarket(G, 5, 2, "NEW"), 1));
            assertChangesNothing(r, Listing.DUPLICATE, addMarket(G, 5, 2, "NEW")); // the same command again
            assertChangesNothing(r, Listing.DUPLICATE, addMarket(G, 6, 2, "NEW"));
            assertEquals(3, r.h.sm.listingDuplicateCount());
        }
    }

    @Test
    public void row3AnotherExpectedVersionIsStale() {
        try (Replica r = withGenesis()) {
            assertChangesNothing(r, Listing.STALE, addMarket(G, 4, 2, "NEW"));
            assertChangesNothing(r, Listing.STALE, addMarket(G, 6, 2, "NEW"));
            // stale goes before the judgement of the row: an unusable row, and another row under a recorded id
            assertChangesNothing(r, Listing.STALE, addMarket(G, 4, 9, "NEW"));
            assertChangesNothing(r, Listing.STALE, addMarket(G, 4, 1, "OTHER"));
            assertEquals(4, r.h.sm.listingStaleCount());
        }
    }

    @Test
    public void row4ARowThatMayNotBeListedIsRejected() {
        try (Replica r = withGenesis()) {
            for (byte[] command : new byte[][]{
                    addMarket(G, 5, 3, "NEW"), addMarket(G, 5, 0, "NEW"), addMarket(G, 5, 1, "NEW"),
                    addMarket(G, 5, 2, "BTC-USD"), addMarket(G, 5, 2, ""),
                    addMarket(G, 5, 2, "NEW", 10, 100, 0), addMarket(G, 5, 2, "NEW", 100, 100, 1)}) {
                assertChangesNothing(r, Listing.REJECTED, command);
            }
            assertEquals(7, r.h.sm.listingRejectCount());
        }
    }

    /** Behaviour 2 lists 64 markets. The switch to behaviour 3, at the same ceiling, makes room up to 500. */
    @Test
    public void row4TheLimitIsTheOneOfTheRecordedBehaviour() {
        try (Replica r = viewless(com.match.application.engine.NextBuild.inTermOf(Engine.deferredUntilConfig(), 32L, 1))) {
            r.apply(at(engineConfig(5, 2, G, 15, 1_000), 0));
            fill(r, 64);
            assertChangesNothing(r, Listing.REJECTED, addMarket(G, 68, 65, "M65"));
            toBehaviour3(r);
            fill(r, 500);
            assertEquals(500, r.h.engine.getEngines().size());
            final long now = r.h.engine.getEngineConfig().configVersion;
            assertChangesNothing(r, Listing.REJECTED, addMarket(G, now, 501, "M501"));
        }
    }

    /** Lists markets until there are {@code markets} of them. */
    private static void fill(final Replica r, final int markets) {
        for (int id = r.h.engine.getEngineConfig().markets.length + 1; id <= markets; id++) {
            list(r, id);
        }
    }

    private static void list(final Replica r, final int id) {
        r.apply(at(addMarket(G, r.h.engine.getEngineConfig().configVersion, id, "M" + id), id));
        assertEquals(Listing.ACCEPTED, r.h.listings.get(r.h.listings.size() - 1));
    }

    private static void toBehaviour3(final Replica r) {
        final var recorded = r.h.engine.getEngineConfig();
        assertEquals(com.match.application.engine.EngineConfigStateMachine.Decision.SWITCH,
                r.h.apply(recorded.withVersions(recorded.configVersion + 1, 3, 15), 64L + P * 64 + 32));
    }

    @Test
    public void row5AnAcceptedRowIsRecordedWithItsBookAndJournaled() {
        try (Replica r = new Replica()) {
            r.apply(at(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1), 0));
            final EngineConfigState before = r.h.engine.getEngineConfig();
            final var book = r.h.engine.getEngine(1);

            final List<byte[]> frames = r.apply(at(addMarket(G, 5, 2, "NEW", 100, 900, 10), 3));

            assertEquals(List.of(Listing.ACCEPTED), r.h.listings);
            final EngineConfigState after = r.h.engine.getEngineConfig();
            assertEquals(6, after.configVersion);
            assertEquals(2, after.markets.length);
            assertSame("the existing row is not touched", before.markets[0], after.markets[0]);
            assertSame("nor is its book", book, r.h.engine.getEngine(1));
            assertEquals("{marketId=2 symbol=NEW minPrice=100 maxPrice=900 tickSize=10}", after.markets[1].toString());
            assertEquals(before.impl, after.impl);
            assertEquals(before.bookCapacity, after.bookCapacity);
            assertEquals(before.maxMatchesPerOrder, after.maxMatchesPerOrder);
            assertEquals(before.maxOrdersPerLevel, after.maxOrdersPerLevel);
            assertEquals(before.behaviorVersion, after.behaviorVersion);
            assertEquals(before.commandLedgerCapacity, after.commandLedgerCapacity);
            assertEquals(before.genesisId, after.genesisId);
            assertEquals(before.maxWireVersion, after.maxWireVersion);
            assertEquals(book.getClass(), r.h.engine.getEngine(2).getClass());
            assertNotEquals(before.canonicalHash(), after.canonicalHash());

            assertEquals("exactly one record", 1, frames.size());
            final byte[] f = frames.get(0);
            assertEquals(80, f.length);
            assertEquals(MarketAddedDecoder.TEMPLATE_ID, templateId(f));
            final MarketAddedDecoder d = record6(f);
            assertEquals("the next seq after the genesis", 2, d.journalSeq());
            assertEquals(G, d.meEpoch());
            assertEquals("the entry's position", 64L + P * 3, d.egressSeq());
            assertEquals("the new version", 6, d.configVersion());
            assertEquals(2, d.marketId());
            assertEquals("NEW", d.symbol());
            assertEquals(100, d.minPrice());
            assertEquals(900, d.maxPrice());
            assertEquals(10, d.tickSize());
            assertEquals("journal version 3", 3, new UnsafeBuffer(f).getShort(6));
        }
    }

    // ---- who may send it, and with what ----

    @Test
    public void onlyAnAdminSessionMaySendIt() {
        try (Replica r = withGenesis()) {
            final byte[] c = addMarket(G, 5, 2, "NEW");
            final byte[] before = r.snapshot();
            for (int cls : new int[]{0, 1, 2, 3, 5, 6, 7}) {
                r.demuxer.dispatch(cls, new UnsafeBuffer(c), 0, c.length, 1_000);
            }
            assertEquals(7, r.demuxer.unauthorizedRejectCount());
            assertTrue(r.h.listings.isEmpty());
            assertArrayEquals(before, r.snapshot());
            r.demuxer.dispatch(SbeDemuxer.CLASS_ADMIN, new UnsafeBuffer(c), 0, c.length, 1_000);
            assertEquals(List.of(Listing.ACCEPTED), r.h.listings);
        }
    }

    @Test
    public void aFrameOfAnotherLengthOrVersionIsDropped() {
        try (Replica r = withGenesis()) {
            final byte[] c = addMarket(G, 5, 2, "NEW");
            for (byte[] bad : new byte[][]{Arrays.copyOf(c, c.length - 1), Arrays.copyOf(c, c.length + 1),
                    withHeaderVersion(c, 13), withHeaderVersion(c, 16)}) {
                r.demuxer.dispatchTrusted(new UnsafeBuffer(bad), 0, bad.length, 1_000);
            }
            assertTrue(r.h.listings.isEmpty());
            assertEquals(1, r.h.engine.getEngineConfig().markets.length);
        }
    }

    // ---- orders ----

    /** Refused as an unknown market until the listing's entry, served from the next one on. */
    @Test
    public void anOrderForTheMarketIsRefusedUntilItIsAdded() {
        try (Replica r = withGenesis(); Replica never = withGenesis()) {
            final byte[] early = createOn(2, 11, 0, 100, 0, 59_000, 1);
            final List<byte[]> refused = r.apply(at(early, 1));
            assertFramesEqual("as in an engine that never lists", never.apply(at(early, 1)), refused);
            assertEquals(1, refused.size());
            assertEquals("no order", 0, record3(refused.get(0)).orderId());

            r.apply(at(addMarket(G, 5, 2, "NEW"), 2));
            final List<byte[]> rested = r.apply(at(createOn(2, 12, 0, 100, 0, 59_000, 1), 3));
            assertEquals(1, rested.size());
            assertTrue(record3(rested.get(0)).orderId() > 0);
            assertEquals(1, r.h.engine.getEngine(2).getBidOrders().length / 4);
            final List<byte[]> crossed = r.apply(at(createOn(2, 13, 0, 101, 1, 59_000, 1), 4));
            assertEquals("a trade in the new market", 1, BehaviourTwoHarness.ofTemplate(crossed, 1).size());
            assertTrue(r.h.engine.getEngine(1).isBidEmpty());
        }
    }

    /**
     * A mixed log with a listing at {@code listing}; {@code rejected} puts a refused listing there instead, so every
     * other entry keeps its position.
     */
    private static List<Entry> mixed(boolean rejected) {
        final List<byte[]> f = new ArrayList<>();
        f.add(engineConfigWith(5, 2, G, 15, 1_000, false, 4096, 100, 0, 1, 2));
        for (int i = 0; i < 40; i++) {
            if (i == 20) {
                f.add(rejected ? addMarket(G, 5, 9, "NEW") : addMarket(G, 5, 3, "NEW", fp(58_000), fp(61_000), fp(1)));
            }
            f.add(createOn(1 + i % 2, 1_000 + i, 0, 100 + i % 5, i / 2 % 2, 59_000 + i % 3, 1 + i % 3));
        }
        return positioned(f);
    }

    private static long fp(double v) {
        return com.match.domain.FixedPoint.fromDouble(v);
    }

    /** The existing markets give the same records with and without the listing, but for the journalSeq it took. */
    @Test
    public void ordersInTheExistingMarketsKeepTheirResults() {
        try (Replica listed = new Replica(); Replica control = new Replica()) {
            final List<byte[]> a = listed.apply(mixed(false), 0, 42);
            final List<byte[]> b = control.apply(mixed(true), 0, 42);
            assertEquals(List.of(Listing.ACCEPTED), listed.h.listings);
            assertEquals(List.of(Listing.REJECTED), control.h.listings);
            int shift = 0;
            for (int i = 0; i < b.size(); i++) {
                if (templateId(a.get(i + shift)) == 6) {
                    shift++;
                }
                final byte[] got = a.get(i + shift).clone();
                assertEquals("dense", i + shift + 1, journalSeqOf(got));
                new UnsafeBuffer(got).putLong(8, journalSeqOf(b.get(i)));
                assertArrayEquals("record " + i, b.get(i), got);
            }
            assertEquals("one record more", b.size() + 1, a.size());
            assertEquals(1, shift);
            assertTrue("trades on both sides of it", BehaviourTwoHarness.ofTemplate(b, 1).size() > 10);
            for (int market = 1; market <= 2; market++) {
                assertArrayEquals(control.h.engine.getEngine(market).getBidOrders(),
                        listed.h.engine.getEngine(market).getBidOrders());
                assertArrayEquals(control.h.engine.getEngine(market).getAskOrders(),
                        listed.h.engine.getEngine(market).getAskOrders());
            }
        }
    }

    // ---- replay and snapshots ----

    /** The live member, a replay, and a restore at EVERY entry plus the tail: the same records and image. */
    @Test
    public void replayAndEverySnapshotPlusTailGiveTheLiveBytes() {
        final List<Entry> log = new ArrayList<>(mixed(false));
        int n = log.size();
        for (byte[] f : List.of(createOn(3, 2_001, 0, 100, 0, 59_000, 3), createOn(3, 2_002, 0, 101, 1, 59_000, 1),
                addMarket(G, 6, 4, "FOUR", fp(58_000), fp(61_000), fp(1)), addMarket(G, 6, 5, "STALE"),
                createOn(4, 2_003, 0, 100, 1, 59_500, 2), create(2_004, 0, 100, 0, 59_000, 1))) {
            log.add(at(f, n++));
        }
        try (Replica live = new Replica(); Replica replay = new Replica()) {
            final List<List<byte[]>> records = new ArrayList<>();
            final List<byte[]> images = new ArrayList<>();
            for (Entry e : log) {
                records.add(live.apply(e));
                images.add(live.h.engine.configured() ? live.snapshot() : null);
            }
            assertEquals(4, live.h.engine.getEngines().size());
            final byte[] last = images.get(n - 1);
            for (int i = 0; i < n; i++) {
                assertFramesEqual("replayed entry " + i, records.get(i), replay.apply(log.get(i)));
            }
            assertArrayEquals("replayed image", last, replay.snapshot());
            for (int cut = 0; cut < n; cut++) {
                try (Replica restored = Replica.restoredFrom(images.get(cut))) {
                    assertArrayEquals("restored image at " + cut, images.get(cut), restored.snapshot());
                    for (int i = cut + 1; i < n; i++) {
                        assertFramesEqual("cut " + cut + " entry " + i, records.get(i), restored.apply(log.get(i)));
                    }
                    assertArrayEquals("image after the tail from " + cut, last, restored.snapshot());
                }
            }
        }
    }

    /** Whatever the shape of the node (journal off, no rings, no sink), the replicated state is the same. */
    @Test
    public void everyNodeShapeRecordsTheSameState() {
        byte[] expected = null;
        for (BehaviourTwoHarness.Shape shape : BehaviourTwoHarness.Shape.values()) {
            try (Replica r = new Replica(Engine.deferredUntilConfig(), shape)) {
                r.apply(mixed(false), 0, 42);
                expected = expected == null ? r.snapshot() : expected;
                assertArrayEquals(shape.name(), expected, r.snapshot());
                assertEquals(shape.name(), shape == BehaviourTwoHarness.Shape.DARK ? 1 : 0,
                        r.h.publisher.getDarkMarketAddedCount());
            }
        }
    }

    /**
     * The books are written in the order of the engines table. At every size up to the limit, an engine that listed
     * its markets one by one writes the bytes of one restored from them, which put them all at once.
     */
    @Test
    public void theImageDoesNotDependOnHowTheMarketsCame() {
        try (Replica r = viewless(com.match.application.engine.NextBuild.inTermOf(Engine.deferredUntilConfig(), 32L, 1))) {
            r.apply(at(engineConfig(5, 2, G, 15, 1_000), 0));
            for (int id = 2; id <= 500; id++) {
                if (id == 65) {
                    toBehaviour3(r);
                }
                list(r, id);
                r.apply(at(createOn(id, 5_000 + id, 0, 100, 0, 59_000, 1), 1_000 + id));
                if (id > 66 && id % 50 != 0) {
                    continue; // (past the old limit every 50th size, the whole image each time)
                }
                final byte[] image = r.snapshot();
                final Engine restored = Engine.deferredUntilConfig();
                SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, restored);
                try (Replica other = viewless(restored)) {
                    assertArrayEquals(id + " markets", image, other.snapshot());
                }
            }
        }
    }

    // ---- with EngineConfig ----

    @Test
    public void anEngineConfigAfterAListingMustNameTheAddedMarket() {
        try (Replica r = new Replica()) {
            r.apply(at(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1), 0));
            r.apply(at(addMarket(G, 5, 2, "M2"), 1)); // the row engineConfigWith gives market 2
            assertEquals(0, r.apply(at(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1), 2)).size());
            assertEquals(0, r.apply(at(engineConfigWith(7, 2, G, 15, 1_000, false, 80, 100, 0, 1), 3)).size());
            assertEquals(0, r.apply(at(engineConfigWith(7, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2, 3), 4)).size());
            final List<byte[]> bump = r.apply(at(engineConfigWith(7, 2, G, 15, 1_000, false, 80, 100, 0, 1, 2), 5));
            assertEquals(List.of(Decision.FRESH, Decision.STALE, Decision.REJECTED_CHANGE, Decision.REJECTED_CHANGE,
                    Decision.BUMP), r.h.decisions);
            assertEquals(1, bump.size());
            assertEquals(7, record5(bump.get(0)).configVersion());
            assertEquals(2, r.h.engine.getEngineConfig().markets.length);
        }
    }

    // ---- failures ----

    /** A book this member's heap cannot hold: it stops with nothing changed and nothing journaled. */
    @Test
    public void aMemberThatCannotBuildTheBookStopsBeforeItRecordsAnything() {
        final int capacity = 2_000_000_000; // the first array of a book is 16 GB
        org.junit.Assume.assumeTrue(Runtime.getRuntime().maxMemory() < 8L * capacity);
        try (Replica r = new Replica()) {
            r.apply(at(engineConfigWith(5, 2, G, 15, 1_000, false, 80, 100, 0, 1), 0));
            final EngineConfigState c0 = r.h.engine.getEngineConfig();
            com.match.application.engine.TestEngines.recordConfig(r.h.engine, EngineConfigState.of(c0.configVersion, c0.impl,
                    capacity, c0.maxMatchesPerOrder, 0, c0.markets, c0.behaviorVersion, c0.commandLedgerCapacity,
                    c0.genesisId, c0.maxWireVersion));
            final byte[] before = r.snapshot();
            final byte[] c = addMarket(G, 5, 2, "NEW");
            assertThrows(OutOfMemoryError.class, () ->
                    r.demuxer.dispatchTrusted(new UnsafeBuffer(c), 0, c.length, 1_000));
            assertEquals(1, r.demuxer.applyErrorCount());
            assertTrue("never an answer", r.h.listings.isEmpty());
            assertEquals(0, r.h.drain().size());
            assertArrayEquals(before, r.snapshot());
            assertThrows("nothing is applied after it", IllegalStateException.class, () ->
                    r.demuxer.dispatchTrusted(new UnsafeBuffer(c), 0, c.length, 1_000));
        }
    }

    @Test
    public void aReplicaWithoutTheHandlerStops() {
        final SbeDemuxer d = new SbeDemuxer(Engine.deferredUntilConfig());
        final byte[] c = addMarket(G, 5, 2, "NEW");
        assertThrows(IllegalStateException.class, () -> d.dispatchTrusted(new UnsafeBuffer(c), 0, c.length, 1_000));
        assertEquals(1, d.applyErrorCount());
    }
}

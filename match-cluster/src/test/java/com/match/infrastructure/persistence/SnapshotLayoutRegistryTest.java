// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.infrastructure.persistence.BehaviourTwoLog.Replica;
import com.match.infrastructure.persistence.DurableLedgerV2Test.Run;
import com.openexchange.cluster.SnapshotLayouts;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static com.match.infrastructure.persistence.DurableLedgerV2Test.appliedOrderId;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.cancel;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.order;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.releaseFrame;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.upTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Snapshot layouts across builds. The committed image of the one layout this build carries (envelope 4 at
 * behaviour 2, with a non-zero time trailer: book clocks and log time) is the fixture: it equals a replay of its log,
 * restores under this build, and the restored state is the state a replay reaches. It also restores under a build
 * that already knows a next layout. The layout a build writes follows the recorded behaviour version, so two builds
 * on one cluster write the same bytes. The committed envelope-3 image (behaviour 1, retired) is refused by name, as
 * is every other layout older than the previous one and an unknown envelope version.
 *
 * <p>The fixtures are in the machine's native byte order, as every snapshot is (little-endian on every supported
 * platform). Rewrite them only for a deliberate layout change: {@code -Dsnapshot.layout.golden.write=true}.</p>
 */
public class SnapshotLayoutRegistryTest {

    private static final Path DIR = Path.of("src", "test", "resources", "snapshot-layouts");
    /** A behaviour-1 image written by the last build that ran behaviour 1: refused by this build. */
    private static final Path GOLDEN_1 = DIR.resolve("match-envelope3-behaviour1.image");
    private static final Path GOLDEN_2 = DIR.resolve("match-envelope4-behaviour2.image");
    private static final int BID = 0, ASK = 1;
    private static final long CAPACITY = 64;
    private static final int ENVELOPE_5 = 5;
    private static final int ENVELOPE_6 = 6;

    /** A stand-in next layout: the envelope-4 image under envelope version 5. Not a design, only a second layout. */
    private static final SnapshotCodec.Layout V2 = SnapshotCodec.LAYOUTS.current().codec();
    private static final SnapshotCodec.Layout V3 = new SnapshotCodec.Layout() {
        @Override
        public int write(final Engine engine, final java.util.concurrent.TimeUnit clusterTimeUnit,
                         final MutableDirectBuffer dst) {
            final ExpandableArrayBuffer inner = new ExpandableArrayBuffer();
            final int length = SnapshotCodec.LAYOUTS.readerFor(SnapshotCodec.ENVELOPE_V4).codec().write(engine, clusterTimeUnit,
                    inner);
            dst.putBytes(0, inner, 0, length);
            dst.putInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET, ENVELOPE_5);
            dst.putLong(length, SnapshotCodec.ENVELOPE_V4); // a trailer naming the body it wraps
            return length + 8;
        }

        @Override
        public SnapshotCodec.Decoded read(final DirectBuffer src, final int offset, final int length, final Engine engine) {
            if (src.getInt(offset + SnapshotCodec.ENVELOPE_VERSION_OFFSET) != ENVELOPE_5) {
                throw new IllegalStateException("matching snapshot: not an envelope-5 image");
            }
            final byte[] body = new byte[length - 8];
            src.getBytes(offset, body);
            final int inner = (int) src.getLong(offset + length - 8);
            new UnsafeBuffer(body).putInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET, inner);
            return SnapshotCodec.LAYOUTS.readerFor(inner).codec().read(new UnsafeBuffer(body), 0, body.length, engine);
        }
    };

    /** The build after this one: envelope 5 from behaviour 3, envelope 4 still carried, envelope 3 retired. */
    private static final SnapshotLayouts<SnapshotCodec.Layout> NEXT_BUILD = SnapshotLayouts.<SnapshotCodec.Layout>of("matching snapshot")
            .current(ENVELOPE_5, ENVELOPE_5, 3L, V3)
            .previous(SnapshotCodec.ENVELOPE_V4, SnapshotCodec.ENVELOPE_V4, 2L, V2)
            .retired(SnapshotCodec.ENVELOPE_V3, SnapshotCodec.ENVELOPE_V3)
            .retired(SnapshotCodec.ENVELOPE_V2, SnapshotCodec.ENVELOPE_V2)
            .retired(SnapshotCodec.ENVELOPE_V1, SnapshotCodec.ENVELOPE_V1)
            .build();

    /** Two builds on: envelope 4 is retired. */
    private static final SnapshotLayouts<SnapshotCodec.Layout> BUILD_AFTER_NEXT = SnapshotLayouts.<SnapshotCodec.Layout>of("matching snapshot")
            .current(ENVELOPE_6, ENVELOPE_6, 4L, V3)
            .previous(ENVELOPE_5, ENVELOPE_5, 3L, V3)
            .retired(SnapshotCodec.ENVELOPE_V4, SnapshotCodec.ENVELOPE_V4)
            .retired(SnapshotCodec.ENVELOPE_V3, SnapshotCodec.ENVELOPE_V3)
            .retired(SnapshotCodec.ENVELOPE_V2, SnapshotCodec.ENVELOPE_V2)
            .retired(SnapshotCodec.ENVELOPE_V1, SnapshotCodec.ENVELOPE_V1)
            .build();

    @Before
    public void configMode() {
        System.setProperty("match.engine.from.config", "true");
    }

    @After
    public void clear() {
        System.clearProperty("match.engine.from.config");
    }

    // ------------------------------------------------------------------------------------------------- the logs

    /** The behaviour-2 log: resting legs on both sides, a partial fill, a cancel, released ids and ranges. */
    private static Run behaviourTwo() {
        final Run r = DurableLedgerV2Test.fresh(CAPACITY);
        appliedOrderId(r.send(create(11, 0, 100, BID, 59_000, 1)));
        final long leg12 = appliedOrderId(r.send(create(12, 0, 100, BID, 59_001, 1)));
        appliedOrderId(r.send(cancel(12, 1, 100, leg12)));
        r.send(releaseFrame(1, upTo(12, 0)));
        appliedOrderId(r.send(create(13, 0, 101, ASK, 60_500, 2)));
        r.send(releaseFrame(2, upTo(13, 0)));
        appliedOrderId(r.send(create(14, 0, 102, BID, 60_500, 0.5))); // crosses 13: a partial fill
        appliedOrderId(r.send(create(15, 0, 100, ASK, 61_000, 3)));
        r.send(releaseFrame(3, order(20), order(30)));
        return r;
    }

    /** What the behaviour-2 log goes on to say after the snapshot; returns the journal frames it produced. */
    private static List<byte[]> behaviourTwoTail(final Run r) {
        final List<byte[]> out = new ArrayList<>();
        out.addAll(r.send(create(16, 0, 103, BID, 60_500, 1)));       // takes more of 13
        out.addAll(r.send(create(17, 0, 104, ASK, 62_000, 1)));
        out.addAll(r.send(create(11, 0, 100, BID, 59_000, 1)));       // a resend of an id the image holds
        out.addAll(r.send(releaseFrame(4, upTo(14, 0))));
        return out;
    }

    // --------------------------------------------------------------------------------------------- the fixtures

    @Test
    public void theCommittedImagesAreTheSnapshotsOfTheirLogs() throws IOException {
        try (Run two = behaviourTwo()) {
            final byte[] image2 = image(SnapshotCodec.LAYOUTS, two.engine());
            if (Boolean.getBoolean("snapshot.layout.golden.write")) {
                Files.createDirectories(DIR);
                Files.write(GOLDEN_2, image2);
            }
            final byte[] golden2 = Files.readAllBytes(GOLDEN_2);
            assertSameImage("envelope 4 moved: a replay of the fixture's log no longer writes the committed image", golden2, image2);
            assertEquals(4, version(golden2));
            assertEquals("the retired fixture is envelope 3", 3, version(Files.readAllBytes(GOLDEN_1)));
            assertTrue("the behaviour-2 image holds resting legs", DurableLedgerV2Test.resting(two.engine()) >= 3);
            // the comparison can fail: one changed byte in the expected image is named
            final byte[] drifted = golden2.clone();
            drifted[40] ^= 0x01;
            final AssertionError drift = assertThrows(AssertionError.class,
                    () -> assertSameImage("envelope 4 moved", drifted, image2));
            assertTrue(drift.getMessage(), drift.getMessage().contains("envelope 4 moved: first difference at byte 40"));
        }
    }

    /**
     * The committed images carry a non-zero time trailer: the log time of their last entry and a book clock (version,
     * time) per market, the ones the replay holds; a restore puts every one of them back into the engine.
     */
    @Test
    public void theCommittedImagesCarryANonZeroTimeTrailer() throws IOException {
        try (Run two = behaviourTwo()) {
            assertTimeTrailer("envelope 4", Files.readAllBytes(GOLDEN_2), two);
        }
    }

    private static void assertTimeTrailer(final String what, final byte[] golden, final Run replayed) {
        final UnsafeBuffer b = new UnsafeBuffer(golden);
        final long logTime = b.getLong(golden.length - SnapshotCodec.LOG_TIME_LENGTH);
        final int clocks = b.getInt(golden.length - SnapshotCodec.TIME_TRAILER_FIXED_LENGTH);
        assertEquals(what + ": the log time of the last entry", replayed.timestamp - 1, logTime);
        assertEquals(what + ": the replay's log time", replayed.engine().logTime(), logTime);
        assertEquals(what + ": one book clock per market", replayed.engine().getEngines().size(), clocks);
        assertEquals(what + ": the cluster time unit, microseconds", SnapshotCodec.UNIT_MICROSECONDS,
                b.getByte(golden.length - SnapshotCodec.LOG_TIME_LENGTH - SnapshotCodec.CLUSTER_TIME_UNIT_LENGTH));
        assertTrue(what + ": markets", clocks >= 1);
        int at = golden.length - SnapshotCodec.timeTrailerLength(golden);
        int moved = 0;
        try (Replica restored = restored(SnapshotCodec.LAYOUTS, golden)) {
            assertEquals(what + ": restored log time", logTime, restored.h.engine.logTime());
            for (int i = 0; i < clocks; i++) {
                final int market = b.getInt(at);
                final long version = b.getLong(at + 4);
                final long time = b.getLong(at + 12);
                at += SnapshotCodec.BOOK_CLOCK_LENGTH;
                final com.match.application.orderbook.MatchingEngine live = replayed.engine().getEngine(market);
                assertEquals(what + ": market " + market + " version", live.getBookVersion(), version);
                assertEquals(what + ": market " + market + " time", live.getBookTime(), time);
                assertEquals(what + ": restored version", version, restored.h.engine.getEngine(market).getBookVersion());
                assertEquals(what + ": restored time", time, restored.h.engine.getEngine(market).getBookTime());
                if (version > 0 && time > 0) {
                    moved++;
                }
            }
        }
        assertTrue(what + ": a market with a non-zero book clock", moved >= 1);
    }

    @Test
    public void theEnvelope4ImageRestoresUnderThisBuild() throws IOException {
        assertRestoresLikeAReplay(SnapshotCodec.LAYOUTS, GOLDEN_2);
    }

    /** A behaviour-1 image is refused by its envelope version, before any byte of it is decoded. */
    @Test
    public void theEnvelope3ImageIsRefusedByThisBuild() throws IOException {
        final byte[] golden1 = Files.readAllBytes(GOLDEN_1);
        try (Replica r = new Replica()) {
            final String text = assertThrows(IllegalStateException.class, () -> SnapshotCodec.deserialize(
                    SnapshotCodec.LAYOUTS, new UnsafeBuffer(golden1), 0, golden1.length, r.h.engine)).getMessage();
            assertTrue(text, text.contains("matching snapshot layout v3 (tag 3) refused: older than the previous layout;"
                    + " this build reads only v4"));
            assertTrue("nothing installed", r.h.engine.isVirgin());
            assertEquals("not even the log time", 0L, r.h.engine.logTime());
        }
    }

    @Test
    public void theEnvelope4ImageRestoresUnderABuildThatKnowsTheNextLayout() throws IOException {
        assertRestoresLikeAReplay(NEXT_BUILD, GOLDEN_2);
    }

    // ----------------------------------------------------------------------------------- two builds, one cluster

    @Test
    public void twoBuildsOnOneClusterWriteEqualBytes() {
        try (Run older = behaviourTwo(); Run newer = behaviourTwo()) {
            assertMixedBuildsWriteEqualBytes(image(SnapshotCodec.LAYOUTS, older.engine()), image(NEXT_BUILD, newer.engine()));
            behaviourTwoTail(older);
            behaviourTwoTail(newer);
            assertMixedBuildsWriteEqualBytes(image(SnapshotCodec.LAYOUTS, older.engine()), image(NEXT_BUILD, newer.engine()));
        }
    }

    /** The control: a build that writes its newest layout whatever the log says breaks the mixed cluster. */
    @Test
    public void aBuildThatPicksTheLayoutByItsOwnVersionFailsTheEqualBytesCheck() {
        try (Run older = behaviourTwo(); Run newer = behaviourTwo()) {
            final byte[] byJarVersion = written(NEXT_BUILD.current().codec(), newer.engine());
            final AssertionError broken = assertThrows(AssertionError.class,
                    () -> assertMixedBuildsWriteEqualBytes(image(SnapshotCodec.LAYOUTS, older.engine()), byJarVersion));
            assertTrue(broken.getMessage(), broken.getMessage().contains(
                    "two builds wrote different snapshot bytes at one log position: envelope version 4 against 5"));
            // the same engine through the rule writes the older build's bytes
            assertMixedBuildsWriteEqualBytes(image(SnapshotCodec.LAYOUTS, older.engine()), image(NEXT_BUILD, newer.engine()));
        }
    }

    // ------------------------------------------------------------------------------------------------- refusals

    @Test
    public void aLayoutOlderThanThePreviousOneIsRefused() throws IOException {
        final byte[] golden1 = Files.readAllBytes(GOLDEN_1);
        final byte[] golden2 = Files.readAllBytes(GOLDEN_2);
        // on the next build envelope 3 is two layouts back; two builds on, envelope 4 is
        final String one = refusal(NEXT_BUILD, golden1);
        assertTrue(one, one.contains("matching snapshot layout v3 (tag 3) refused: older than the previous layout;"
                + " this build reads only v5 and v4"));
        final String two = refusal(BUILD_AFTER_NEXT, golden2);
        assertTrue(two, two.contains("matching snapshot layout v4 (tag 4) refused: older than the previous layout;"
                + " this build reads only v6 and v5"));
        // the retired log-time-less layouts are refused by this build the same way
        final String retired = refusal(SnapshotCodec.LAYOUTS, reversioned(golden2, 2));
        assertTrue(retired, retired.contains("matching snapshot layout v2 (tag 2) refused: older than the previous layout;"
                + " this build reads only v4"));
        // the envelope-4 image is fine: this build restores it
        assertSameImage("envelope 4 intact", golden2, image(SnapshotCodec.LAYOUTS, restored(SnapshotCodec.LAYOUTS, golden2).h.engine));
    }

    @Test
    public void anUnknownEnvelopeVersionIsRefused() throws IOException {
        final byte[] golden2 = Files.readAllBytes(GOLDEN_2);
        for (final int unknown : new int[] {ENVELOPE_5, 0, -1, 99, Integer.MIN_VALUE}) {
            final String text = refusal(SnapshotCodec.LAYOUTS, reversioned(golden2, unknown));
            assertTrue(text, text.contains("matching snapshot layout tag " + unknown
                    + " refused: unknown to this build, which reads only v4"));
        }
        // a real envelope-5 image, as a next build would write it, reaches a member still on this build
        try (Run r = behaviourTwo()) {
            final byte[] v5 = written(V3, r.engine());
            assertEquals(5, version(v5));
            final String text = refusal(SnapshotCodec.LAYOUTS, v5);
            assertTrue(text, text.contains("layout tag 5 refused: unknown to this build"));
        }
        // a bare or foreign image keeps its own refusal, before any layout question
        final byte[] bare = Arrays.copyOfRange(golden2, SnapshotCodec.ENVELOPE_HEADER_LENGTH, golden2.length);
        final String foreign = refusal(SnapshotCodec.LAYOUTS, bare);
        assertTrue(foreign, foreign.contains("snapshot envelope magic missing"));
    }

    @Test
    public void anImageWhoseLayoutIsNotTheOneItsBehaviourWritesIsRefused() throws IOException {
        try (Run r = behaviourTwo()) {
            // a readable envelope-5 image that records behaviour 2, which writes envelope 4
            final String text = refusal(NEXT_BUILD, written(V3, r.engine()));
            assertTrue(text, text.contains("matching snapshot layout v5 does not belong to behaviour 2, which writes v4"));
            // the rule is what refuses it: the engine's own image restores on that build
            restored(NEXT_BUILD, image(NEXT_BUILD, r.engine())).close();
        }
        // this build: the envelope version and the body it claims must agree (the existing structural rules)
        final byte[] golden2 = Files.readAllBytes(GOLDEN_2);
        final byte[] golden1 = Files.readAllBytes(GOLDEN_1);
        final String twoAsOne = refusal(SnapshotCodec.LAYOUTS, reversioned(golden2, 3));
        assertTrue(twoAsOne, twoAsOne.contains("layout v3 (tag 3) refused"));
        // a behaviour-1 body relabelled envelope 4: its time trailer has no cluster time unit byte (the byte read
        // there is the high byte of its book clock count, 0)
        final String oneAsTwo = refusal(SnapshotCodec.LAYOUTS, reversioned(golden1, 4));
        assertTrue(oneAsTwo, oneAsTwo.contains("cluster time unit byte 0 is not a unit"));
    }

    @Test
    public void everyBehaviourThisBuildRunsHasALayoutThisBuildWrites() {
        int supported = 0;
        for (long behavior = 1; behavior <= 63; behavior++) {
            if (EngineConfigStateMachine.supportsBehaviour(behavior)) {
                supported++;
                assertTrue("behaviour " + behavior, SnapshotCodec.LAYOUTS.writes(behavior));
                assertEquals(4, SnapshotCodec.LAYOUTS.writtenBy(behavior).version());
            }
        }
        assertEquals("behaviour 2 only", 1, supported);
        assertTrue("behaviour 1 is retired", !EngineConfigStateMachine.supportsBehaviour(1));
        // before the genesis the image is the current layout's
        assertEquals(4, SnapshotCodec.layoutFor(SnapshotCodec.LAYOUTS, Engine.deferredUntilConfig()).version());
    }

    // -------------------------------------------------------------------------------------------------- helpers

    /**
     * The committed image restored on {@code build} is the state a replay of its log reaches on that build: equal
     * image bytes, equal state hash, and the same journal frames and image after more log.
     */
    private static void assertRestoresLikeAReplay(final SnapshotLayouts<SnapshotCodec.Layout> build, final Path fixture)
            throws IOException {
        final byte[] golden = Files.readAllBytes(fixture);
        try (Run replayed = behaviourTwo(); Replica restoredReplica = restored(build, golden)) {
            final Run restored = new Run(restoredReplica);
            restored.position = replayed.position;
            restored.timestamp = replayed.timestamp;
            final byte[] fromRestore = image(build, restored.engine());
            final byte[] fromReplay = image(build, replayed.engine());
            assertSameImage("the restored engine writes the committed image again", golden, fromRestore);
            assertSameImage("the replayed engine writes the committed image", golden, fromReplay);
            assertEquals("state hash (the production gauge: the envelope's payload CRC32C)", stateHash(fromReplay),
                    stateHash(fromRestore));
            assertEquals("SHA-256 of the image", sha256(fromReplay), sha256(fromRestore));

            final List<byte[]> expected = behaviourTwoTail(replayed);
            final List<byte[]> actual = behaviourTwoTail(restored);
            assertTrue("the continuation produced journal frames", expected.size() >= 3);
            BehaviourTwoLog.assertFramesEqual("the log continues identically after the restore", expected, actual);
            assertSameImage("and reaches the same image", image(build, replayed.engine()), image(build, restored.engine()));
            assertNotEquals("the continuation changed the state", sha256(golden), sha256(image(build, restored.engine())));
        }
    }

    /** The image {@code build} writes for {@code engine}: the layout comes from the recorded behaviour. */
    private static byte[] image(final SnapshotLayouts<SnapshotCodec.Layout> build, final Engine engine) {
        final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        final int length = SnapshotCodec.serialize(build, engine, java.util.concurrent.TimeUnit.MICROSECONDS, buf);
        return Arrays.copyOf(buf.byteArray(), length);
    }

    /** An image written by one layout's codec directly, whatever the engine's behaviour. */
    private static byte[] written(final SnapshotCodec.Layout codec, final Engine engine) {
        final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        final int length = codec.write(engine, java.util.concurrent.TimeUnit.MICROSECONDS, buf);
        return Arrays.copyOf(buf.byteArray(), length);
    }

    private static Replica restored(final SnapshotLayouts<SnapshotCodec.Layout> build, final byte[] image) {
        final Replica r = new Replica();
        SnapshotCodec.deserialize(build, new UnsafeBuffer(image), 0, image.length, r.h.engine);
        return r;
    }

    private static String refusal(final SnapshotLayouts<SnapshotCodec.Layout> build, final byte[] image) {
        try (Replica r = new Replica()) {
            return assertThrows(IllegalStateException.class,
                    () -> SnapshotCodec.deserialize(build, new UnsafeBuffer(image), 0, image.length, r.h.engine)).getMessage();
        }
    }

    /** {@code image} under another envelope version; the payload and its CRC are untouched. */
    private static byte[] reversioned(final byte[] image, final int version) {
        final byte[] copy = image.clone();
        new UnsafeBuffer(copy).putInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET, version);
        return copy;
    }

    private static int version(final byte[] image) {
        return new UnsafeBuffer(image).getInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET);
    }

    /** The rule a cluster on two builds lives by: at one log position both write the same image. */
    private static void assertMixedBuildsWriteEqualBytes(final byte[] older, final byte[] newer) {
        if (!Arrays.equals(older, newer)) {
            throw new AssertionError("two builds wrote different snapshot bytes at one log position: envelope version "
                    + version(older) + " against " + version(newer) + ", " + older.length + " against " + newer.length
                    + " bytes");
        }
    }

    private static void assertSameImage(final String what, final byte[] expected, final byte[] actual) {
        final int at = Arrays.mismatch(expected, actual);
        if (at >= 0) {
            throw new AssertionError(what + ": first difference at byte " + at + " (" + expected.length + " against "
                    + actual.length + " bytes)");
        }
    }

    private static long stateHash(final byte[] image) {
        return SnapshotCodec.stateHash(new UnsafeBuffer(image), 0, image.length);
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

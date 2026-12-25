// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.application.engine.NextBuild;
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
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Snapshot layouts across builds. The committed image of the one layout this build carries (envelope 6 at
 * behaviour 2, with a non-zero time trailer: book clocks, the cluster time unit and the log time) is the fixture: it
 * equals a replay of its log, restores under this build, and the restored state is the state a replay reaches. It
 * also restores under a build that already knows a next layout. The layout a build writes follows the recorded
 * behaviour version, so two builds on one cluster write the same bytes. Every retired layout (envelopes 1 to 4, the
 * last one the trailer without the term and the unit byte) is refused by its tag before any byte is decoded, as is every layout
 * older than the previous one and an unknown envelope version.
 *
 * <p>The fixtures are in the machine's native byte order, as every snapshot is (little-endian on every supported
 * platform). Rewrite them only for a deliberate layout change: {@code -Dsnapshot.layout.golden.write=true}.</p>
 */
public class SnapshotLayoutRegistryTest {

    private static final Path DIR = Path.of("src", "test", "resources", "snapshot-layouts");
    private static final Path GOLDEN_2 = DIR.resolve("match-envelope6-behaviour2.image");
    private static final int BID = 0, ASK = 1;
    private static final long CAPACITY = 64;
    private static final int ENVELOPE_7 = 7;
    /** The term event of the logs, right after the genesis entry. */
    private static final long TERM_POSITION = 128;
    private static final int ENVELOPE_8 = 8;

    /** A stand-in next layout: the envelope-6 image under envelope version 6. Not a design, only a second layout. */
    private static final SnapshotCodec.Layout V2 = SnapshotCodec.LAYOUTS.current().codec();
    private static final SnapshotCodec.Layout V3 = new SnapshotCodec.Layout() {
        @Override
        public int write(final Engine engine, final java.util.concurrent.TimeUnit clusterTimeUnit,
                         final MutableDirectBuffer dst) {
            final ExpandableArrayBuffer inner = new ExpandableArrayBuffer();
            final int length = SnapshotCodec.LAYOUTS.readerFor(SnapshotCodec.ENVELOPE_V6).codec().write(engine, clusterTimeUnit,
                    inner);
            dst.putBytes(0, inner, 0, length);
            dst.putInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET, ENVELOPE_7);
            dst.putLong(length, SnapshotCodec.ENVELOPE_V6); // a trailer naming the body it wraps
            return length + 8;
        }

        @Override
        public SnapshotCodec.Decoded read(final DirectBuffer src, final int offset, final int length, final Engine engine) {
            if (src.getInt(offset + SnapshotCodec.ENVELOPE_VERSION_OFFSET) != ENVELOPE_7) {
                throw new IllegalStateException("matching snapshot: not an envelope-7 image");
            }
            final byte[] body = new byte[length - 8];
            src.getBytes(offset, body);
            final int inner = (int) src.getLong(offset + length - 8);
            new UnsafeBuffer(body).putInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET, inner);
            return SnapshotCodec.LAYOUTS.readerFor(inner).codec().read(new UnsafeBuffer(body), 0, body.length, engine);
        }
    };

    /** The build after this one: envelope 7 from behaviour 3, envelope 6 still carried, envelopes 1 to 4 retired. */
    private static final SnapshotLayouts<SnapshotCodec.Layout> NEXT_BUILD = SnapshotLayouts.<SnapshotCodec.Layout>of("matching snapshot")
            .current(ENVELOPE_7, ENVELOPE_7, 3L, V3)
            .previous(SnapshotCodec.ENVELOPE_V6, SnapshotCodec.ENVELOPE_V6, 2L, V2)
            .retired(SnapshotCodec.ENVELOPE_V5, SnapshotCodec.ENVELOPE_V5)
            .retired(SnapshotCodec.ENVELOPE_V4, SnapshotCodec.ENVELOPE_V4)
            .retired(SnapshotCodec.ENVELOPE_V3, SnapshotCodec.ENVELOPE_V3)
            .retired(SnapshotCodec.ENVELOPE_V2, SnapshotCodec.ENVELOPE_V2)
            .retired(SnapshotCodec.ENVELOPE_V1, SnapshotCodec.ENVELOPE_V1)
            .build();

    /** Two builds on: envelope 6 is retired. */
    private static final SnapshotLayouts<SnapshotCodec.Layout> BUILD_AFTER_NEXT = SnapshotLayouts.<SnapshotCodec.Layout>of("matching snapshot")
            .current(ENVELOPE_8, ENVELOPE_8, 4L, V3)
            .previous(ENVELOPE_7, ENVELOPE_7, 3L, V3)
            .retired(SnapshotCodec.ENVELOPE_V6, SnapshotCodec.ENVELOPE_V6)
            .retired(SnapshotCodec.ENVELOPE_V5, SnapshotCodec.ENVELOPE_V5)
            .retired(SnapshotCodec.ENVELOPE_V4, SnapshotCodec.ENVELOPE_V4)
            .retired(SnapshotCodec.ENVELOPE_V3, SnapshotCodec.ENVELOPE_V3)
            .retired(SnapshotCodec.ENVELOPE_V2, SnapshotCodec.ENVELOPE_V2)
            .retired(SnapshotCodec.ENVELOPE_V1, SnapshotCodec.ENVELOPE_V1)
            .build();

    @Before
    public void configMode() {
    }

    @After
    public void clear() {
    }

    // ------------------------------------------------------------------------------------------------- the logs

    /** The behaviour-2 log: resting legs on both sides, a partial fill, a cancel, released ids and ranges. */
    private static Run behaviourTwo() {
        final Run r = DurableLedgerV2Test.fresh(CAPACITY);
        r.engine().onLeadershipTerm(TERM_POSITION, com.openexchange.cluster.MemberCompat.of(7, 0));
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
            assertSameImage("envelope 6 moved: a replay of the fixture's log no longer writes the committed image", golden2, image2);
            assertEquals(6, version(golden2));
            assertTrue("the behaviour-2 image holds resting legs", DurableLedgerV2Test.resting(two.engine()) >= 3);
            // the comparison can fail: one changed byte in the expected image is named
            final byte[] drifted = golden2.clone();
            drifted[40] ^= 0x01;
            final AssertionError drift = assertThrows(AssertionError.class,
                    () -> assertSameImage("envelope 6 moved", drifted, image2));
            assertTrue(drift.getMessage(), drift.getMessage().contains("envelope 6 moved: first difference at byte 40"));
        }
    }

    /**
     * The committed images carry a non-zero time trailer: the log time of their last entry and a book clock (version,
     * time) per market, the ones the replay holds; a restore puts every one of them back into the engine.
     */
    @Test
    public void theCommittedImagesCarryANonZeroTimeTrailer() throws IOException {
        try (Run two = behaviourTwo()) {
            assertTimeTrailer("envelope 6", Files.readAllBytes(GOLDEN_2), two);
        }
    }

    private static void assertTimeTrailer(final String what, final byte[] golden, final Run replayed) {
        final UnsafeBuffer b = new UnsafeBuffer(golden);
        final long logTime = b.getLong(golden.length - SnapshotCodec.LOG_TIME_LENGTH);
        final int clocks = b.getInt(golden.length - SnapshotCodec.TIME_TRAILER_FIXED_LENGTH);
        assertEquals(what + ": the log time of the last entry", replayed.timestamp - 1, logTime);
        assertEquals(what + ": the replay's log time", replayed.engine().logTime(), logTime);
        assertEquals(what + ": one book clock per market", replayed.engine().getEngines().size(), clocks);
        final int term = golden.length - SnapshotCodec.TIME_TRAILER_FIXED_LENGTH + 4;
        assertEquals(what + ": the position of the last term event", TERM_POSITION, b.getLong(term));
        assertEquals(what + ": the member level of its leader", 0, b.getInt(term + 8));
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
    public void theEnvelope6ImageRestoresUnderThisBuild() throws IOException {
        assertRestoresLikeAReplay(SnapshotCodec.LAYOUTS, GOLDEN_2);
    }

    /**
     * Every retired layout is refused by its tag, before any byte of the image is decoded: a synthetic header (the
     * committed image under the retired envelope version, payload and CRC untouched).
     */
    @Test
    public void aRetiredLayoutIsRefusedByItsTag() throws IOException {
        final byte[] golden = Files.readAllBytes(GOLDEN_2);
        for (final int retired : new int[] {SnapshotCodec.ENVELOPE_V1, SnapshotCodec.ENVELOPE_V2,
                SnapshotCodec.ENVELOPE_V3, SnapshotCodec.ENVELOPE_V4, SnapshotCodec.ENVELOPE_V5}) {
            try (Replica r = new Replica()) {
                final byte[] image = reversioned(golden, retired);
                final String text = assertThrows(IllegalStateException.class, () -> SnapshotCodec.deserialize(
                        SnapshotCodec.LAYOUTS, new UnsafeBuffer(image), 0, image.length, r.h.engine)).getMessage();
                assertTrue(text, text.contains("matching snapshot layout v" + retired + " (tag " + retired
                        + ") refused: older than the previous layout; this build reads only v6"));
                assertTrue("nothing installed", r.h.engine.isVirgin());
                assertEquals("not even the log time", 0L, r.h.engine.logTime());
            }
        }
    }

    /**
     * The image of the build before the cluster time unit byte (envelope 4: this body with the timer correlation
     * counter after the markets, the trailer without the term and the unit byte) is refused by its tag, not by what its bytes happen
     * to decode as. Control: the same bytes under tag 6 get past the tag and are refused only by the body decode.
     */
    @Test
    public void theImageBeforeTheUnitByteIsRefusedByItsTag() throws IOException {
        final byte[] golden = Files.readAllBytes(GOLDEN_2);
        final byte[] envelope4 = envelope4Shape(golden, SnapshotCodec.ENVELOPE_V4);
        assertEquals("the envelope-4 trailer has no term and no unit byte, the body is eight longer", golden.length - SnapshotCodec.TERM_LENGTH + 7,
                envelope4.length);
        final String byTag = refusal(SnapshotCodec.LAYOUTS, envelope4);
        assertTrue(byTag, byTag.contains("matching snapshot layout v4 (tag 4) refused: older than the previous layout;"
                + " this build reads only v6"));
        final String byBytes = refusal(SnapshotCodec.LAYOUTS, envelope4Shape(golden, SnapshotCodec.ENVELOPE_V6));
        assertTrue(byBytes, !byBytes.contains("tag"));
    }

    @Test
    public void theEnvelope6ImageRestoresUnderABuildThatKnowsTheNextLayout() throws IOException {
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
                    "two builds wrote different snapshot bytes at one log position: envelope version 6 against 7"));
            // the same engine through the rule writes the older build's bytes
            assertMixedBuildsWriteEqualBytes(image(SnapshotCodec.LAYOUTS, older.engine()), image(NEXT_BUILD, newer.engine()));
        }
    }

    // ------------------------------------------------------------------------------------------------- refusals

    @Test
    public void aLayoutOlderThanThePreviousOneIsRefused() throws IOException {
        final byte[] golden2 = Files.readAllBytes(GOLDEN_2);
        // on the next build envelope 5 is two layouts back; two builds on, envelope 6 is
        final String one = refusal(NEXT_BUILD, reversioned(golden2, SnapshotCodec.ENVELOPE_V5));
        assertTrue(one, one.contains("matching snapshot layout v5 (tag 5) refused: older than the previous layout;"
                + " this build reads only v7 and v6"));
        final String two = refusal(BUILD_AFTER_NEXT, golden2);
        assertTrue(two, two.contains("matching snapshot layout v6 (tag 6) refused: older than the previous layout;"
                + " this build reads only v8 and v7"));
        // the envelope-6 image is fine: this build restores it
        assertSameImage("envelope 6 intact", golden2, image(SnapshotCodec.LAYOUTS, restored(SnapshotCodec.LAYOUTS, golden2).h.engine));
    }

    @Test
    public void anUnknownEnvelopeVersionIsRefused() throws IOException {
        final byte[] golden2 = Files.readAllBytes(GOLDEN_2);
        for (final int unknown : new int[] {ENVELOPE_7, 0, -1, 99, Integer.MIN_VALUE}) {
            final String text = refusal(SnapshotCodec.LAYOUTS, reversioned(golden2, unknown));
            assertTrue(text, text.contains("matching snapshot layout tag " + unknown
                    + " refused: unknown to this build, which reads only v6"));
        }
        // a real envelope-7 image, as a next build would write it, reaches a member still on this build
        try (Run r = behaviourTwo()) {
            final byte[] v7 = written(V3, r.engine());
            assertEquals(7, version(v7));
            final String text = refusal(SnapshotCodec.LAYOUTS, v7);
            assertTrue(text, text.contains("layout tag 7 refused: unknown to this build"));
        }
        // a bare or foreign image keeps its own refusal, before any layout question
        final byte[] bare = Arrays.copyOfRange(golden2, SnapshotCodec.ENVELOPE_HEADER_LENGTH, golden2.length);
        final String foreign = refusal(SnapshotCodec.LAYOUTS, bare);
        assertTrue(foreign, foreign.contains("snapshot envelope magic missing"));
    }

    @Test
    public void anImageWhoseLayoutIsNotTheOneItsBehaviourWritesIsRefused() throws IOException {
        try (Run r = behaviourTwo()) {
            // a readable envelope-7 image that records behaviour 2, which writes envelope 6
            final String text = refusal(NEXT_BUILD, written(V3, r.engine()));
            assertTrue(text, text.contains("matching snapshot layout v7 does not belong to behaviour 2, which writes v6"));
            // the rule is what refuses it: the engine's own image restores on that build
            restored(NEXT_BUILD, image(NEXT_BUILD, r.engine())).close();
        }
    }

    @Test
    public void everyBehaviourThisBuildRunsHasALayoutThisBuildWrites() {
        int supported = 0;
        for (long behavior = 1; behavior <= 63; behavior++) {
            if (com.match.application.engine.BehaviorVersions.PRODUCTION.supports(behavior)) {
                supported++;
                assertTrue("behaviour " + behavior, SnapshotCodec.LAYOUTS.writes(behavior));
                assertEquals(6, SnapshotCodec.LAYOUTS.writtenBy(behavior).version());
            }
        }
        assertEquals("behaviour 2 only", 1, supported);
        assertTrue("behaviour 1 is retired", !com.match.application.engine.BehaviorVersions.PRODUCTION.supports(1));
        // before the genesis the image is in the first behaviour's layout
        assertEquals(6, SnapshotCodec.layoutFor(SnapshotCodec.LAYOUTS, Engine.deferredUntilConfig()).version());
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

    /**
     * {@code image} in the envelope-4 shape under {@code version}: the timer correlation counter (a long, 0) back
     * after the markets section, no term and no cluster time unit byte before the log time, payload length and CRC32C resealed.
     */
    private static byte[] envelope4Shape(final byte[] image, final int version) {
        final UnsafeBuffer in = new UnsafeBuffer(image);
        int p = SnapshotCodec.ENVELOPE_HEADER_LENGTH + 8 + 8; // the id generators
        final int markets = in.getInt(p);
        p += 4;
        for (int i = 0; i < markets; i++) {
            p += 4; // marketId
            p += 4 + in.getInt(p) * 32; // bids
            p += 4 + in.getInt(p) * 32; // asks
        }
        final int unit = image.length - SnapshotCodec.LOG_TIME_LENGTH - SnapshotCodec.CLUSTER_TIME_UNIT_LENGTH;
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(image, 0, p);
        out.writeBytes(new byte[8]); // timerCorrelationId 0
        out.write(image, p, unit - SnapshotCodec.TERM_LENGTH - p); // no term in the trailer
        out.write(image, unit + 1, image.length - unit - 1);
        final byte[] bytes = out.toByteArray();
        final UnsafeBuffer b = new UnsafeBuffer(bytes);
        b.putInt(SnapshotCodec.ENVELOPE_VERSION_OFFSET, version);
        b.putInt(SnapshotCodec.ENVELOPE_LENGTH_OFFSET, bytes.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(bytes, SnapshotCodec.ENVELOPE_HEADER_LENGTH, bytes.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        b.putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());
        return bytes;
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

    /** Before the genesis a build with a newer current layout writes what this build writes, and each reads the other. */
    @Test
    public void anImageBeforeTheGenesisIsTheSameOnBothBuilds() {
        final Engine older = NextBuild.inTermOf(Engine.deferredUntilConfig(), 64L, 0);
        final Engine newer = NextBuild.inTermOf(NextBuild.engine(), 64L, 0);
        final byte[] image = image(SnapshotCodec.LAYOUTS, older);
        assertArrayEquals(image, image(NEXT_BUILD, newer));
        final Engine back = NextBuild.engine();
        SnapshotCodec.deserialize(NEXT_BUILD, new UnsafeBuffer(image), 0, image.length, back);
        assertTrue(back.isVirgin());
        assertEquals(64L, back.termPosition());
        assertArrayEquals(image, image(NEXT_BUILD, back));
    }
}

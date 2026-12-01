// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.domain.FixedPoint;
import com.match.domain.commands.DurableOrderIntent;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.Arrays;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.config;
import static com.match.application.engine.BehaviourTwoHarness.fresh2;
import static org.junit.Assert.*;

/**
 * The snapshot identity block (marker 3). Layout and position, the envelope, the empty-ledger shape,
 * every reader refusal (behaviour 1 included, before anything is installed), the unsigned behaviour
 * version and the restore order.
 *
 * <p>A behaviour-2 image is envelope 4 and the identity block is
 * followed by the ledger v2 block (marker 4, also when empty); the "withLedger" images record a
 * core-shaped CREATE {@code (9001, 0)} with {@code omsOrderId 9001}.</p>
 */
public class SnapshotIdentityBlockTest {

    private static byte[] image(Engine engine) {
        final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        final int len = SnapshotCodec.serialize(engine, java.util.concurrent.TimeUnit.MICROSECONDS, buf);
        return Arrays.copyOf(buf.byteArray(), len);
    }

    private static byte[] image(BehaviourTwoHarness h) {
        return image(h.engine);
    }

    /** Harness at FRESH {@code config} plus, optionally, one resting durable CREATE. */
    private static BehaviourTwoHarness at(EngineConfigState config, boolean withLedger) {
        final BehaviourTwoHarness h = BehaviourTwoHarness.configMode();
        h.apply(config, 64L);
        if (withLedger) {
            h.engine.setCurrentLogPosition(192L);
            h.engine.acceptDurable(new DurableOrderIntent(9001, 0, 100, 9001, 0, FixedPoint.fromDouble(59_000),
                    FixedPoint.fromDouble(1), 0, BehaviourTwoHarness.MARKET, 0, 0, 0), 1_000L);
        }
        h.drain();
        return h;
    }

    /** The identity block (41) and the empty ledger v2 block (21) that end an empty-ledger image's blocks. */
    private static final int IDENTITY_AND_EMPTY_LEDGER = 41 + 21;

    /**
     * The body and the config block of an empty-ledger envelope-4 image: its blocks without the identity block and
     * the empty ledger v2 block that follow them (the bytes an identity block is placed after).
     */
    static byte[] body2(byte[] image) {
        assertEquals("envelope 4", 4, envelopeVersion(image));
        final byte[] p = payload(image);
        assertEquals("the empty ledger v2 block ends the blocks", 4, p[p.length - 21]);
        assertEquals("the identity block precedes it", 3, p[p.length - IDENTITY_AND_EMPTY_LEDGER]);
        return Arrays.copyOf(p, p.length - IDENTITY_AND_EMPTY_LEDGER);
    }

    private static boolean enveloped(byte[] image) {
        final UnsafeBuffer b = new UnsafeBuffer(image);
        return image.length >= 20 && b.getLong(0) < 0 && b.getInt(8) == 4
                && b.getInt(12) == image.length - 20;
    }

    private static int envelopeVersion(byte[] image) {
        return new UnsafeBuffer(image).getInt(8);
    }

    /** An empty ledger v2 block (marker 4) with capacity {@code c}. */
    private static byte[] emptyLedgerV2(int c) {
        final byte[] out = new byte[21];
        final UnsafeBuffer b = new UnsafeBuffer(out);
        b.putByte(0, (byte) 4);
        b.putInt(1, 2);
        b.putInt(5, c);
        return out;
    }

    private static byte[] payload(byte[] image) {
        assertTrue(enveloped(image));
        return Arrays.copyOfRange(image, 20, image.length - SnapshotCodec.timeTrailerLength(image));
    }

    /** Wrap {@code payload} in the durable envelope 4 (magic and log time taken from {@code magicSource}). */
    private static byte[] envelope(byte[] magicSource, byte[] payload) {
        return envelope(magicSource, payload, 4);
    }

    /** Wrap {@code payload} in the durable envelope {@code version}. */
    private static byte[] envelope(byte[] magicSource, byte[] payload, int version) {
        final int trailer = SnapshotCodec.timeTrailerLength(magicSource);
        final byte[] out = new byte[payload.length + 20 + trailer];
        final UnsafeBuffer b = new UnsafeBuffer(out);
        b.putLong(0, new UnsafeBuffer(magicSource).getLong(0));
        b.putInt(8, version);
        b.putInt(12, payload.length + trailer);
        b.putBytes(20, payload);
        // the time trailer of the source image (book clocks, their count, the log time) ends the payload
        b.putBytes(20 + payload.length, magicSource, magicSource.length - trailer, trailer);
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(out, 20, payload.length + trailer);
        b.putInt(16, (int) crc.getValue());
        return out;
    }

    private static byte[] identityBlock(int blockVersion, int behaviour, int capacity, int ceiling,
                                        long genesisId, long meEpoch, long nextJournalSeq) {
        final byte[] out = new byte[41];
        final UnsafeBuffer b = new UnsafeBuffer(out);
        b.putByte(0, (byte) 3);
        b.putInt(1, blockVersion);
        b.putInt(5, behaviour);
        b.putInt(9, capacity);
        b.putInt(13, ceiling);
        b.putLong(17, genesisId);
        b.putLong(25, meEpoch);
        b.putLong(33, nextJournalSeq);
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        final byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void assertRefused(String why, byte[] image) {
        try {
            SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, Engine.deferredUntilConfig());
            fail("must refuse: " + why);
        } catch (IllegalStateException expected) {
            // boot fails
        }
    }

    // ---- writer ----

    @Test
    public void emptyLedgerImageIsEnvelopedAndEndsWithTheIdentityBlock() {
        try (BehaviourTwoHarness two = at(fresh2(), false)) {
            final byte[] i2 = image(two);
            assertTrue("enveloped", enveloped(i2));
            assertEquals("behaviour 2 is envelope 4", 4, envelopeVersion(i2));
            final byte[] p2 = payload(i2);
            final byte[] b2 = body2(i2);
            assertEquals("payload = body and config block + 41-byte block + empty 21-byte ledger v2 block",
                    b2.length + 41 + 21, p2.length);
            assertArrayEquals(identityBlock(1, 2, 50_000, 13, G, G, 2),
                    Arrays.copyOfRange(p2, b2.length, b2.length + 41));
            assertArrayEquals("the empty ledger v2 block ends the payload", emptyLedgerV2(50_000),
                    Arrays.copyOfRange(p2, b2.length + 41, p2.length));
            // The body ends with the config block: the image of the same engine before its genesis is the body alone.
            final byte[] virgin = payload(image(Engine.deferredUntilConfig()));
            assertEquals("the config block (marker 1) follows the body, one market (12 bytes) longer", 1,
                    b2[virgin.length + 12]);
        }
    }

    @Test
    public void identityBlockPrecedesTheLedgerBlock() {
        try (BehaviourTwoHarness two = at(fresh2(), true)) {
            final byte[] p2 = payload(image(two));
            final int ledgerLength = 21 + 132;
            final int split = p2.length - ledgerLength - 41;
            // FRESH took journalSeq 1 and the durable outcome 2, so the block carries 3.
            assertArrayEquals(identityBlock(1, 2, 50_000, 13, G, G, 3), Arrays.copyOfRange(p2, split, split + 41));
            // Then the ledger v2 block with the one entry (132 B).
            final UnsafeBuffer v2 = new UnsafeBuffer(Arrays.copyOfRange(p2, split + 41, p2.length));
            assertEquals("ledger v2 block length", 21 + 132, v2.capacity());
            assertEquals("marker 4", 4, v2.getByte(0));
            assertEquals("block version 2", 2, v2.getInt(1));
            assertEquals("capacity C", 50_000, v2.getInt(5));
            assertEquals("one inflight", 1, v2.getInt(9));
            assertEquals("no floor", 0, v2.getInt(13));
            assertEquals("no range", 0, v2.getInt(17));
            assertEquals("idHigh", 9001L, v2.getLong(21));
            assertEquals("idLow", 0L, v2.getLong(29));
        }
    }

    // ---- reader refusals ----

    @Test
    public void readerRefusesEveryMalformedIdentityBlock() {
        try (BehaviourTwoHarness two = at(fresh2(), false)) {
            final byte[] good = image(two);
            final byte[] p = payload(good);
            final byte[] prefix = body2(good);
            // Every case carries the (valid, empty) ledger v2 block after the identity block,
            // so each is refused for its identity-block defect, not for a missing marker 4.
            final byte[] tail = emptyLedgerV2(50_000);

            // Control: the hand-built shape of a good block is accepted.
            final Engine control = Engine.deferredUntilConfig();
            final byte[] built = envelope(good, concat(concat(prefix, identityBlock(1, 2, 50_000, 13, G, G, 2)), tail));
            SnapshotCodec.deserialize(new UnsafeBuffer(built), 0, built.length, control);
            assertEquals(G, control.meIdentity().meEpoch());

            assertRefused("identity block without the envelope", p);
            assertRefused("truncated block", envelope(good, Arrays.copyOf(p, p.length - 8)));
            assertRefused("block version 2", envelope(good, concat(concat(prefix, identityBlock(2, 2, 50_000, 13, G, G, 2)), tail)));
            final byte[] behaviourOne = envelope(good, concat(concat(prefix, identityBlock(1, 1, 50_000, 13, G, G, 2)), tail));
            assertRefused("behaviour 1 in the block", behaviourOne);
            final Engine target = Engine.deferredUntilConfig();
            final String why = assertThrows(IllegalStateException.class, () -> SnapshotCodec.deserialize(
                    new UnsafeBuffer(behaviourOne), 0, behaviourOne.length, target)).getMessage();
            assertTrue(why, why.contains("refused: the image records behaviorVersion 1; behaviour 1 is retired"));
            assertTrue("refused before anything is installed", target.isVirgin());
            assertTrue(target.getEngines().isEmpty());
            assertEquals("not even the log time", 0L, target.logTime());
            assertRefused("meEpoch != genesisId", envelope(good, concat(concat(prefix, identityBlock(1, 2, 50_000, 13, G, G + 1, 2)), tail)));
            assertRefused("nextJournalSeq 1", envelope(good, concat(concat(prefix, identityBlock(1, 2, 50_000, 13, G, G, 1)), tail)));
            assertRefused("structurally invalid four (ceiling 11)",
                    envelope(good, concat(concat(prefix, identityBlock(1, 2, 50_000, 11, G, G, 2)), tail)));
            assertRefused("an envelope-3 image with the identity block",
                    envelope(good, concat(prefix, identityBlock(1, 2, 50_000, 13, G, G, 2)), 3));

            // No config block before it: an image before the genesis (the body alone) followed by the block.
            final byte[] noConfig = payload(image(Engine.deferredUntilConfig()));
            assertRefused("no config block precedes it",
                    envelope(good, concat(concat(noConfig, identityBlock(1, 2, 50_000, 13, G, G, 2)), tail)));

            // Control: the good image restores.
            final Engine e = Engine.deferredUntilConfig();
            SnapshotCodec.deserialize(new UnsafeBuffer(good), 0, good.length, e);
            assertEquals(G, e.meIdentity().meEpoch());
        }
    }

    // ---- unsigned behaviorVersion ----

    @Test
    public void behaviourAboveTwoToTheThirtyOneRoundTripsUnsignedAndHaltsNotThrows() {
        final long t = 3_000_000_000L;
        try (BehaviourTwoHarness h = at(fresh2(), false)) {
            // A genesis at a behaviour this jar does not run is refused INVALID, so the image is hand-built: the
            // behaviour-2 image with the identity block naming t (its low 32 bits, read back unsigned).
            final byte[] good = image(h);
            final byte[] img = envelope(good, concat(concat(body2(good),
                    identityBlock(1, (int) t, 50_000, 13, G, G, 2)), emptyLedgerV2(50_000)));
            final Engine e = Engine.deferredUntilConfig();
            final SnapshotCodec.Decoded d = SnapshotCodec.deserialize(new UnsafeBuffer(img), 0, img.length, e);
            assertTrue(d.identityPresent);
            assertEquals(t, e.getEngineConfig().behaviorVersion);
            assertEquals(t, e.meIdentity().behaviorVersion());

            final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
            svc.restore(img); // no exception
            assertEquals("restored, then failFast via (a)", 1, svc.failFast.get());
            assertEquals(t, svc.engine().getEngineConfig().behaviorVersion);
        }
    }

    // ---- reader order ----

    @Test
    public void restoreRecordsTheTenFieldConfigAndBindsTheIdentity() {
        try (BehaviourTwoHarness h = at(fresh2(), true)) {
            final byte[] img = image(h);
            final String recorded = h.engine.getEngineConfig().describe();
            final String identity = h.engine.meIdentity().toString();

            final Engine configMode = Engine.deferredUntilConfig();
            SnapshotCodec.deserialize(new UnsafeBuffer(img), 0, img.length, configMode);
            assertEquals(recorded, configMode.getEngineConfig().describe());
            assertEquals(identity, configMode.meIdentity().toString());
            assertNotNull("engines rebuilt from the 10-field config", configMode.getEngine(BehaviourTwoHarness.MARKET));
            assertEquals("the ledger v2 carries the entry", 1, configMode.ledgerV2().size());
            configMode.close();
        }
    }
}

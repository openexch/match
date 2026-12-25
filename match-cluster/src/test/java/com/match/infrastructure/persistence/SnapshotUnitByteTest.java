// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.infrastructure.journal.SettlementJournal;
import com.openexchange.cluster.auth.ClusterSessionClass;
import com.openexchange.cluster.time.ClusterTimeUnitSetting;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.Header;
import io.aeron.protocol.DataHeaderFlyweight;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.NoOpIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.durableCreate;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * D6: the match snapshot image records its cluster time unit in a byte of the time trailer, and a member refuses by
 * name an image whose byte differs from the unit it bound from the log, before anything is decoded. Aeron's snapshot
 * marker check covers Aeron's own snapshots; the shadow and bundle restores read our image bytes without it.
 * <ul>
 *   <li>the writer records the unit it BOUND (the production write site, {@code encodeSnapshot}): microseconds on a
 *       member bound to microseconds, and the control, a member bound to milliseconds, writes the millisecond byte, so
 *       the byte is the bound unit and not a constant;</li>
 *   <li>an image of another unit is refused by name through the production restore step, nothing is installed and the
 *       member runs its FATAL seam; the same state with the bound unit's byte restores (the control);</li>
 *   <li>the byte round-trips for every unit, an unknown byte is a corrupt image, and a restore with no unit bound is
 *       refused.</li>
 * </ul>
 */
public class SnapshotUnitByteTest {

    private static final long T0 = 1_700_000_000_000_000L; // epoch microseconds
    private static final int CEILING = com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION;

    private static ClusterTimeUnitSetting configuredUs() {
        return ClusterTimeUnitSetting.from(k -> ClusterTimeUnitSetting.ENV.equals(k) ? "us" : null, k -> null);
    }

    /** A started follower bound by a term event of {@code unit}, with a config and one resting order applied. */
    private static LaunchModeServices.Service writer(final ClusterTimeUnitSetting configured, final TimeUnit unit) {
        final MeStubCluster cluster = new MeStubCluster();
        cluster.role = Cluster.Role.FOLLOWER;
        cluster.unit = unit;
        final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
        if (configured != null) {
            svc.service.clusterTimeUnit(configured);
        }
        svc.service.setSettlementJournal(new SettlementJournal(1 << 20));
        svc.service.onStart(cluster, null);
        svc.service.onRoleChange(cluster.role);
        svc.service.onNewLeadershipTermEvent(1, cluster.nextPosition(), T0, 0, 0, 7, unit, 0);
        apply(svc, ClusterSessionClass.ADMIN, T0 + 100, engineConfig(1, 2, G, CEILING, 64), 0);
        apply(svc, ClusterSessionClass.FORWARDER, T0 + 200, durableCreate(7, 107, 7, 0, 60_000, 1), 128);
        assertEquals("non-vacuous: the writer holds state", 0, svc.failFast.get());
        assertTrue("non-vacuous: an order rests", !svc.engine().getEngine(1).isBidEmpty()
                || !svc.engine().getEngine(1).isAskEmpty());
        return svc;
    }

    private static void apply(final LaunchModeServices.Service svc, final ClusterSessionClass c, final long timestamp,
                              final byte[] frame, final int termOffset) {
        svc.service.onSessionMessage(TestAuth.session(1, c), timestamp, new UnsafeBuffer(frame), 0, frame.length,
                header(termOffset, 128));
    }

    /** The image the production write site produces. */
    private static byte[] encoded(final LaunchModeServices.Service svc) {
        final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        final int len = svc.service.encodeSnapshot(buf);
        return Arrays.copyOf(buf.byteArray(), len);
    }

    /** The unit byte of a sealed image (just before the log time). */
    private static byte unitByte(final byte[] image) {
        return image[image.length - SnapshotCodec.LOG_TIME_LENGTH - SnapshotCodec.CLUSTER_TIME_UNIT_LENGTH];
    }

    /** {@code image} with its unit byte set to {@code code} and its CRC32C resealed. */
    private static byte[] withUnitByte(final byte[] image, final byte code) {
        final byte[] out = image.clone();
        out[out.length - SnapshotCodec.LOG_TIME_LENGTH - SnapshotCodec.CLUSTER_TIME_UNIT_LENGTH] = code;
        final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(out, SnapshotCodec.ENVELOPE_HEADER_LENGTH, out.length - SnapshotCodec.ENVELOPE_HEADER_LENGTH);
        new UnsafeBuffer(out).putInt(SnapshotCodec.ENVELOPE_CRC_OFFSET, (int) crc.getValue());
        return out;
    }

    /** A fresh member configured {@code us}, its container reporting MICROSECONDS, restoring {@code image}. */
    private static LaunchModeServices.Service restoring() {
        final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
        svc.service.clusterTimeUnit(configuredUs());
        svc.service.restoreRepublish = false;
        return svc;
    }

    private static void restore(final LaunchModeServices.Service svc, final byte[] image) {
        svc.service.restoreSnapshot(new EpochHelloNode.OneShotSource(image), NoOpIdleStrategy.INSTANCE, 4_096L,
                TimeUnit.MICROSECONDS);
    }

    @Test
    public void theWriterRecordsTheUnitItBound() {
        final byte[] image = encoded(writer(configuredUs(), TimeUnit.MICROSECONDS));
        assertEquals(SnapshotCodec.UNIT_MICROSECONDS, unitByte(image));
        assertEquals(TimeUnit.MICROSECONDS, SnapshotCodec.clusterTimeUnit(new UnsafeBuffer(image), 0, image.length));
    }

    /** Control: a member bound to another unit (no configured unit to stop it) writes that unit's byte. */
    @Test
    public void controlAWriterBoundToMillisecondsWritesTheMillisecondByte() {
        final byte[] image = encoded(writer(null, TimeUnit.MILLISECONDS));
        assertEquals(SnapshotCodec.UNIT_MILLISECONDS, unitByte(image));
    }

    @Test
    public void anImageOfAnotherUnitIsRefusedByNameAndNothingIsInstalled() {
        final byte[] micros = encoded(writer(configuredUs(), TimeUnit.MICROSECONDS));
        final byte[] millis = withUnitByte(micros, SnapshotCodec.UNIT_MILLISECONDS);
        final LaunchModeServices.Service svc = restoring();
        final IllegalStateException[] thrown = new IllegalStateException[1];
        final String stderr = LaunchModeServices.stderrOf(() -> thrown[0] = assertThrows(IllegalStateException.class,
                () -> restore(svc, millis)));
        assertEquals("[SNAPSHOT] refused: the image's cluster time unit MILLISECONDS != bound MICROSECONDS (snapshot);"
                + " nothing was installed", thrown[0].getMessage());
        assertTrue(stderr, stderr.contains("CRITICAL: snapshot refused: " + thrown[0].getMessage()));
        assertEquals("the member runs its FATAL seam", 1, svc.failFast.get());
        assertTrue("nothing installed", svc.engine().isVirgin());
        assertEquals("nothing installed", 0L, svc.engine().logTime());
    }

    /** Control: the same image with the bound unit's byte restores, so the refusal above is the byte alone. */
    @Test
    public void controlTheSameStateWithTheBoundUnitRestores() {
        final LaunchModeServices.Service writer = writer(configuredUs(), TimeUnit.MICROSECONDS);
        final byte[] micros = encoded(writer);
        final LaunchModeServices.Service svc = restoring();
        restore(svc, withUnitByte(withUnitByte(micros, SnapshotCodec.UNIT_MILLISECONDS),
                SnapshotCodec.UNIT_MICROSECONDS));
        assertEquals(0, svc.failFast.get());
        assertEquals(writer.engine().logTime(), svc.engine().logTime());
        assertEquals("the restored member writes the same bytes", Arrays.toString(micros),
                Arrays.toString(encoded(svc)));
    }

    @Test
    public void theByteRoundTripsForEveryUnitAndAnUnknownByteIsCorrupt() {
        final Engine engine = writer(configuredUs(), TimeUnit.MICROSECONDS).engine();
        for (final TimeUnit unit : new TimeUnit[] {TimeUnit.MILLISECONDS, TimeUnit.MICROSECONDS,
                TimeUnit.NANOSECONDS}) {
            final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
            final int len = SnapshotCodec.serialize(engine, unit, buf);
            assertEquals(unit, SnapshotCodec.clusterTimeUnit(buf, 0, len));
            assertEquals(unit, SnapshotCodec.deserialize(buf, 0, len, Engine.deferredUntilConfig()).clusterTimeUnit);
        }
        final byte[] image = encoded(writer(configuredUs(), TimeUnit.MICROSECONDS));
        for (final byte code : new byte[] {0, 4, -1}) {
            final byte[] bad = withUnitByte(image, code);
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> SnapshotCodec.deserialize(new UnsafeBuffer(bad), 0, bad.length, Engine.deferredUntilConfig()));
            assertEquals("[SNAPSHOT] cluster time unit byte " + code + " is not a unit (corrupt snapshot)",
                    e.getMessage());
            final IllegalStateException peek = assertThrows(IllegalStateException.class,
                    () -> SnapshotCodec.clusterTimeUnit(new UnsafeBuffer(bad), 0, bad.length));
            assertEquals(e.getMessage(), peek.getMessage());
        }
        final IllegalArgumentException seconds = assertThrows(IllegalArgumentException.class,
                () -> SnapshotCodec.serialize(engine, TimeUnit.SECONDS, new ExpandableArrayBuffer()));
        assertEquals("[SNAPSHOT] SECONDS is not a cluster time unit", seconds.getMessage());
    }

    /** A corrupt image is reported as corrupt by the unit read, never as a unit. */
    @Test
    public void theUnitReadVerifiesTheEnvelopeFirst() {
        final byte[] image = encoded(writer(configuredUs(), TimeUnit.MICROSECONDS));
        image[image.length - 1] ^= 0x5A; // a log time byte: the CRC no longer matches
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> SnapshotCodec.clusterTimeUnit(new UnsafeBuffer(image), 0, image.length));
        assertEquals("Corrupt durable snapshot", e.getMessage());
    }

    /** The restore path with no unit bound (the bind comes first in onStart; a direct load without it refuses). */
    @Test
    public void aLoadWithNoBoundUnitIsRefused() {
        final byte[] image = encoded(writer(configuredUs(), TimeUnit.MICROSECONDS));
        final LaunchModeServices.Service svc = restoring();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> svc.service.processSnapshotPayload(new UnsafeBuffer(image), 0, image.length));
        assertEquals("[SNAPSHOT] refused: no cluster time unit is bound before the restore", e.getMessage());
        assertTrue("nothing installed", svc.engine().isVirgin());
    }

    private static Header header(final int termOffset, final int frameLength) {
        final Header header = new Header(0, 16);
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[DataHeaderFlyweight.HEADER_LENGTH]);
        buffer.putInt(DataHeaderFlyweight.FRAME_LENGTH_FIELD_OFFSET, frameLength);
        buffer.putInt(DataHeaderFlyweight.TERM_OFFSET_FIELD_OFFSET, termOffset);
        buffer.putInt(DataHeaderFlyweight.TERM_ID_FIELD_OFFSET, 0);
        header.buffer(buffer);
        header.offset(0);
        return header;
    }
}

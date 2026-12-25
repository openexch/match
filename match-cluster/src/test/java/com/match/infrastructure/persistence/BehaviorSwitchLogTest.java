// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.application.engine.NextBuild;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.*;

/**
 * A log with a behaviour switch in it, on a build that has two behaviours: every replay and every restore from an
 * image taken anywhere in it gives the same journal bytes and the same state, and the term of the log is part of it.
 */
public class BehaviorSwitchLogTest {

    /** One step of the log: a term event (a null frame) or an entry. */
    private record Step(long position, int leaderLevel, byte[] frame) {
    }

    /** Terms of an old leader, a refused switch, a new leader, the switch with its ceiling, a bump, and orders between. */
    private static List<Step> log() {
        final List<Step> log = new ArrayList<>();
        log.add(new Step(64, 0, null));
        final byte[][] first = {engineConfig(1, 2, G, 14, 1_000), create(1, 0, 100, 0, 59_000, 2),
                engineConfig(2, 3, G, 15, 1_000), create(2, 0, 101, 1, 59_000, 1)};
        final byte[][] second = {create(3, 0, 102, 0, 58_000, 1), engineConfig(2, 3, G, 15, 1_000),
                create(4, 0, 103, 1, 59_000, 1), engineConfig(3, 3, G, 15, 1_000), create(5, 0, 104, 0, 57_000, 3)};
        long p = 64;
        for (final byte[] f : first) {
            log.add(new Step(p += 128, 0, f));
        }
        log.add(new Step(p += 128, NextBuild.LEVEL, null));
        for (final byte[] f : second) {
            log.add(new Step(p += 128, 0, f));
        }
        return log;
    }

    private static Replica replica() {
        return new Replica(NextBuild.engine(), NextBuild.ORDER_WIRE);
    }

    private static List<byte[]> apply(final Replica r, final List<Step> steps) {
        final List<byte[]> frames = new ArrayList<>();
        for (final Step s : steps) {
            if (s.frame == null) {
                r.h.engine.onLeadershipTerm(s.position, NextBuild.leader(s.leaderLevel));
            } else {
                frames.addAll(r.apply(new Entry(s.frame, s.position, s.position)));
            }
        }
        return frames;
    }

    private static Replica restored(final byte[] image) {
        final Replica r = replica();
        SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, r.h.engine);
        return r;
    }

    private static Engine engineOf(final AppClusteredService s) {
        try {
            final java.lang.reflect.Field f = AppClusteredService.class.getDeclaredField("engine");
            f.setAccessible(true);
            return (Engine) f.get(s);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static int version(final byte[] frame) {
        return new UnsafeBuffer(frame).getShort(6, java.nio.ByteOrder.LITTLE_ENDIAN);
    }

    @Test
    public void theLogDecidesAndEveryRecordCarriesTheVersionOfItsBehaviour() {
        try (Replica r = replica()) {
            final List<Step> log = log();
            final List<byte[]> before = apply(r, log.subList(0, 7));
            assertEquals("the switch under the old leader is refused",
                    List.of(Decision.FRESH, Decision.REJECTED_SWITCH), r.h.decisions);
            assertTrue(before.size() >= 4);
            before.forEach(f -> assertEquals(2, version(f)));
            final List<byte[]> after = apply(r, log.subList(7, log.size()));
            assertEquals(List.of(Decision.FRESH, Decision.REJECTED_SWITCH, Decision.SWITCH, Decision.BUMP),
                    r.h.decisions);
            assertTrue(after.size() >= 5);
            after.forEach(f -> assertEquals(3, version(f)));
            assertEquals(3L, r.h.engine.meIdentity().behaviorVersion());
        }
    }

    /** Snapshot after every step, restore, replay the rest: the same journal bytes and the same final image. */
    @Test
    public void aRestoreAnywhereInTheLogContinuesByteForByte() {
        final List<Step> log = log();
        final byte[] end;
        try (Replica r = replica()) {
            apply(r, log);
            end = r.snapshot();
        }
        for (int cut = 1; cut < log.size(); cut++) {
            try (Replica whole = replica()) {
                apply(whole, log.subList(0, cut));
                final byte[] image = whole.snapshot();
                try (Replica r = restored(image)) {
                    assertArrayEquals("cut " + cut + ": the image again", image, r.snapshot());
                    assertEquals(whole.h.engine.termLevel(), r.h.engine.termLevel());
                    assertEquals(whole.h.engine.termPosition(), r.h.engine.termPosition());
                    assertFramesEqual("cut " + cut, apply(whole, log.subList(cut, log.size())),
                            apply(r, log.subList(cut, log.size())));
                    assertArrayEquals("cut " + cut + ": the end", end, r.snapshot());
                }
            }
        }
    }

    /**
     * A reader that starts at an image can be handed term events the image already holds. They change nothing: an
     * older leader's level does not come back, and the switch is judged as on the member that never restarted.
     */
    @Test
    public void aRepeatedOlderTermEventAfterARestoreChangesNothing() {
        final List<Step> log = log();
        final int cut = 7; // orders, then the new leader's term, then one order
        try (Replica whole = replica()) {
            apply(whole, log.subList(0, cut));
            try (Replica r = restored(whole.snapshot())) {
                final byte[] image = r.snapshot();
                assertFalse(r.h.engine.onLeadershipTerm(64, NextBuild.leader(0)));
                assertFalse("the newest one again", r.h.engine.onLeadershipTerm(r.h.engine.termPosition(),
                        NextBuild.leader(0)));
                assertEquals(NextBuild.LEVEL, r.h.engine.termLevel());
                assertArrayEquals(image, r.snapshot());
                assertFramesEqual("the rest", apply(whole, log.subList(cut, log.size())),
                        apply(r, log.subList(cut, log.size())));
                assertArrayEquals(whole.snapshot(), r.snapshot());
                assertTrue(r.h.decisions.contains(Decision.SWITCH));
            }
        }
    }

    /** As above through the service: the repeated event moves neither the term nor the log time, and sends nothing. */
    @Test
    public void theServiceAppliesATermEventOncePerPosition() {
        final byte[] image;
        try (Replica r = replica()) {
            apply(r, log().subList(0, 7));
            image = r.snapshot();
        }
        final AppClusteredService s = AppClusteredService.withEngine(NextBuild.engine());
        s.failFast = () -> { throw new AssertionError("failFast"); };
        final MeStubCluster cluster = new MeStubCluster();
        MeStubCluster.attach(s, cluster);
        final Engine engine = engineOf(s);
        SnapshotCodec.deserialize(new UnsafeBuffer(image), 0, image.length, engine);
        final long position = engine.termPosition();
        final long logTime = engine.logTime();
        final int timers = cluster.schedules.size();
        s.onNewLeadershipTermEvent(1, 64, logTime + 5_000, 0, 0, 7, TimeUnit.MICROSECONDS,
                NextBuild.leader(0).appVersion());
        assertEquals(NextBuild.LEVEL, engine.termLevel());
        assertEquals(position, engine.termPosition());
        assertEquals("no log time", logTime, engine.logTime());
        assertEquals("no timer", timers, cluster.schedules.size());
        s.onNewLeadershipTermEvent(3, position + 4_096, logTime + 5_000, 0, 0, 7, TimeUnit.MICROSECONDS,
                NextBuild.leader(0).appVersion());
        assertEquals("a new term counts", 0, engine.termLevel());
        assertEquals(position + 4_096, engine.termPosition());
        assertEquals(logTime + 5_000, engine.logTime());
    }

    /** The frames the service encodes itself (heartbeat, open orders, journal head) carry the recorded order wire. */
    @Test
    public void theServicesOwnFramesFollowTheRecordedBehaviour() {
        final AppClusteredService s = AppClusteredService.withEngine(NextBuild.engine());
        s.failFast = () -> { throw new AssertionError("failFast"); };
        final MeStubCluster cluster = new MeStubCluster();
        s.onStart(cluster, null);
        s.onRoleChange(cluster.role);
        s.onNewLeadershipTermEvent(1, cluster.nextPosition(), cluster.time, 0, 0, 7, TimeUnit.MICROSECONDS,
                NextBuild.leader(NextBuild.LEVEL).appVersion());
        final JournalHeadRequestTest.Client forwarder = new JournalHeadRequestTest.Client(31);
        cluster.sessions.add(forwarder);
        s.onSessionOpen(forwarder, cluster.time);
        final io.aeron.cluster.service.ClientSession admin =
                TestAuth.session(5, com.openexchange.cluster.auth.ClusterSessionClass.ADMIN);

        send(s, cluster, admin, engineConfig(1, 2, G, 14, 1_000));
        assertEquals(java.util.Set.of(14), ownFrames(s, cluster, forwarder));
        send(s, cluster, admin, engineConfig(2, 3, G, 15, 1_000));
        assertEquals(3L, engineOf(s).meIdentity().behaviorVersion());
        final JournalHeadRequestTest.Client later = new JournalHeadRequestTest.Client(32);
        cluster.sessions.add(later);
        s.onSessionOpen(later, cluster.time);
        assertEquals(java.util.Set.of(15), ownFrames(s, cluster, later));
        s.onTerminate(cluster);
    }

    /** Before a genesis the next build writes the lowest wire, as this build does; a genesis at behaviour 3 moves it. */
    @Test
    public void beforeAGenesisTheServicesOwnFramesCarryTheLowestWire() {
        final AppClusteredService s = AppClusteredService.withEngine(NextBuild.engine());
        s.failFast = () -> { throw new AssertionError("failFast"); };
        final MeStubCluster cluster = new MeStubCluster();
        s.onStart(cluster, null);
        s.onRoleChange(cluster.role);
        s.onNewLeadershipTermEvent(1, cluster.nextPosition(), cluster.time, 0, 0, 7, TimeUnit.MICROSECONDS,
                NextBuild.leader(NextBuild.LEVEL).appVersion());
        final JournalHeadRequestTest.Client forwarder = new JournalHeadRequestTest.Client(31);
        cluster.sessions.add(forwarder);
        s.onSessionOpen(forwarder, cluster.time);
        assertEquals("heartbeat, open orders and journal head", java.util.Set.of(14), ownFrames(s, cluster, forwarder));

        send(s, cluster, TestAuth.session(5, com.openexchange.cluster.auth.ClusterSessionClass.ADMIN),
                engineConfig(1, 3, G, 15, 1_000));
        assertEquals(3L, engineOf(s).meIdentity().behaviorVersion());
        final JournalHeadRequestTest.Client later = new JournalHeadRequestTest.Client(32);
        cluster.sessions.add(later);
        s.onSessionOpen(later, cluster.time);
        assertEquals(java.util.Set.of(15), ownFrames(s, cluster, later));
        s.onTerminate(cluster);
    }

    private static void send(final AppClusteredService s, final MeStubCluster cluster,
                             final io.aeron.cluster.service.ClientSession session, final byte[] frame) {
        s.onSessionMessage(session, cluster.time, new UnsafeBuffer(frame), 0, frame.length,
                JournalHeadRequestTest.header(cluster.nextPosition()));
    }

    /** The versions of a heartbeat, an OpenOrdersSnapshot and a JournalHead, all of which {@code session} must get. */
    private static java.util.Set<Integer> ownFrames(final AppClusteredService s, final MeStubCluster cluster,
                                                    final JournalHeadRequestTest.Client session) {
        session.offered.clear();
        s.onTimerEvent(s.currentFlushTimerId(), cluster.time); // the hello of a new session
        send(s, cluster, session, MeSessionAuthorityTest.openOrdersRequest(1));
        send(s, cluster, session, JournalHeadRequestTest.headRequest(1, 2));
        s.onTimerEvent(s.currentFlushTimerId(), cluster.time);
        final java.util.Set<Integer> templates = new java.util.TreeSet<>();
        final java.util.Set<Integer> versions = new java.util.TreeSet<>();
        for (final byte[] f : session.offered) {
            templates.add((int) new UnsafeBuffer(f).getShort(2, java.nio.ByteOrder.LITTLE_ENDIAN));
            versions.add(version(f));
        }
        assertTrue("templates " + templates, templates.containsAll(List.of(
                com.match.infrastructure.generated.ClusterHeartbeatDecoder.TEMPLATE_ID,
                com.match.infrastructure.generated.OpenOrdersSnapshotDecoder.TEMPLATE_ID,
                com.match.infrastructure.generated.JournalHeadDecoder.TEMPLATE_ID)));
        return versions;
    }

    /** An image that records the next behaviour or ceiling restores on this build and then stops the member. */
    @Test
    public void thisBuildDoesNotServeAnImageOfTheNextBehaviour() {
        final byte[] image;
        try (Replica r = replica()) {
            apply(r, log());
            image = r.snapshot();
        }
        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        final String err = LaunchModeServices.stderrOf(() -> node.load(image));
        assertTrue(err, node.failFast.get() >= 1);
        assertTrue(err, err.contains("CRITICAL"));
    }

    @Test
    public void aTermOutOfRangeIsACorruptImage() {
        final byte[] image;
        try (Replica r = replica()) {
            apply(r, log().subList(0, 3));
            image = r.snapshot();
        }
        final int at = image.length - SnapshotCodec.TIME_TRAILER_FIXED_LENGTH + 4;
        final long[][] bad = {{-2, -1}, {-1, 0}, {64, -1}, {64, 65_536}, {Long.MIN_VALUE, 0}};
        for (final long[] term : bad) {
            final byte[] changed = image.clone();
            final UnsafeBuffer b = new UnsafeBuffer(changed);
            b.putLong(at, term[0]);
            b.putInt(at + 8, (int) term[1]);
            final byte[] sealed = LaunchModeServices.withLogTime(changed, LaunchModeServices.logTimeOf(changed));
            final Engine target = NextBuild.engine();
            final String why = assertThrows(Arrays.toString(term), IllegalStateException.class,
                    () -> SnapshotCodec.deserialize(new UnsafeBuffer(sealed), 0, sealed.length, target)).getMessage();
            assertTrue(why, why.contains("leadership term out of range"));
            assertTrue("nothing installed", target.isVirgin());
            assertEquals(-1L, target.termPosition());
        }
    }

    /** Before the genesis the image carries the term too: the first config may come after a restore. */
    @Test
    public void aVirginImageCarriesTheTerm() {
        final Engine engine = NextBuild.inTermOf(NextBuild.engine(), 64, NextBuild.LEVEL);
        final ExpandableArrayBuffer buf = new ExpandableArrayBuffer();
        final int length = SnapshotCodec.serialize(engine, TimeUnit.MICROSECONDS, buf);
        final Engine back = NextBuild.engine();
        SnapshotCodec.deserialize(buf, 0, length, back);
        assertEquals(64L, back.termPosition());
        assertEquals(NextBuild.LEVEL, back.termLevel());
    }
}

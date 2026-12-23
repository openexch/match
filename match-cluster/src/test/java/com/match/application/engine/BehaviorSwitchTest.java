// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.infrastructure.mejournal.generated.EngineConfigDecoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.nio.ByteOrder;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.*;
import static org.junit.Assert.*;

/**
 * The live switch: an EngineConfig with the recorded behaviour + 1. The accept path runs on {@link NextBuild}, since
 * this build has one behaviour. A genesis is judged by the same rule.
 */
public class BehaviorSwitchTest {

    private static int versionOf(final byte[] frame) {
        return new UnsafeBuffer(frame).getShort(6, ByteOrder.LITTLE_ENDIAN) & 0xFFFF;
    }

    /** A harness past the genesis at behaviour 2, ceiling 14, in a term whose leader runs {@code level}. */
    private static BehaviourTwoHarness past(final Engine engine, final int level) {
        final BehaviourTwoHarness h = new BehaviourTwoHarness(NextBuild.inTermOf(engine, 32L, level));
        assertEquals(Decision.FRESH, h.apply(fresh2(), 64L));
        assertEquals(1, h.drain().size());
        return h;
    }

    private static BehaviourTwoHarness next(final int level) {
        return past(NextBuild.engine(), level);
    }

    /** The replicated state a config decision may move. */
    private static String state(final Engine e) {
        return e.getEngineConfig().describe() + " " + e.meIdentity() + " next=" + e.meIdentity().nextJournalSeq()
                + " behaviour=" + e.meIdentity().behaviorVersion() + " term=" + e.termPosition() + "/" + e.termLevel();
    }

    @Test
    public void oneStepUpIsRecordedJournaledAndStampedWithTheNewVersions() {
        try (BehaviourTwoHarness h = next(NextBuild.LEVEL)) {
            assertEquals("at behaviour 2", 14, h.engine.versions().orderWire());
            assertEquals(2, h.engine.versions().meJournal());

            assertEquals(Decision.SWITCH, h.apply(config(2, 3, G, 15, 50_000), 192L));
            final EngineConfigState recorded = h.engine.getEngineConfig();
            assertEquals(3L, recorded.behaviorVersion);
            assertEquals(2L, recorded.configVersion);
            assertEquals("the ceiling rose with it", 15L, recorded.maxWireVersion);
            assertEquals(3L, h.engine.meIdentity().behaviorVersion());
            assertEquals("the epoch stays", G, h.engine.meIdentity().meEpoch());
            assertEquals("journalSeq 2 consumed", 3L, h.engine.meIdentity().nextJournalSeq());
            assertEquals(1, h.sm.switchCount());
            assertEquals(0, h.sm.bumpCount());
            assertEquals(0, h.failFast.get());

            final List<byte[]> frames = h.drain();
            assertEquals("one record 5", 1, frames.size());
            assertEquals("in the journal version of the new behaviour", 3, versionOf(frames.get(0)));
            final EngineConfigDecoder r5 = record5(frames.get(0));
            assertEquals(2L, r5.journalSeq());
            assertEquals(G, r5.meEpoch());
            assertEquals(3L, r5.behaviorVersion());
            assertEquals("SWITCH", EngineConfigStateMachine.JOURNAL_DECISION_SWITCH, r5.decisionRaw());
            assertEquals(2, EngineConfigStateMachine.JOURNAL_DECISION_SWITCH);

            assertEquals(15, h.engine.versions().orderWire());
            assertEquals(3, h.engine.versions().meJournal());
        }
    }

    /** The genesis record and a bump before the switch carry the versions of behaviour 2, on a build that has both. */
    @Test
    public void beforeTheSwitchTheRecordsCarryTheOldVersion() {
        try (BehaviourTwoHarness h = new BehaviourTwoHarness(
                NextBuild.inTermOf(NextBuild.engine(), 32L, NextBuild.LEVEL))) {
            assertEquals("before a config: the first row", 14, h.engine.versions().orderWire());
            assertEquals(2, h.engine.versions().meJournal());
            h.apply(fresh2(), 64L);
            h.apply(config(2, 2, G, 14, 50_000), 128L);
            final List<byte[]> frames = h.drain();
            assertEquals(2, frames.size());
            for (final byte[] f : frames) {
                assertEquals(2, versionOf(f));
            }
        }
    }

    @Test
    public void afterTheSwitchTheOldRowsJudgeAgainstTheNewBehaviour() {
        try (BehaviourTwoHarness h = next(NextBuild.LEVEL)) {
            assertEquals(Decision.SWITCH, h.apply(config(2, 3, G, 15, 50_000), 192L));
            h.drain();
            final String after = state(h.engine);
            assertEquals(Decision.DUPLICATE, h.apply(config(2, 3, G, 15, 50_000), 256L));
            assertEquals(Decision.STALE, h.apply(config(2, 2, G, 15, 50_000), 320L));
            assertEquals("never down", Decision.REJECTED_DOWNGRADE, h.apply(config(3, 2, G, 15, 50_000), 384L));
            assertEquals("one behaviour nobody up to the leader has", Decision.REJECTED_SWITCH,
                    h.apply(config(3, 4, G, 15, 50_000), 448L));
            assertEquals(after, state(h.engine));
            assertTrue(h.drain().isEmpty());
            assertEquals("a later bump keeps the behaviour", Decision.BUMP, h.apply(config(3, 3, G, 15, 50_000), 512L));
            assertEquals(3L, h.engine.meIdentity().behaviorVersion());
            assertEquals(15L, h.engine.getEngineConfig().maxWireVersion);
            assertEquals(0, h.failFast.get());
        }
    }

    @Test
    public void aStepUpUnderAnyOtherChangeIsRefusedForThatChange() {
        try (BehaviourTwoHarness h = next(NextBuild.LEVEL)) {
            final String before = state(h.engine);
            assertEquals(Decision.STALE, h.apply(config(1, 3, G, 14, 50_000), 128L));
            assertEquals("a jump", Decision.REJECTED_SWITCH, h.apply(config(2, 4, G, 14, 50_000), 192L));
            assertEquals(Decision.REJECTED_GENESIS, h.apply(config(2, 3, G2, 14, 50_000), 256L));
            assertEquals(Decision.REJECTED_CHANGE, h.apply(config(2, 3, G, 14, 49_999), 320L));
            assertEquals(Decision.REJECTED_CHANGE, h.apply(config(2, 3, G, 14, 50_000,
                    EngineConfigState.IMPL_ARRAY, 99, 0), 384L));
            assertEquals("a ceiling jump", Decision.REJECTED_CEILING_RAISED,
                    h.apply(config(2, 3, G, 16, 50_000), 512L));
            assertEquals(before, state(h.engine));
            assertTrue("nothing journaled", h.drain().isEmpty());
            assertEquals(Decision.BUMP, h.apply(config(2, 2, G, 15, 50_000), 576L));
            assertEquals(Decision.REJECTED_CEILING_LOWERED, h.apply(config(3, 3, G, 14, 50_000), 640L));
            assertEquals(2L, h.engine.meIdentity().behaviorVersion());
            assertEquals(0, h.failFast.get());
        }
    }

    @Test
    public void theBehaviourAndTheCeilingMayRiseInOneCommand() {
        try (BehaviourTwoHarness h = next(NextBuild.LEVEL)) {
            assertEquals(Decision.SWITCH, h.apply(config(2, 3, G, 15, 50_000), 192L));
            assertEquals(15L, h.engine.getEngineConfig().maxWireVersion);
            assertEquals("one record, one journalSeq", 1, h.drain().size());
            assertEquals(3L, h.engine.meIdentity().nextJournalSeq());
        }
    }

    /** Under a leader below the level that brought the step, both builds refuse it and hold the same state. */
    @Test
    public void underAnOldLeaderBothBuildsRefuse() {
        try (BehaviourTwoHarness older = past(Engine.deferredUntilConfig(), 0); BehaviourTwoHarness newer = next(0)) {
            for (final BehaviourTwoHarness h : List.of(older, newer)) {
                assertEquals(Decision.REJECTED_SWITCH, h.apply(config(2, 3, G, 14, 50_000), 192L));
                assertEquals(Decision.REJECTED_CEILING_RAISED, h.apply(config(2, 2, G, 15, 50_000), 256L));
                assertEquals("a jump of the ceiling", Decision.REJECTED_CEILING_RAISED,
                        h.apply(config(2, 2, G, 16, 50_000), 320L));
                assertTrue(h.drain().isEmpty());
                assertEquals(0, h.failFast.get());
            }
            assertEquals(state(older.engine), state(newer.engine));
        }
    }

    /** Under a later leader this build stops, before anything changes: no state, no record, and the exit hook once. */
    @Test
    public void underALaterLeaderAnUnknownStepStopsTheMemberBeforeARecord() {
        for (final EngineConfigState step : List.of(config(2, 3, G, 14, 50_000), config(2, 2, G, 15, 50_000),
                config(2, 3, G, 15, 50_000))) {
            try (BehaviourTwoHarness h = past(Engine.deferredUntilConfig(), 1)) {
                final String before = state(h.engine);
                assertEquals(Decision.STOPPED, h.apply(step, 192L));
                assertEquals("the exit hook ran once", 1, h.failFast.get());
                assertEquals(before, state(h.engine));
                assertTrue("no record 5", h.drain().isEmpty());
                assertEquals(1, h.sm.acceptedCount());
            }
        }
    }

    /** What every build refuses stays a refusal under a later leader: a member does not stop for it. */
    @Test
    public void underALaterLeaderAJumpOrADowngradeStillRefuses() {
        try (BehaviourTwoHarness h = past(Engine.deferredUntilConfig(), 1)) {
            assertEquals(Decision.REJECTED_SWITCH, h.apply(config(2, 4, G, 14, 50_000), 192L));
            assertEquals(Decision.REJECTED_CEILING_RAISED, h.apply(config(2, 2, G, 16, 50_000), 256L));
            assertEquals(Decision.REJECTED_GENESIS, h.apply(config(2, 3, G2, 14, 50_000), 320L));
            assertEquals(0, h.failFast.get());
        }
    }

    /** The term counts at the command's own position: a leader change moves the answer, a repeated event does not. */
    @Test
    public void theTermAtTheCommandDecides() {
        try (BehaviourTwoHarness h = next(0)) {
            assertEquals(Decision.REJECTED_SWITCH, h.apply(config(2, 3, G, 15, 50_000), 192L));
            assertTrue(h.engine.onLeadershipTerm(256L, NextBuild.leader(1)));
            assertFalse("the older event again", h.engine.onLeadershipTerm(32L, NextBuild.leader(0)));
            assertFalse("the same event again", h.engine.onLeadershipTerm(256L, NextBuild.leader(0)));
            assertEquals(1, h.engine.termLevel());
            assertEquals(256L, h.engine.termPosition());
            assertEquals(Decision.SWITCH, h.apply(config(2, 3, G, 15, 50_000), 320L));
        }
    }

    @Test
    public void theIdentityTakesOneStepOnly() {
        final MeIdentity unbound = new MeIdentity();
        assertThrows(IllegalStateException.class, () -> unbound.switchBehavior(1));
        try (BehaviourTwoHarness h = next(1)) {
            assertThrows(IllegalStateException.class, () -> h.engine.meIdentity().switchBehavior(4));
            assertThrows(IllegalStateException.class, () -> h.engine.meIdentity().switchBehavior(2));
            assertEquals(2L, h.engine.meIdentity().behaviorVersion());
        }
    }

    // ---- the genesis ----

    /** A harness before the genesis, in a term whose leader runs {@code level} (-1: before the first term event). */
    private static BehaviourTwoHarness virgin(final Engine engine, final int level) {
        return new BehaviourTwoHarness(level < 0 ? engine : NextBuild.inTermOf(engine, 32L, level));
    }

    private static final List<EngineConfigState> LATER_GENESES = List.of(config(1, 3, G, 14, 50_000),
            config(1, 2, G, 15, 50_000), config(1, 3, G, 15, 50_000));

    /** Nothing created, bound, counted as accepted or journaled. */
    private static void assertNoGenesis(final BehaviourTwoHarness h) {
        assertTrue("no engines", h.engine.getEngines().isEmpty());
        assertNull("nothing recorded", h.engine.getEngineConfig());
        assertFalse("no identity", h.engine.meIdentity().isBound());
        assertTrue("still virgin", h.engine.isVirgin());
        assertTrue("nothing journaled", h.drain().isEmpty());
        assertEquals(0, h.sm.acceptedCount());
    }

    @Test
    public void aGenesisIsAcceptedUnderALeaderThatCarriesIt() {
        for (final EngineConfigState genesis : List.of(config(1, 2, G, 15, 50_000), config(1, 3, G, 15, 50_000))) {
            try (BehaviourTwoHarness h = virgin(NextBuild.engine(), NextBuild.LEVEL)) {
                assertEquals(genesis.describe(), Decision.FRESH, h.apply(genesis, 64L));
                assertEquals(genesis.behaviorVersion, h.engine.meIdentity().behaviorVersion());
                assertEquals(genesis.maxWireVersion, h.engine.getEngineConfig().maxWireVersion);
                final List<byte[]> frames = h.drain();
                assertEquals(1, frames.size());
                final BehaviorVersions.Row row = NextBuild.TABLE.row(genesis.behaviorVersion);
                assertEquals("record 5 in its behaviour's version", row.meJournal(), versionOf(frames.get(0)));
                assertEquals(row.orderWire(), h.engine.versions().orderWire());
                assertEquals(0, h.failFast.get());
            }
        }
    }

    /** What level 0 carries is accepted in every term by both builds, and before the first term event. */
    @Test
    public void theFirstGenesisIsAcceptedByBothBuildsAtEveryLevel() {
        for (int level = -1; level <= 1; level++) {
            try (BehaviourTwoHarness older = virgin(Engine.deferredUntilConfig(), level);
                 BehaviourTwoHarness newer = virgin(NextBuild.engine(), level)) {
                assertEquals("level " + level, Decision.FRESH, older.apply(fresh2(), 64L));
                assertEquals("level " + level, Decision.FRESH, newer.apply(fresh2(), 64L));
                assertEquals(state(older.engine), state(newer.engine));
            }
        }
    }

    /** Under a leader that does not carry it, and before any term event, both builds refuse. */
    @Test
    public void aGenesisTheLeaderDoesNotCarryIsRefusedByBothBuilds() {
        for (final EngineConfigState genesis : LATER_GENESES) {
            for (int level = -1; level <= 0; level++) {
                try (BehaviourTwoHarness older = virgin(Engine.deferredUntilConfig(), level);
                     BehaviourTwoHarness newer = virgin(NextBuild.engine(), level)) {
                    for (final BehaviourTwoHarness h : List.of(older, newer)) {
                        assertEquals("level " + level + " " + genesis.describe(), Decision.REJECTED_INVALID,
                                h.apply(genesis, 64L));
                        assertNoGenesis(h);
                        assertEquals(0, h.failFast.get());
                        assertEquals("a good genesis still goes", Decision.FRESH, h.apply(fresh2(), 128L));
                    }
                }
            }
        }
        // Unknown to the next build too, at its own level and below it.
        for (int level = 0; level <= NextBuild.LEVEL; level++) {
            try (BehaviourTwoHarness h = virgin(NextBuild.engine(), level)) {
                assertEquals(Decision.REJECTED_INVALID, h.apply(config(1, 4, G, 14, 50_000), 64L));
                assertEquals(Decision.REJECTED_INVALID, h.apply(config(1, 2, G, 16, 50_000), 128L));
                assertNoGenesis(h);
                assertEquals(0, h.failFast.get());
            }
        }
    }

    @Test
    public void underALaterLeaderAnUnknownGenesisStopsTheMemberWithNothingCreated() {
        for (final EngineConfigState genesis : LATER_GENESES) {
            try (BehaviourTwoHarness h = virgin(Engine.deferredUntilConfig(), 1)) {
                assertEquals(genesis.describe(), Decision.STOPPED, h.apply(genesis, 64L));
                assertEquals("the exit hook ran once", 1, h.failFast.get());
                assertNoGenesis(h);
                assertEquals("a stop is not a refusal", 0, h.sm.rejectCount());
            }
        }
    }

    /** What every build refuses at a genesis is refused under a later leader too: no member stops for it. */
    @Test
    public void underALaterLeaderAGenesisOnANonVirginEngineIsRefusedNotStopped() {
        for (final EngineConfigState genesis : LATER_GENESES) {
            try (BehaviourTwoHarness h = virgin(Engine.deferredUntilConfig(), 1)) {
                h.engine.setOrderIdGenerator(7L);
                assertFalse(h.engine.isVirgin());
                assertEquals(genesis.describe(), Decision.REJECTED_INVALID, h.apply(genesis, 64L));
                assertEquals(1, h.sm.nonVirginGenesisCount());
                assertNull(h.engine.getEngineConfig());
                assertTrue(h.drain().isEmpty());
                assertEquals("no stop", 0, h.failFast.get());
            }
            try (BehaviourTwoHarness h = virgin(Engine.deferredUntilConfig(), 1)) {
                assertEquals("structure first", Decision.REJECTED_INVALID, h.apply(config(1, 3, 0, 15, 50_000), 64L));
                assertEquals(0, h.failFast.get());
            }
        }
    }

    // ---- the ceiling covers the behaviour's order wire (behaviour 3 of the next build writes 15) ----

    @Test
    public void aSwitchUnderACeilingBelowItsWireIsRefused() {
        try (BehaviourTwoHarness h = next(NextBuild.LEVEL)) {
            final String before = state(h.engine);
            assertEquals(Decision.REJECTED_SWITCH, h.apply(config(2, 3, G, 14, 50_000), 192L));
            assertEquals(before, state(h.engine));
            assertTrue("nothing journaled", h.drain().isEmpty());
            assertEquals(0, h.failFast.get());
            assertEquals("with the raise", Decision.SWITCH, h.apply(config(2, 3, G, 15, 50_000), 256L));
        }
    }

    @Test
    public void aSwitchAfterASeparateRaiseIsAccepted() {
        try (BehaviourTwoHarness h = next(NextBuild.LEVEL)) {
            assertEquals(Decision.BUMP, h.apply(config(2, 2, G, 15, 50_000), 192L));
            assertEquals(Decision.SWITCH, h.apply(config(3, 3, G, 15, 50_000), 256L));
            assertEquals(3L, h.engine.meIdentity().behaviorVersion());
            assertEquals(2, h.drain().size());
        }
    }

    /** The build that knows the behaviour refuses; one that does not cannot tell and stops under the later leader. */
    @Test
    public void aGenesisUnderACeilingBelowItsWireIsRefused() {
        try (BehaviourTwoHarness h = virgin(NextBuild.engine(), NextBuild.LEVEL);
             BehaviourTwoHarness older = virgin(Engine.deferredUntilConfig(), NextBuild.LEVEL)) {
            assertEquals(Decision.REJECTED_INVALID, h.apply(config(1, 3, G, 14, 50_000), 64L));
            assertNoGenesis(h);
            assertEquals(0, h.failFast.get());
            assertEquals(Decision.STOPPED, older.apply(config(1, 3, G, 14, 50_000), 64L));
            assertNoGenesis(older);
            assertEquals(Decision.FRESH, h.apply(config(1, 3, G, 15, 50_000), 128L));
        }
    }
}

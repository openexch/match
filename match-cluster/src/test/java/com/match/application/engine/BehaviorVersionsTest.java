// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.engine.BehaviorVersions.Row;
import com.match.application.engine.BehaviorVersions.Verdict;
import org.junit.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.junit.Assert.*;

/** The version table: what this build writes at each behaviour, and how a build judges a step it may not know. */
public class BehaviorVersionsTest {

    /** Two builds on: behaviour 4 at member level 2. */
    private static final BehaviorVersions BUILD_AFTER_NEXT = new BehaviorVersions(2,
            NextBuild.TABLE.row(2), NextBuild.TABLE.row(3), new Row(4, 16, 3, 2));

    @Test
    public void thisBuildHasOneRowWithTheVersionsOfItsOneEncoderSet() {
        assertArrayEquals(new int[] {2}, BehaviorVersions.PRODUCTION.behaviors());
        assertEquals(new Row(2, 14, 2, 0), BehaviorVersions.PRODUCTION.newest());
        assertEquals("the order-schema encoders write the row's version",
                com.match.infrastructure.generated.MessageHeaderEncoder.SCHEMA_VERSION,
                BehaviorVersions.PRODUCTION.newest().orderWire());
        assertEquals("the ME journal encoders write the row's version",
                com.match.infrastructure.mejournal.generated.MessageHeaderEncoder.SCHEMA_VERSION,
                BehaviorVersions.PRODUCTION.newest().meJournal());
        assertEquals(0b10L, BehaviorVersions.PRODUCTION.mask());
        assertEquals(0b110L, NextBuild.TABLE.mask());
    }

    @Test
    public void theRowOfTheRecordedBehaviourDecidesAndTheFirstBeforeAConfig() {
        assertEquals(BehaviorVersions.PRODUCTION.row(0), NextBuild.TABLE.row(0));
        assertEquals(14, NextBuild.TABLE.row(0).orderWire());
        assertEquals(2, NextBuild.TABLE.row(0).meJournal());
        assertEquals(14, NextBuild.TABLE.row(2).orderWire());
        assertEquals(2, NextBuild.TABLE.row(2).meJournal());
        assertEquals(15, NextBuild.TABLE.row(3).orderWire());
        assertEquals(3, NextBuild.TABLE.row(3).meJournal());
        assertThrows(IllegalStateException.class, () -> BehaviorVersions.PRODUCTION.row(3));
    }

    @Test
    public void aBuildThatKnowsTheStepWaitsForALeaderThatCarriesIt() {
        assertEquals("no term seen", Verdict.REFUSE, NextBuild.TABLE.judgeBehavior(3, -1));
        assertEquals(Verdict.REFUSE, NextBuild.TABLE.judgeBehavior(3, 0));
        assertEquals(Verdict.ACCEPT, NextBuild.TABLE.judgeBehavior(3, 1));
        assertEquals(Verdict.ACCEPT, NextBuild.TABLE.judgeBehavior(3, 2));
        assertEquals(Verdict.REFUSE, NextBuild.TABLE.judgeOrderWire(15, 0));
        assertEquals(Verdict.ACCEPT, NextBuild.TABLE.judgeOrderWire(15, 1));
    }

    @Test
    public void aBuildThatDoesNotKnowTheStepStopsOnlyUnderALaterLeader() {
        assertEquals(Verdict.REFUSE, BehaviorVersions.PRODUCTION.judgeBehavior(3, -1));
        assertEquals(Verdict.REFUSE, BehaviorVersions.PRODUCTION.judgeBehavior(3, 0));
        assertEquals(Verdict.STOP, BehaviorVersions.PRODUCTION.judgeBehavior(3, 1));
        assertEquals(Verdict.REFUSE, BehaviorVersions.PRODUCTION.judgeOrderWire(15, 0));
        assertEquals(Verdict.STOP, BehaviorVersions.PRODUCTION.judgeOrderWire(15, 1));
    }

    /** The rule itself: at any leader level no two builds that go on answer differently. */
    @Test
    public void membersOfThreeBuildsThatGoOnAnswerAlike() {
        final BehaviorVersions[] builds = {BehaviorVersions.PRODUCTION, NextBuild.TABLE, BUILD_AFTER_NEXT};
        for (int term = -1; term <= 3; term++) {
            for (int behavior = 3; behavior <= 5; behavior++) {
                final Set<Verdict> goOn = EnumSet.noneOf(Verdict.class);
                final Set<Verdict> wire = EnumSet.noneOf(Verdict.class);
                for (final BehaviorVersions build : builds) {
                    goOn.add(build.judgeBehavior(behavior, term));
                    wire.add(build.judgeOrderWire(12 + behavior, term));
                }
                goOn.remove(Verdict.STOP);
                wire.remove(Verdict.STOP);
                assertTrue("behaviour " + behavior + " in a term of level " + term + ": " + goOn, goOn.size() <= 1);
                assertTrue("ceiling " + (12 + behavior) + " in a term of level " + term + ": " + wire, wire.size() <= 1);
            }
        }
    }

    @Test
    public void aTableThatSkipsOrFallsIsRefused() {
        final Row two = new Row(2, 14, 2, 0);
        for (final Row next : new Row[] {new Row(4, 15, 3, 1), new Row(2, 14, 2, 0), new Row(3, 13, 2, 1),
                new Row(3, 14, 1, 1), new Row(3, 15, 3, 2)}) {
            assertThrows(next.toString(), IllegalArgumentException.class, () -> new BehaviorVersions(1, two, next));
        }
        assertThrows(IllegalArgumentException.class, () -> new BehaviorVersions(0));
    }
}

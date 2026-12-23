// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.openexchange.cluster.MemberCompat;

/**
 * Test-only: the build after this one, one member level up, with behaviour 3 beside behaviour 2. Behaviour 3 writes the
 * next order wire and the next ME journal version, so a frame shows which row stamped it. (Its frames have this build's
 * layout: the row says the version, and only a build that really has the behaviour has other encoders.)
 */
public final class NextBuild {

    public static final int BEHAVIOR = 3;
    public static final int ORDER_WIRE = 15;
    public static final int ME_JOURNAL = 3;
    public static final int LEVEL = BehaviorVersions.LEVEL + 1;

    public static final BehaviorVersions TABLE = new BehaviorVersions(LEVEL,
            BehaviorVersions.PRODUCTION.newest(),
            new BehaviorVersions.Row(BEHAVIOR, ORDER_WIRE, ME_JOURNAL, LEVEL));

    private NextBuild() {
    }

    /** An empty engine of the next build. */
    public static Engine engine() {
        return Engine.deferredUntilConfig(TABLE);
    }

    /** The member version of a leader at {@code level}. */
    public static MemberCompat leader(final int level) {
        return MemberCompat.of(7, level);
    }

    /** {@code engine} after a term event at {@code position} whose leader runs {@code level}. */
    public static Engine inTermOf(final Engine engine, final long position, final int level) {
        engine.onLeadershipTerm(position, leader(level));
        return engine;
    }
}

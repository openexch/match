// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.openexchange.cluster.MemberCompat;

/**
 * Test-only: two stand-ins for the builds of a rolling update, whatever this build's own table says. {@link #OLDER} runs
 * behaviour 2 alone; {@link #TABLE}, one member level up, has behaviour 3 beside it. Here behaviour 3 writes the next order
 * wire and the next ME journal version, so a frame shows which row stamped it. (Its frames have this build's layout: the row
 * says the version, and only a build that really has the behaviour has other encoders.)
 */
public final class NextBuild {

    public static final int BEHAVIOR = 3;
    public static final int ORDER_WIRE = 16;
    public static final int ME_JOURNAL = 4;
    public static final int LEVEL = 1;

    /** The build before it: member level 0, behaviour 2 alone. */
    public static final BehaviorVersions OLDER = new BehaviorVersions(0, new BehaviorVersions.Row(2, 15, 3, 0));

    public static final BehaviorVersions TABLE = new BehaviorVersions(LEVEL, OLDER.newest(),
            new BehaviorVersions.Row(BEHAVIOR, ORDER_WIRE, ME_JOURNAL, LEVEL));

    private NextBuild() {
    }

    /** An empty engine of the next build. */
    public static Engine engine() {
        return Engine.deferredUntilConfig(TABLE);
    }

    /** An empty engine of the older build. */
    public static Engine olderEngine() {
        return Engine.deferredUntilConfig(OLDER);
    }

    /** The member version of a leader at {@code level}. */
    public static MemberCompat leader(final int level) {
        return MemberCompat.of(8, level);
    }

    /** {@code engine} after a term event at {@code position} whose leader runs {@code level}. */
    public static Engine inTermOf(final Engine engine, final long position, final int level) {
        engine.onLeadershipTerm(position, leader(level));
        return engine;
    }
}

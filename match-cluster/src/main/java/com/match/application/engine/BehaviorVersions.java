// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import java.util.List;

/**
 * The one version table of a build: every behaviour it runs, the order wire and the ME journal version that behaviour
 * writes, and the member level that brought it. Egress and journal frames take their version from the row of the
 * RECORDED behaviour ({@link RecordedVersions}), never from the jar, so members on different builds write the same
 * versions at the same log position.
 *
 * <p>{@link #PRODUCTION} is the table of this build. Another table exists only in tests: the constructor is
 * package-private and nothing reads an environment variable or a property.</p>
 *
 * <p><b>A change this build may not know.</b> {@link #judgeBehavior} and {@link #judgeOrderWire} answer from the table
 * and from the member level of the current term's leader, which the log carries. A build knows everything that the
 * levels up to its own brought. So:</p>
 * <ul>
 *   <li>known: {@link Verdict#ACCEPT} when the term's level is at least the level that brought it, else
 *       {@link Verdict#REFUSE};</li>
 *   <li>unknown, term level at most the own one: a higher level brought it, so a build that knows it refuses too:
 *       {@link Verdict#REFUSE};</li>
 *   <li>unknown, term level above the own one: this build cannot tell what the others do: {@link Verdict#STOP}.</li>
 * </ul>
 * <p>No two members that go on have answered differently. This reads an unknown value as one that a higher level
 * brought, so a row is never dropped within a member generation: only a new generation, which starts from a clean
 * genesis, may leave one out.</p>
 */
public final class BehaviorVersions {

    /**
     * One behaviour.
     *
     * @param behavior  the behaviour version
     * @param orderWire the order-schema version of its egress
     * @param meJournal the ME journal schema version of its records
     * @param level     the member level that brought it
     */
    public record Row(int behavior, int orderWire, int meJournal, int level) {
    }

    /** What a member does with a behaviour or a wire ceiling above the recorded one. */
    public enum Verdict { ACCEPT, REFUSE, STOP }

    /** The member level of this build ({@code MatchMemberCompat.MEMBER_COMPAT} takes it from here). */
    public static final int LEVEL = 1;

    /**
     * This build's table. A row with other versions than the row before it needs its own encoders. Behaviour 3 lists up to
     * 500 markets ({@link EngineConfigState#mostListedMarkets}) and is otherwise behaviour 2, with the same versions.
     */
    public static final BehaviorVersions PRODUCTION = new BehaviorVersions(LEVEL, new Row(2, 15, 3, 0),
            new Row(3, 15, 3, 1));

    private final int ownLevel;
    private final List<Row> rows;

    /** Rows in ascending order of behaviour; versions and levels never fall from one row to the next. */
    BehaviorVersions(final int ownLevel, final Row... rows) {
        if (rows.length == 0) {
            throw new IllegalArgumentException("a build runs at least one behaviour");
        }
        for (int i = 0; i < rows.length; i++) {
            final Row r = rows[i];
            if (r.behavior() < 1 || r.behavior() > 63 || r.level() < 0 || r.level() > ownLevel) {
                throw new IllegalArgumentException("row out of range at own level " + ownLevel + ": " + r);
            }
            if (i > 0 && (r.behavior() != rows[i - 1].behavior() + 1 || r.orderWire() < rows[i - 1].orderWire()
                    || r.meJournal() < rows[i - 1].meJournal() || r.level() < rows[i - 1].level())) {
                throw new IllegalArgumentException("row " + r + " does not follow " + rows[i - 1]);
            }
        }
        this.ownLevel = ownLevel;
        this.rows = List.of(rows);
    }

    /**
     * The row of the lowest behaviour, which every build of the member generation has: no row is dropped within one.
     * What is written before a config is recorded is written by it.
     */
    public Row first() {
        return rows.get(0);
    }

    /** The row of the highest behaviour this build runs. */
    public Row newest() {
        return rows.get(rows.size() - 1);
    }

    /** True when this build runs {@code behavior}. */
    public boolean supports(final long behavior) {
        return find(behavior) != null;
    }

    private Row find(final long behavior) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).behavior() == behavior) {
                return rows.get(i);
            }
        }
        return null;
    }

    /**
     * The row whose versions a member writes at the recorded behaviour; {@link #first} before a config is recorded (0),
     * so members on different builds write the same then too, and a sender that copies the version is not dropped.
     *
     * @throws IllegalStateException for a behaviour this build does not run (such a member never serves)
     */
    public Row row(final long recordedBehavior) {
        if (recordedBehavior == 0) {
            return first();
        }
        final Row r = find(recordedBehavior);
        if (r == null) {
            throw new IllegalStateException("behaviour " + recordedBehavior + " is not in this build's version table ("
                    + this + ")");
        }
        return r;
    }

    /** The behaviours this build runs, ascending. */
    public int[] behaviors() {
        return rows.stream().mapToInt(Row::behavior).toArray();
    }

    /** {@link #behaviors()} as a bitmask (bit v-1). */
    public long mask() {
        long mask = 0;
        for (final Row r : rows) {
            mask |= 1L << (r.behavior() - 1);
        }
        return mask;
    }

    /** The highest order-schema version this build decodes. */
    public int maxOrderWire() {
        return newest().orderWire();
    }

    /** The verdict on a switch to {@code behavior} in a term whose leader is at {@code termLevel} (-1: none known). */
    public Verdict judgeBehavior(final long behavior, final int termLevel) {
        final Row r = find(behavior);
        return judge(r == null ? -1 : r.level(), termLevel);
    }

    /** The verdict on a raise of the wire ceiling to {@code ceiling}, as {@link #judgeBehavior}. */
    public Verdict judgeOrderWire(final long ceiling, final int termLevel) {
        for (final Row r : rows) {
            if (r.orderWire() >= ceiling) {
                return judge(r.level(), termLevel);
            }
        }
        return judge(-1, termLevel);
    }

    /**
     * False when this build knows {@code behavior} and its order wire is above {@code ceiling}: the engine would write
     * a version that it refuses to receive. True for a behaviour this build does not know (it cannot tell).
     */
    public boolean ceilingCovers(final long behavior, final long ceiling) {
        final Row r = find(behavior);
        return r == null || r.orderWire() <= ceiling;
    }

    private Verdict judge(final int broughtBy, final int termLevel) {
        if (broughtBy >= 0) {
            return termLevel >= broughtBy ? Verdict.ACCEPT : Verdict.REFUSE;
        }
        return termLevel > ownLevel ? Verdict.STOP : Verdict.REFUSE;
    }

    @Override
    public String toString() {
        return "member level " + ownLevel + ", " + rows;
    }
}

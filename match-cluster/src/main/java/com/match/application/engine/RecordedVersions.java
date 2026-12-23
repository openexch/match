// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

/**
 * The versions a member writes now: the row of the recorded behaviour in its {@link BehaviorVersions}, the first row,
 * which every build of the member generation has, before a config is recorded. Egress and journal ask once per frame, so a frame has one version. Safe from any thread;
 * allocates nothing.
 *
 * <p>Market data and settlement egress are encoded off the service thread: an event published just before a switch can
 * be encoded just after it, in the new version. The journal is encoded on the service thread, so its version changes
 * exactly at the switch's own record.</p>
 */
public final class RecordedVersions {

    private final MeIdentity identity;
    private final BehaviorVersions table;

    /** Over this build's table. */
    public RecordedVersions(final MeIdentity identity) {
        this(identity, BehaviorVersions.PRODUCTION);
    }

    RecordedVersions(final MeIdentity identity, final BehaviorVersions table) {
        this.identity = java.util.Objects.requireNonNull(identity, "identity");
        this.table = table;
    }

    /** The identity whose behaviour is the recorded one. */
    public MeIdentity identity() {
        return identity;
    }

    /** The order-schema version of an egress frame encoded now. */
    public int orderWire() {
        return table.row(identity.behaviorVersion()).orderWire();
    }

    /** The ME journal schema version of a record appended now. */
    public int meJournal() {
        return table.row(identity.behaviorVersion()).meJournal();
    }
}

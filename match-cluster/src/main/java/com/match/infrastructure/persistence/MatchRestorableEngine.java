// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.openexchange.cluster.MemberCompat;
import com.openexchange.cluster.log.ShadowEngine;
import com.openexchange.cluster.member.RestorableEngine;
import com.openexchange.cluster.shadow.ShadowHeader;
import com.openexchange.cluster.shadow.ShadowIdentitySource;

import java.util.Objects;

/**
 * The member's {@link MatchLogApplier} as the kit's restore sees it. The engine has no event publisher yet while it is
 * restored, so what a replay of the log produces reaches nobody: the journal records of these entries are on this
 * member's disk since the snapshot waited for them, and the clients had them from the leader of that time.
 */
final class MatchRestorableEngine implements RestorableEngine {

    private final MatchLogApplier applier;
    private final Engine engine;
    private final MemberCompat compat;

    MatchRestorableEngine(final MatchLogApplier applier, final Engine engine, final MemberCompat compat) {
        this.applier = Objects.requireNonNull(applier, "applier");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.compat = Objects.requireNonNull(compat, "compat");
    }

    @Override
    public ShadowEngine applier() {
        return applier;
    }

    @Override
    public ShadowIdentitySource identity() {
        return applier;
    }

    @Override
    public MemberCompat compat() {
        return compat;
    }

    @Override
    public void stampLogPosition(final long logPosition) {
        engine.setCurrentLogPosition(logPosition);
    }

    @Override
    public boolean failed() {
        return applier.failed();
    }

    /**
     * The newest leadership term the image holds began at or before the image's position. The log time is no witness: it
     * never goes back, so after a leader with a slower clock took over it is legally ahead of the cluster time.
     */
    @Override
    public String postRestoreWitness(final ShadowHeader header) {
        return engine.termPosition() > header.logPosition() ? "the image's last term event is at "
                + engine.termPosition() + ", after its position " + header.logPosition() : null;
    }

    @Override
    public String describeState() {
        return "markets=" + engine.getEngines().size() + " orders=" + engine.getOrderIdToOmsOrderId().size()
                + " sessions=" + applier.sessionCount();
    }

    /** The service's own cluster time halt inside a replay. */
    @Override
    public boolean namesItsOwnHalt(final RuntimeException failure) {
        return failure instanceof AppClusteredService.ClusterTimeHalt;
    }

    /** Nothing: the settlement journal is written from the log alone and holds no state that an image has to match. */
    @Override
    public RuntimeException refusesState(final Candidate candidate) {
        return null;
    }

    /** Nothing to check: this engine keeps no second account of its state. */
    @Override
    public void stateLoaded(final LoadedState loaded) {
        System.out.println("[SNAPSHOT] no journal of this engine holds state to compare with the restored one");
    }

    @Override
    public DroppedEvents dropEvents() {
        return new DroppedEvents() {
            @Override
            public long events() {
                return 0;
            }

            @Override
            public long bytes() {
                return 0;
            }

            @Override
            public void close() {
                // the service sets the publisher once the engine stands at the snapshot position
            }
        };
    }
}

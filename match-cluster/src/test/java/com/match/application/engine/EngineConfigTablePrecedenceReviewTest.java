// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.orderbook.DirectIndexOrderBook;
import com.match.application.orderbook.DirectMatchingEngine;
import com.match.domain.FixedPoint;
import org.junit.Test;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.G2;
import static com.match.application.engine.BehaviourTwoHarness.config;
import static com.match.application.engine.BehaviourTwoHarness.fresh2;
import static com.match.application.engine.EngineConfigStateMachine.Decision.*;
import static org.junit.Assert.*;

/**
 * Decision-table cases the other EngineConfig tests leave implicit: the first-match precedence of
 * rows 10-14 when several conditions hold at once. (Rows 3 and 4 were deleted with the legacy launch
 * mode, S4; row 5, a recorded behaviour 1, with behaviour 1.)
 */
public class EngineConfigTablePrecedenceReviewTest {

    // First match wins: downgrade > jump > genesis > change > ceiling lowered > the step up itself.
    @Test
    public void rowsTenToFourteenFirstMatchWins() {
        final EngineConfigState.MarketDef[] otherMarket = {new EngineConfigState.MarketDef(1, "BTC-USD",
                FixedPoint.fromDouble(50_000.0), FixedPoint.fromDouble(150_000.0), FixedPoint.fromDouble(2.0))};
        try (BehaviourTwoHarness h = new BehaviourTwoHarness(NextBuild.inTermOf(NextBuild.engine(), 32L,
                NextBuild.LEVEL))) {
            h.apply(fresh2(), 64L);
            h.drain();
            // t < R with every other field different too: t 1 is structurally invalid (row 0) before the
            // downgrade row (row 10 needs a recorded behaviour above 2, which this build never records).
            assertEquals(REJECTED_INVALID, h.apply(EngineConfigState.of(2, EngineConfigState.IMPL_ARRAY, 8192,
                    100, 0, otherMarket, 1, 7, 0, 0), 128L));
            // A jump (t 4) with another genesis -> SWITCH.
            assertEquals(REJECTED_SWITCH, h.apply(EngineConfigState.of(2, EngineConfigState.IMPL_ARRAY, 8192,
                    100, 0, otherMarket, 4, 7, G2, 14), 192L));
            // One step up with another genesis -> GENESIS, before the build is asked whether it knows t 3.
            assertEquals(REJECTED_GENESIS, h.apply(EngineConfigState.of(2, EngineConfigState.IMPL_ARRAY, 8192,
                    100, 0, otherMarket, 3, 7, G2, 14), 192L));
            // Same t, another genesis, other market, other capacity -> GENESIS (row 12).
            assertEquals(REJECTED_GENESIS, h.apply(EngineConfigState.of(2, EngineConfigState.IMPL_ARRAY, 8192,
                    100, 0, otherMarket, 2, 7, G2, 14), 256L));
            // Same genesis, other market AND a lowered ceiling: raise R first, then: change + lowered ceiling -> CHANGE (row 13) before CEILING (row 14).
            assertEquals(BUMP, h.apply(config(2, 2, G, 15, 50_000), 320L));
            assertEquals(0, h.failFast.get());
            h.drain();
            assertEquals(REJECTED_CHANGE, h.apply(config(3, 2, G, 14, 60_000), 384L));
            assertEquals("a step up under a lowered ceiling", REJECTED_CEILING_LOWERED,
                    h.apply(config(3, 3, G, 14, 50_000), 448L));
            assertEquals(15L, h.engine.getEngineConfig().maxWireVersion);
            assertEquals(2L, h.engine.getEngineConfig().configVersion);
            assertEquals(G, h.engine.meIdentity().meEpoch());
            assertEquals(6, h.sm.rejectCount());
            assertTrue(h.drain().isEmpty());
        }
    }
}

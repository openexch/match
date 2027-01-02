// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.engine.EngineConfigState.MarketDef;
import org.junit.Test;

import java.util.stream.IntStream;

import static com.match.application.engine.EngineConfigState.IMPL_ARRAY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** {@link EngineConfigState#listingRefusal}: every rule at its limit. */
public class ListingRefusalTest {

    private static MarketDef market(int id, String symbol) {
        return new MarketDef(id, symbol, 10, 100, 1);
    }

    private static EngineConfigState config(MarketDef... markets) {
        return TestEngines.config(1, IMPL_ARRAY, 80, 10, 0, markets);
    }

    private static EngineConfigState ofSize(int n) {
        return config(IntStream.rangeClosed(1, n).mapToObj(i -> market(i, "M" + i))
                .toArray(MarketDef[]::new));
    }

    private static void assertRefused(String why, EngineConfigState config, MarketDef m) {
        final String refusal = config.listingRefusal(m);
        assertNotNull(m.toString(), refusal);
        assertTrue(refusal, refusal.contains(why));
    }

    @Test
    public void theIdIsTheNextDenseOne() {
        assertNull(ofSize(3).listingRefusal(market(4, "NEW")));
        for (int id : new int[]{Integer.MIN_VALUE, -1, 0, 1, 3, 5, Integer.MAX_VALUE}) {
            assertRefused("not the next one", ofSize(3), market(id, "NEW"));
        }
    }

    /** Two markets, 7 and 42: 3 is count + 1 and below them, 43 is above them and not count + 1. */
    @Test
    public void aGenesisWithHolesTakesNoListing() {
        final EngineConfigState holes = config(market(7, "A"), market(42, "B"));
        assertRefused("not the next one", holes, market(3, "NEW"));
        assertRefused("not the next one", holes, market(43, "NEW"));
    }

    @Test
    public void sixtyFourMarketsAreTheLimit() {
        assertNull(ofSize(63).listingRefusal(market(64, "NEW")));
        assertRefused("the limit is 64", ofSize(64), market(65, "NEW"));
    }

    @Test
    public void fiveHundredAreTheLimitFromBehaviour3On() {
        assertNull(ofSize(64).withVersions(2, 3, 15).listingRefusal(market(65, "NEW")));
        assertNull(ofSize(499).withVersions(2, 3, 15).listingRefusal(market(500, "NEW")));
        assertRefused("the limit is 500", ofSize(500).withVersions(2, 3, 15), market(501, "NEW"));
    }

    @Test
    public void theSymbolIsFree() {
        assertRefused("symbol M2 is market 2", ofSize(3), market(4, "M2"));
        assertNull("another case is another symbol", ofSize(3).listingRefusal(market(4, "m2")));
    }

    @Test
    public void theRowObeysTheGenesisRules() {
        final EngineConfigState one = ofSize(1);
        assertRefused("symbol must be", one, market(2, ""));
        assertRefused("symbol must be", one, market(2, "SEVENTEEN-CHARS-X"));
        assertNull(one.listingRefusal(market(2, "SIXTEEN-CHARS-OK")));
        assertRefused("non-printable", one, market(2, "A B"));
        assertRefused("tickSize", one, new MarketDef(2, "NEW", 10, 100, 0));
        assertRefused("minPrice", one, new MarketDef(2, "NEW", 0, 100, 1));
        assertRefused("must exceed", one, new MarketDef(2, "NEW", 100, 100, 1));
        assertRefused("does not fit an int", one, new MarketDef(2, "NEW", 1, Integer.MAX_VALUE + 1L, 1));
        assertNull(one.listingRefusal(new MarketDef(2, "NEW", 1, Integer.MAX_VALUE, 1)));
        assertNull("bounds off the grid, as in a genesis", one.listingRefusal(new MarketDef(2, "NEW", 11, 100, 7)));
    }

    @Test
    public void theConfigVersionHasANextOne() {
        final MarketDef[] live = {market(1, "A")};
        assertNull(TestEngines.config(EngineConfigState.UINT32_MAX_VALUE - 1, IMPL_ARRAY, 80, 10, 0, live)
                .listingRefusal(market(2, "NEW")));
        assertRefused("configVersion", TestEngines.config(EngineConfigState.UINT32_MAX_VALUE, IMPL_ARRAY, 80, 10, 0,
                live), market(2, "NEW"));
    }

    @Test
    public void judgingChangesNothing() {
        final EngineConfigState c = ofSize(2);
        final String before = c.describe();
        c.listingRefusal(market(3, "NEW"));
        c.listingRefusal(market(9, "NEW"));
        assertEquals(before, c.describe());
        assertEquals(2, c.markets.length);
    }
}

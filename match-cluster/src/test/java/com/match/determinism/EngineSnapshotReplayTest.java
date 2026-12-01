// SPDX-License-Identifier: Apache-2.0
package com.match.determinism;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Determinism ∩ durability centerpiece (behaviour 2, durable commands): a snapshot/restore woven into a command stream must be
 * invisible to the output. For each case we run {@code A + B} and {@code A + SNAPSHOT + B} (where
 * {@code SNAPSHOT} serializes the engine and restores it into a brand-new engine — an in-process
 * "restart") and assert the captured event streams are byte-identical. Trade IDs and order IDs
 * must flow continuously across the restart.
 */
public class EngineSnapshotReplayTest {

    @Test
    public void partialFillAcrossRestart() {
        List<String> a = List.of(
                "GENESIS behaviour=2", "MARKET BTC_USD", "CLOCK 1000",
                "DCREATE u=100 side=ASK px=60000.0 qty=1.0 oms=1 attempt=0",
                "DCREATE u=200 side=BID px=60000.0 qty=0.5 oms=2 attempt=0");
        List<String> b = List.of(
                "DCREATE u=201 side=BID px=60000.0 qty=0.5 oms=3 attempt=0");
        assertSnapshotTransparent(a, b);
    }

    @Test
    public void multiLevelBookSweptAfterRestart() {
        List<String> a = List.of(
                "GENESIS behaviour=2", "MARKET BTC_USD", "CLOCK 5000",
                "DCREATE u=100 side=ASK px=60000.0 qty=1.0 oms=1 attempt=0",
                "DCREATE u=101 side=ASK px=60500.0 qty=1.0 oms=2 attempt=0",
                "DCREATE u=102 side=ASK px=61000.0 qty=1.0 oms=3 attempt=0");
        List<String> b = List.of(
                "DCREATE u=200 side=BID px=61000.0 qty=3.0 oms=4 attempt=0");
        assertSnapshotTransparent(a, b);
    }

    @Test
    public void cancelOfPreSnapshotOrderAfterRestart() {
        // Order 1 is placed before the snapshot, cancelled after the restart — its cancel must
        // still resolve against the restored book.
        List<String> a = List.of(
                "GENESIS behaviour=2", "MARKET BTC_USD", "CLOCK 1000",
                "DCREATE u=100 side=BID px=60000.0 qty=1.0 oms=1 attempt=0",
                "DCREATE u=101 side=BID px=59000.0 qty=1.0 oms=2 attempt=0");
        List<String> b = List.of(
                "DCANCEL u=100 order=1 oms=1 attempt=1",
                "DCREATE u=200 side=ASK px=59000.0 qty=1.0 oms=3 attempt=0");
        assertSnapshotTransparent(a, b);
    }

    @Test
    public void multiMarketAcrossRestart() {
        List<String> a = List.of(
                "GENESIS behaviour=2", "MARKET BTC_USD", "CLOCK 1000",
                "DCREATE u=100 side=BID px=60000.0 qty=1.0 oms=1 attempt=0",
                "MARKET ETH_USD",
                "DCREATE u=200 side=ASK px=3000.0 qty=2.0 oms=2 attempt=0");
        List<String> b = List.of(
                "DCREATE u=201 side=BID px=3000.0 qty=2.0 oms=3 attempt=0",
                "MARKET BTC_USD",
                "DCREATE u=101 side=ASK px=60000.0 qty=1.0 oms=4 attempt=0");
        assertSnapshotTransparent(a, b);
    }

    @Test
    public void doubleSnapshotIsAlsoTransparent() {
        // Two back-to-back restarts must be just as invisible as one.
        List<String> a = List.of(
                "GENESIS behaviour=2", "MARKET BTC_USD", "CLOCK 1000",
                "DCREATE u=100 side=ASK px=60000.0 qty=2.0 oms=1 attempt=0",
                "DCREATE u=200 side=BID px=60000.0 qty=0.5 oms=2 attempt=0");
        List<String> b = List.of(
                "DCREATE u=201 side=BID px=60000.0 qty=1.5 oms=3 attempt=0");

        String noSnap = ScenarioRunner.runLines(concat(a, b));
        String withSnaps = ScenarioRunner.runLines(concat(a, Arrays.asList("SNAPSHOT", "SNAPSHOT"), b));
        assertEquals(noSnap, withSnaps);
    }

    @Test
    public void snapshotOnEmptyBookThenTradeIsTransparent() {
        List<String> a = List.of("GENESIS behaviour=2", "MARKET BTC_USD", "CLOCK 1000");
        List<String> b = List.of(
                "DCREATE u=100 side=ASK px=60000.0 qty=1.0 oms=1 attempt=0",
                "DCREATE u=200 side=BID px=60000.0 qty=1.0 oms=2 attempt=0");
        assertSnapshotTransparent(a, b);
    }

    private static void assertSnapshotTransparent(List<String> a, List<String> b) {
        String noSnap = ScenarioRunner.runLines(concat(a, b));
        String withSnap = ScenarioRunner.runLines(concat(a, List.of("SNAPSHOT"), b));
        assertEquals("snapshot/restore must be invisible to subsequent output", noSnap, withSnap);
    }

    private static List<String> concat(List<String>... parts) {
        List<String> out = new ArrayList<>();
        for (List<String> p : parts) {
            out.addAll(p);
        }
        return out;
    }
}

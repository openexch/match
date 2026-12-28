// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.EngineConfigState;
import com.match.infrastructure.metrics.HeapPlan;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A member at the largest capacity that {@link HeapPlan} gives for its heap lives with everything full: resting orders,
 * floors, ledger, snapshots and one more listing. And it starts again from that snapshot in the same heap.
 */
public class HeapPlanProcessTest {

    private static final int HEAP_MB = 768;
    private static final int BOOK = 65_536;
    private static final int MARKETS = 40;

    private static List<String> run(final String... args) throws Exception {
        final Path out = Files.createTempFile("heap-plan", ".log");
        try {
            final List<String> command = new java.util.ArrayList<>(List.of(
                    new File(System.getProperty("java.home"), "bin/java").getPath(), "-XX:+UseZGC", "-XX:+ZGenerational",
                    "-Xms" + HEAP_MB + "m", "-Xmx" + HEAP_MB + "m", "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
                    "-Dtransport.idle.mode=backoff", "-cp", System.getProperty("java.class.path"),
                    HeapPlanMain.class.getName()));
            command.addAll(List.of(args));
            final Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly().waitFor();
                throw new AssertionError("no end after 120 s");
            }
            final List<String> lines = Files.readAllLines(out);
            assertEquals(String.join("\n", lines), 0, p.exitValue());
            return lines;
        } finally {
            Files.delete(out);
        }
    }

    @Test
    public void aFullMemberSnapshotsListsAndStartsAgain() throws Exception {
        final EngineConfigState.MarketDef[] rows = new EngineConfigState.MarketDef[MARKETS];
        for (int i = 0; i < MARKETS; i++) {
            rows[i] = new EngineConfigState.MarketDef(i + 1, "M" + i, 1, 1_001, 1);
        }
        final long capacity = HeapPlan.largestCapacity((long) HEAP_MB << 20,
                EngineConfigState.of(1, "array", BOOK, 10_000, 0, rows, 2, 1, 7, 15));
        assertTrue("" + capacity, capacity > 100_000);
        final Path image = Files.createTempFile("heap-plan", ".image");
        try {
            final List<String> full = run("" + BOOK, "" + MARKETS, "" + capacity, image.toString());
            assertTrue(full.toString(), full.stream().anyMatch(l -> l.startsWith("WROTE markets=" + MARKETS + " ")));
            final List<String> again = run(image.toString());
            assertTrue(again.toString(), again.contains("RESTORED markets=" + MARKETS + " resting=" + capacity + " same=true"));
        } finally {
            Files.delete(image);
        }
    }
}

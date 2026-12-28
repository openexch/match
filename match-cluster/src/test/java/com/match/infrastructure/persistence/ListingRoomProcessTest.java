// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Three heaps with books so large that they end before the exchange has its 64 markets, each in a JVM of its own. Before
 * the listing that would kill the member its page shows less room than cost, and a sender that stops there leaves a
 * member that can fill its books and its ledger and write a snapshot.
 */
public class ListingRoomProcessTest {

    private record Before(int next, long room, long cost) { }

    private static List<String> run(final int heapMb, final int bookCapacity, final String mode) throws Exception {
        final Path out = Files.createTempFile("listing-room", ".log");
        try {
            final Process p = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(),
                    "-XX:+UseZGC", "-XX:+ZGenerational", "-Xms" + heapMb + "m", "-Xmx" + heapMb + "m",
                    "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED", "-Dtransport.idle.mode=backoff",
                    "-cp", System.getProperty("java.class.path"), ListingRoomMain.class.getName(),
                    Integer.toString(bookCapacity), mode)
                    .redirectErrorStream(true).redirectOutput(out.toFile()).start();
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly().waitFor();
                throw new AssertionError("no end after 120 s");
            }
            final List<String> all = Files.readAllLines(out, StandardCharsets.UTF_8);
            final List<String> lines = new ArrayList<>(all.stream()
                    .filter(l -> l.matches("(ROOM|LISTED|SNAPSHOT) .*")).toList());
            if (p.exitValue() == ListingRoomMain.DIED
                    || p.exitValue() != 0 && all.stream().anyMatch(l -> l.contains("OutOfMemoryError"))) {
                lines.add("DIED");
            }
            return lines;
        } finally {
            Files.delete(out);
        }
    }

    private static List<Before> before(final List<String> lines) {
        final List<Before> out = new ArrayList<>();
        for (final String l : lines) {
            if (l.startsWith("ROOM ")) {
                final String[] v = l.replaceAll("[a-zROM]+=?", "").trim().split(" +");
                out.add(new Before(Integer.parseInt(v[0]), Long.parseLong(v[1]), Long.parseLong(v[2])));
            }
        }
        return out;
    }

    private static void check(final int heapMb, final int bookCapacity) throws Exception {
        final String profile = heapMb + " MB, " + bookCapacity;
        final List<String> ignored = run(heapMb, bookCapacity, "ignore");
        final List<Before> seen = before(ignored);
        final Before last = seen.get(seen.size() - 1);
        // Its book or its publisher: after the book the market is recorded already, and the member stops as well.
        assertTrue(profile + ": it ends in a listing that does not fit: " + ignored,
                ignored.get(ignored.size() - 1).equals("DIED"));
        assertTrue(profile + ": the page said so before: " + last, last.room() < last.cost());
        assertTrue(profile + ": it did not refuse from the start: " + seen.get(0),
                seen.get(0).room() >= seen.get(0).cost());

        final List<String> obeyed = run(heapMb, bookCapacity, "obey");
        assertFalse(profile + ": " + obeyed, obeyed.contains("DIED"));
        assertTrue(profile + ": " + obeyed, obeyed.get(obeyed.size() - 1).startsWith("SNAPSHOT "));
    }

    @Test
    public void heap768Capacity65536() throws Exception {
        check(768, 65_536);
    }

    @Test
    public void heap1536Capacity131072() throws Exception {
        check(1_536, 131_072);
    }

    @Test
    public void heap2048Capacity262144() throws Exception {
        check(2_048, 262_144);
    }
}

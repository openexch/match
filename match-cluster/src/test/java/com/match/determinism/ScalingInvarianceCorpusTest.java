// SPDX-License-Identifier: Apache-2.0
package com.match.determinism;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The matching engine is invariant to the scale of cluster time: every corpus scenario runs as written (cluster time
 * in milliseconds) and again with every {@code CLOCK} value and the starting clock times 1000 (the same instants in
 * microseconds). The two runs must produce the same events, decisions, journal outcomes and snapshot round trips, line
 * for line, except that every time field ({@code ts=}, the only one the corpus renders) is times 1000. A duration added
 * to cluster time without {@code com.openexchange.cluster.time.ClusterTime} would make a decision differ by scale, and a
 * field outside the time list that differs fails, naming the scenario, the line and both values.
 */
public class ScalingInvarianceCorpusTest {

    private static final Path DIR = Path.of("src", "test", "resources", "determinism");
    private static final long SCALE = 1_000L;
    private static final Pattern CLOCK = Pattern.compile("^(\\s*CLOCK\\s+)(\\d+)(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TS = Pattern.compile("\\bts=(\\d+)");

    @Test
    public void everyScenarioIsInvariantToTheScaleOfClusterTime() throws IOException {
        final List<Path> scenarios = scenarios();
        assertTrue("the corpus is not empty", scenarios.size() >= 20);
        int lines = 0;
        for (final Path p : scenarios) {
            final List<String> source = Files.readAllLines(p, StandardCharsets.UTF_8);
            final String asWritten = ScenarioRunner.runLines(source, null, LogicalClock.DEFAULT_START);
            final String scaled = ScenarioRunner.runLines(scaled(source), null, LogicalClock.DEFAULT_START * SCALE);
            lines += assertSameButTime(name(p), asWritten, scaled);
        }
        assertTrue("the corpus rendered events: " + lines, lines > 100);
    }

    /** Control: a run whose decisions differ (one price moved) is named by scenario, line and both values. */
    @Test
    public void controlADecisionThatDiffersIsNamed() throws IOException {
        final Path p = DIR.resolve("full_match_exact.scenario");
        final List<String> source = Files.readAllLines(p, StandardCharsets.UTF_8);
        final List<String> changed = new ArrayList<>();
        boolean moved = false;
        for (final String line : scaled(source)) {
            if (!moved && line.contains("px=")) {
                changed.add(line.replaceFirst("px=([0-9.]+)", "px=1$1"));
                moved = true;
            } else {
                changed.add(line);
            }
        }
        assertTrue("the control moved a price", moved);
        final String asWritten = ScenarioRunner.runLines(source, null, LogicalClock.DEFAULT_START);
        final String perturbed = ScenarioRunner.runLines(changed, null, LogicalClock.DEFAULT_START * SCALE);
        final AssertionError e = assertThrows(AssertionError.class,
                () -> assertSameButTime("full_match_exact", asWritten, perturbed));
        assertTrue(e.getMessage(), e.getMessage().startsWith("decision mismatch at full_match_exact:"));
    }

    /** Control: a time that did not scale (a raw millisecond value in a microsecond run) is named. */
    @Test
    public void controlATimeThatDidNotScaleIsNamed() {
        final AssertionError e = assertThrows(AssertionError.class,
                () -> assertSameButTime("raw", "TRADE  m=1 ts=1000 px=1\n", "TRADE  m=1 ts=1000 px=1\n"));
        assertEquals("time field mismatch at raw:1: ts=1000 scaled to ts=1000, expected ts=1000000", e.getMessage());
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private static List<Path> scenarios() throws IOException {
        try (Stream<Path> s = Files.list(DIR)) {
            return s.filter(p -> p.toString().endsWith(".scenario")).sorted().collect(Collectors.toList());
        }
    }

    private static String name(final Path p) {
        final String n = p.getFileName().toString();
        return n.substring(0, n.length() - ".scenario".length());
    }

    /** The scenario with every CLOCK value times 1000; every other line unchanged. */
    static List<String> scaled(final List<String> source) {
        final List<String> out = new ArrayList<>(source.size());
        for (final String line : source) {
            final Matcher m = CLOCK.matcher(line);
            out.add(m.matches() ? m.group(1) + Math.multiplyExact(Long.parseLong(m.group(2)), SCALE) + m.group(3) : line);
        }
        return out;
    }

    /** Line by line: equal once every ts= of the scaled run is divided by 1000; returns the number of lines. */
    private static int assertSameButTime(final String scenario, final String asWritten, final String scaled) {
        final String[] a = asWritten.split("\n", -1);
        final String[] b = scaled.split("\n", -1);
        final int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            final Matcher ma = TS.matcher(a[i]);
            final Matcher mb = TS.matcher(b[i]);
            final StringBuilder unscaled = new StringBuilder();
            int last = 0;
            while (mb.find()) {
                final long t = Long.parseLong(mb.group(1));
                if (!ma.find()) {
                    fail("decision mismatch at " + scenario + ":" + (i + 1) + ": '" + a[i] + "' against '" + b[i] + "'");
                }
                final long expected = Math.multiplyExact(Long.parseLong(ma.group(1)), SCALE);
                if (t != expected) {
                    throw new AssertionError("time field mismatch at " + scenario + ":" + (i + 1) + ": ts="
                            + ma.group(1) + " scaled to ts=" + t + ", expected ts=" + expected);
                }
                unscaled.append(b[i], last, mb.start()).append("ts=").append(ma.group(1));
                last = mb.end();
            }
            unscaled.append(b[i].substring(last));
            if (!a[i].contentEquals(unscaled)) {
                throw new AssertionError("decision mismatch at " + scenario + ":" + (i + 1) + ": '" + a[i]
                        + "' against '" + b[i] + "'");
            }
        }
        if (a.length != b.length) {
            throw new AssertionError("decision mismatch at " + scenario + ":" + (n + 1) + ": " + a.length
                    + " lines against " + b.length);
        }
        return n;
    }
}

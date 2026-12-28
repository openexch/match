// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.determinism.LogicalClock;
import com.match.determinism.ScenarioRunner;
import io.aeron.cluster.service.Cluster;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Match on a cluster time of another scale. What can depend on the unit is a duration added to or compared with
 * cluster time, and match has exactly one: the market-data flush interval, added to {@code cluster.time()} for the
 * flush timer's deadline (AppClusteredService). The matching engine takes no {@code ClusterTime} (a deviation from
 * the contract's R2.3: there is nothing in it to bind) and does no time arithmetic; it passes the entry's time
 * through to its events and journal records, and compares it with one instant of the same scale, the time limit an
 * immediate order carries. So:
 * <ul>
 *   <li>{@link #theFlushIntervalSiteScalesWithTheBoundUnit}: the service configured {@code CLUSTER_TIME_UNIT=us}
 *       and bound to MICROSECONDS (the unit the term event reports, the only one this build runs) arms the flush
 *       timer 250 000 µs ahead; its control switches the production site back to the unconverted interval (250, a
 *       quarter millisecond) and the check fails by name;</li>
 *   <li>{@link #clusterTimeIsReadAtOneSiteAndTheEngineHasNoUnit}: a structural check that keeps that list complete:
 *       {@code cluster.time()} is read at two lines of the main sources (that deadline, and the time stamped into the
 *       header of a follower's image, from which nothing is counted) and the engine's package
 *       names no {@code TimeUnit} and no {@code ClusterTime}; a new duration site fails here until it is covered
 *       above;</li>
 *   <li>{@link #everyScenarioIsInvariantToTheScaleOfClusterTime}: every corpus scenario as written and with every
 *       {@code CLOCK} value and every time limit ({@code before=}) times 1000 yields the same events, decisions, journal outcomes and snapshot round trips
 *       with every {@code ts=} times 1000. It runs the engine alone (no unit is bound in it), so it proves the
 *       pass-through, not a conversion.</li>
 * </ul>
 */
public class ScalingInvarianceCorpusTest {

    private static final Path DIR = Path.of("src", "test", "resources", "determinism");
    private static final Path MAIN = Path.of("src", "main", "java");
    private static final long SCALE = 1_000L;
    private static final Pattern CLOCK = Pattern.compile("^(\\s*CLOCK\\s+)(\\d+)(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIMIT = Pattern.compile("\\bbefore=(\\d+)");
    private static final Pattern TS = Pattern.compile("\\bts=(\\d+)");
    /** MARKET_DATA_FLUSH_INTERVAL_MS. */
    private static final long FLUSH_INTERVAL_MS = 250;

    @Test
    public void theFlushIntervalSiteScalesWithTheBoundUnit() {
        assertFlushDeadline(true);
    }

    /** Control: the production site with the interval unconverted (the seam) arms 250 µs ahead, and it is named. */
    @Test
    public void controlAnUnconvertedFlushIntervalIsNamed() {
        final AssertionError e = assertThrows(AssertionError.class, () -> assertFlushDeadline(false));
        assertEquals("flush timer on MICROSECONDS: deadline - now = 250, expected 250000 (the interval in cluster"
                + " units)", e.getMessage());
    }

    /**
     * A service configured {@code CLUSTER_TIME_UNIT=us} and bound by its stub cluster's unit (MICROSECONDS), a term
     * event at {@code now}: the flush deadline it arms.
     */
    private static void assertFlushDeadline(final boolean converted) {
        final TimeUnit unit = TimeUnit.MICROSECONDS;
        final MeStubCluster cluster = new MeStubCluster();
        cluster.unit = unit;
        cluster.role = Cluster.Role.FOLLOWER;
        cluster.time = unit.convert(1_700_000_000_000L, TimeUnit.MILLISECONDS);
        final AppClusteredService service = new AppClusteredService();
        service.clusterTimeUnit(com.openexchange.cluster.time.ClusterTimeUnitSetting.from(
                k -> com.openexchange.cluster.time.ClusterTimeUnitSetting.ENV.equals(k) ? "us" : null, k -> null));
        service.flushIntervalInClusterUnits = converted;
        MeStubCluster.attach(service, cluster); // binds the unit the stub reports, as a term event or snapshot does
        assertEquals(unit, service.clusterTime().unit());
        service.onNewLeadershipTermEvent(1, cluster.nextPosition(), cluster.time, 0, 0, 7, unit, 0);
        final long[] armed = cluster.schedules.get(cluster.schedules.size() - 1);
        final long ahead = armed[1] - cluster.time;
        final long expected = unit.convert(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        if (ahead != expected) {
            throw new AssertionError("flush timer on " + unit + ": deadline - now = " + ahead + ", expected " + expected
                    + " (the interval in cluster units)");
        }
    }

    @Test
    public void clusterTimeIsReadAtOneSiteAndTheEngineHasNoUnit() throws IOException {
        final List<String> reads = new ArrayList<>();
        final List<String> engineUnits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (final Path f : files.filter(p -> p.toString().endsWith(".java")).sorted().collect(Collectors.toList())) {
                final List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
                final String rel = MAIN.relativize(f).toString().replace('\\', '/');
                for (int i = 0; i < lines.size(); i++) {
                    final String code = lines.get(i).replaceFirst("//.*$", "");
                    if (code.contains("cluster.time()")) {
                        reads.add(rel + ": " + code.trim());
                    }
                    if (rel.startsWith("com/match/application/")
                            && (code.contains("TimeUnit") || code.contains("ClusterTime"))) {
                        engineUnits.add(rel + ":" + (i + 1) + ": " + code.trim());
                    }
                }
            }
        }
        assertEquals("cluster.time() is read at the flush deadline and for an image's stamp only; a new read is a new"
                        + " duration site to cover",
                List.of("com/match/infrastructure/persistence/AppClusteredService.java: final long deadline ="
                        + " clusterTime.plus(cluster.time(), marketDataFlushInterval);",
                        "com/match/infrastructure/persistence/MatchShadowMode.java: final long stampedTime ="
                                + " cluster.time();"), reads);
        assertEquals("the engine names no unit", List.of(), engineUnits);
    }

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

    /** The scenario with every CLOCK value and every before= time limit times 1000; every other line unchanged. */
    static List<String> scaled(final List<String> source) {
        final List<String> out = new ArrayList<>(source.size());
        for (final String line : source) {
            final Matcher m = CLOCK.matcher(line);
            out.add(m.matches() ? m.group(1) + Math.multiplyExact(Long.parseLong(m.group(2)), SCALE) + m.group(3)
                    : LIMIT.matcher(line).replaceAll(l -> "before="
                            + Math.multiplyExact(Long.parseLong(l.group(1)), SCALE)));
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

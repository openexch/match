// SPDX-License-Identifier: Apache-2.0
package com.match.domain;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Parity guard for the two copies of FixedPoint.
 *
 * <p>FixedPoint exists twice: {@code com.match.domain.FixedPoint} in openexch/match (the matching
 * engine) and {@code com.openexchange.core.domain.FixedPoint} in openexch/core (the ledger). Each
 * side computes money amounts with its own copy, so the two must agree on every result, every
 * rounding and every overflow to the last unit, or settlement creates or loses money. This test makes a
 * difference between the copies fail a build:
 *
 * <ul>
 *   <li>{@code fixedpoint-parity-vectors.txt} (test resources) holds inputs and expected results for
 *       every shared public static method: the edges of each code path plus seeded random cases. It
 *       is byte-identical in both repositories, which {@link #VECTORS_SHA256} pins: the same constant
 *       in both, so comparing two lines shows the repositories hold the same vectors.</li>
 *   <li>Every case runs against this repository's FixedPoint and must match exactly.</li>
 *   <li>The file must equal what {@link FixedPointParityVectorsGenerator} (the same source in both
 *       repositories) writes from this repository's FixedPoint, so it cannot drift from the
 *       generator.</li>
 *   <li>The public static methods of FixedPoint must be exactly {@link #SHARED_API} plus
 *       {@link #REPO_ONLY_API}, so a method added, removed or changed in one copy fails here.</li>
 * </ul>
 *
 * <p>When the arithmetic changes on purpose: (1) make the same change to both copies, in core and
 * in match, adding generator cases for any new behaviour to the generator in both; (2) regenerate
 * the file in each repository with the generator's command, check the two files are
 * byte-identical, and set {@link #VECTORS_SHA256} to the new SHA-256 in both tests.
 */
public class FixedPointParityVectorsTest {

    /** SHA-256 of fixedpoint-parity-vectors.txt. The same value in openexch/core and openexch/match. */
    static final String VECTORS_SHA256 = "8b136dabf680964c352e3ea59c0bbd92e9a72e7ccf5e483506f94de83d28243c";

    /** The public static methods both copies have. The same list in openexch/core and openexch/match. */
    static final List<String> SHARED_API = List.of(
        "String format(long)",
        "boolean isNegative(long)",
        "boolean isPositive(long)",
        "boolean isZero(long)",
        "double toDouble(long)",
        "int compare(long,long)",
        "long divide(long,long)",
        "long fromDouble(double)",
        "long max(long,long)",
        "long min(long,long)",
        "long multiply(long,long)",
        "long parse(CharSequence)");

    /**
     * Methods only this repository's copy has. The core copy has one more method than the match
     * copy, {@code boolean multiplyFits(long,long)}: this list holds it in openexch/core and is empty
     * in openexch/match. It is the only line in which the two copies of this test differ (package
     * aside). multiplyFits has no shared vectors; core tests it in FixedPointMultiplyFitsTest.
     */
    static final List<String> REPO_ONLY_API = List.of();

    static byte[] vectorBytes() throws IOException {
        try (InputStream in = FixedPointParityVectorsTest.class.getResourceAsStream(
                "/" + FixedPointParityVectorsGenerator.RESOURCE)) {
            if (in == null) {
                throw new IOException(FixedPointParityVectorsGenerator.RESOURCE + " is not on the test classpath");
            }
            return in.readAllBytes();
        }
    }

    /** The case lines of the vector file, tokenized; comments and blank lines skipped. */
    static List<List<String>> cases() throws IOException {
        return caseLines().stream().map(FixedPointParityVectorsGenerator::tokens).collect(Collectors.toList());
    }

    private static List<String> caseLines() throws IOException {
        final List<String> lines = new ArrayList<>();
        for (String line : new String(vectorBytes(), StandardCharsets.US_ASCII).split("\n")) {
            if (!line.isEmpty() && !line.startsWith("#")) {
                lines.add(line);
            }
        }
        return lines;
    }

    @Test
    public void vectorFileIsTheOneBothRepositoriesHold() throws IOException, NoSuchAlgorithmException {
        final String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(vectorBytes()));
        assertEquals("fixedpoint-parity-vectors.txt changed. It must be byte-identical in openexch/core and"
            + " openexch/match: regenerate it in both repositories and set VECTORS_SHA256 to the new hash in both"
            + " tests", VECTORS_SHA256, actual);
    }

    @Test
    public void vectorFileIsWhatTheGeneratorWrites() throws IOException {
        final String file = new String(vectorBytes(), StandardCharsets.US_ASCII);
        final String generated = FixedPointParityVectorsGenerator.generate();
        if (file.equals(generated)) {
            return;
        }
        final String[] f = file.split("\n", -1);
        final String[] g = generated.split("\n", -1);
        int i = 0;
        while (i < f.length && i < g.length && f[i].equals(g[i])) {
            i++;
        }
        fail("fixedpoint-parity-vectors.txt differs from the generator's output at line " + (i + 1)
            + ": file has [" + (i < f.length ? f[i] : "<end>") + "], generator writes ["
            + (i < g.length ? g[i] : "<end>") + "]. Regenerate the file with FixedPointParityVectorsGenerator; if"
            + " the arithmetic changed, the copy in the other repository (openexch/core or openexch/match) and its"
            + " vectors must change with it");
    }

    @Test
    public void everyVectorHoldsForThisCopy() throws IOException {
        final List<String> failures = new ArrayList<>();
        int checked = 0;
        for (String line : caseLines()) {
            final String failure = check(FixedPointParityVectorsGenerator.tokens(line));
            checked++;
            if (failure != null) {
                failures.add(line + "  but " + failure);
            }
        }
        if (!failures.isEmpty()) {
            fail(failures.size() + " of " + checked + " FixedPoint parity vectors fail; this copy of FixedPoint no"
                + " longer computes what the copy in the other repository (openexch/core or openexch/match) computes."
                + " First failures:\n" + failures.stream().limit(20).collect(Collectors.joining("\n")));
        }
    }

    @Test
    public void publicStaticApiIsTheSharedOne() {
        final Set<String> expected = new TreeSet<>(SHARED_API);
        expected.addAll(REPO_ONLY_API);
        final Set<String> actual = new TreeSet<>();
        for (Method m : FixedPoint.class.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && Modifier.isStatic(m.getModifiers()) && !m.isSynthetic()) {
                actual.add(signature(m));
            }
        }
        if (!expected.equals(actual)) {
            final Set<String> added = new TreeSet<>(actual);
            added.removeAll(expected);
            final Set<String> removed = new TreeSet<>(expected);
            removed.removeAll(actual);
            fail("FixedPoint's public static methods changed (added " + added + ", removed " + removed + ")."
                + " FixedPoint exists in openexch/core and openexch/match and both copies must compute the same"
                + " results: make the same change to the other repository's copy, add cases for it to"
                + " FixedPointParityVectorsGenerator in both repositories, regenerate fixedpoint-parity-vectors.txt,"
                + " and update SHARED_API and VECTORS_SHA256 in FixedPointParityVectorsTest in both");
        }
    }

    @Test
    public void everySharedMethodHasVectors() throws IOException {
        final Set<String> expected = SHARED_API.stream()
            .map(s -> s.substring(s.indexOf(' ') + 1, s.indexOf('(')))
            .collect(Collectors.toCollection(TreeSet::new));
        final Set<String> covered = cases().stream()
            .map(c -> c.get(0))
            .filter(m -> !m.equals("const"))
            .collect(Collectors.toCollection(TreeSet::new));
        assertEquals("methods in fixedpoint-parity-vectors.txt", expected, covered);
    }

    private static String signature(Method m) {
        return m.getReturnType().getSimpleName() + " " + m.getName() + "("
            + Stream.of(m.getParameterTypes()).map(Class::getSimpleName).collect(Collectors.joining(",")) + ")";
    }

    /** Runs one case; null when it matches, else a description. */
    private static String check(List<String> c) {
        final int n = c.size();
        if (n < 3 || !(c.get(n - 2).equals("=") || c.get(n - 2).equals("!"))) {
            return "the line is malformed";
        }
        final String method = c.get(0);
        final List<String> args = c.subList(1, n - 2);
        final boolean expectThrow = c.get(n - 2).equals("!");
        final String expected = c.get(n - 1);
        final Object actual;
        try {
            actual = call(method, args);
        } catch (RuntimeException e) {
            final String name = e.getClass().getSimpleName();
            return expectThrow && name.equals(expected) ? null : "threw " + name;
        }
        if (expectThrow) {
            return "returned " + actual;
        }
        final boolean same;
        if (actual instanceof Long l) {
            same = l == Long.parseLong(expected);
        } else if (actual instanceof Integer i) {
            same = i == Integer.parseInt(expected);
        } else if (actual instanceof Double d) {
            same = Double.doubleToLongBits(d) == Double.doubleToLongBits(Double.parseDouble(expected));
        } else if (actual instanceof Boolean b) {
            same = expected.equals(b.toString());
        } else {
            same = actual.equals(FixedPointParityVectorsGenerator.stringValue(expected));
        }
        return same ? null : "returned " + actual;
    }

    private static Object call(String method, List<String> a) {
        final Object r;
        switch (method) {
            case "const" -> r = switch (a.get(0)) {
                case "SCALE" -> (long) FixedPoint.SCALE;
                case "SCALE_FACTOR" -> FixedPoint.SCALE_FACTOR;
                case "MAX_SAFE_VALUE" -> FixedPoint.MAX_SAFE_VALUE;
                default -> throw new AssertionError("unknown constant " + a.get(0));
            };
            case "multiply" -> r = FixedPoint.multiply(Long.parseLong(a.get(0)), Long.parseLong(a.get(1)));
            case "divide" -> r = FixedPoint.divide(Long.parseLong(a.get(0)), Long.parseLong(a.get(1)));
            case "min" -> r = FixedPoint.min(Long.parseLong(a.get(0)), Long.parseLong(a.get(1)));
            case "max" -> r = FixedPoint.max(Long.parseLong(a.get(0)), Long.parseLong(a.get(1)));
            case "compare" -> r = FixedPoint.compare(Long.parseLong(a.get(0)), Long.parseLong(a.get(1)));
            case "isZero" -> r = FixedPoint.isZero(Long.parseLong(a.get(0)));
            case "isPositive" -> r = FixedPoint.isPositive(Long.parseLong(a.get(0)));
            case "isNegative" -> r = FixedPoint.isNegative(Long.parseLong(a.get(0)));
            case "format" -> r = FixedPoint.format(Long.parseLong(a.get(0)));
            case "parse" -> r = FixedPoint.parse(FixedPointParityVectorsGenerator.stringValue(a.get(0)));
            case "fromDouble" -> r = FixedPoint.fromDouble(Double.parseDouble(a.get(0)));
            case "toDouble" -> r = FixedPoint.toDouble(Long.parseLong(a.get(0)));
            default -> throw new AssertionError("unknown method " + method);
        }
        return r;
    }
}

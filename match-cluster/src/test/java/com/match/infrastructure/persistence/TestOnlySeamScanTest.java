// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;

/**
 * The release guard of the test-only switches that relax the ingress gate or the member version: the demuxer's
 * constructor that raises the accepted wire version ({@code new SbeDemuxer(engine, version)}), every {@code *ForTest}
 * method (the demuxer's raised version and stand-in group lengths among them) and the kit's
 * {@code MemberCompat.TestSeam}. Only tests reach them: no main source calls one, so a release jar never does. No
 * file is exempt: a {@code *ForTest} method's own declaration is the one thing that is not a call, and a method
 * reference to one is refused like a call. Comments do not count.
 */
public class TestOnlySeamScanTest {

    private static final Pattern TEST_SEAM = Pattern.compile("\\bTestSeam\\b");
    /** Two or more arguments: the version-raising constructor. */
    private static final Pattern RAISED_VERSION_DEMUXER = Pattern.compile("new\\s+SbeDemuxer\\s*\\([^;)]*,");
    /** A {@code *ForTest} name used as a call or a method reference. */
    private static final Pattern FOR_TEST = Pattern.compile("(::\\s*)?\\b\\w+ForTest\\b(\\s*\\()?");
    /** What may stand before the name on a declaration line: modifiers, type parameters and the return type. */
    private static final Pattern DECLARATION_PREFIX = Pattern.compile(
            "\\s*(?:(?:public|protected|private|static|final|synchronized|abstract)\\s+)*(?:<[^>]*>\\s*)?"
                    + "[\\w$.]+(?:<[^>]*>)?(?:\\[\\])*\\s+");
    private static final java.util.Set<String> NOT_A_TYPE = java.util.Set.of("return", "new", "throw", "else",
            "case", "yield", "assert");
    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*(?s:.*?)\\*/");

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    static List<String> findings(final Path root) throws IOException {
        final List<String> found = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return found;
        }
        try (Stream<Path> files = Files.walk(root)) {
            for (final Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                // blank the comments, keep the line breaks so line numbers stay true
                final String code = COMMENTS.matcher(Files.readString(f))
                        .replaceAll(m -> m.group().replaceAll("[^\\n]", " "));
                final String[] lines = code.split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    if (TEST_SEAM.matcher(lines[i]).find() || RAISED_VERSION_DEMUXER.matcher(lines[i]).find()
                            || forTestUse(lines[i])) {
                        found.add(root.relativize(f) + ":" + (i + 1) + " " + lines[i].strip());
                    }
                }
            }
        }
        return found;
    }

    /** True when the line calls or references a {@code *ForTest} method; its own declaration is not a use. */
    static boolean forTestUse(final String line) {
        final java.util.regex.Matcher m = FOR_TEST.matcher(line);
        while (m.find()) {
            if (m.group(1) != null) {
                return true;
            }
            if (m.group(2) == null) {
                continue;
            }
            final String before = line.substring(0, m.start());
            if (!DECLARATION_PREFIX.matcher(before).matches()) {
                return true;
            }
            final String[] words = before.strip().split("\\s+");
            if (NOT_A_TYPE.contains(words[words.length - 1])) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void noMainSourceReachesATestOnlySwitch() throws IOException {
        final List<String> found = new ArrayList<>(findings(Path.of("src", "main", "java")));
        found.addAll(findings(Path.of("..", "match-common", "src", "main", "java")));
        assertEquals("a main source reaches a test-only switch", List.of(), found);
    }

    /**
     * Control: each rule fires on a planted use by file and line, in the demuxer's own file too (no file is exempt);
     * comments, declarations and the one-argument constructor do not count.
     */
    @Test
    public void eachRuleFiresOnAPlantedCall() throws IOException {
        final Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("Boot.java"), String.join("\n",
                "class Boot {",
                "  void a(E e) { var d = new SbeDemuxer(e, 14); }",
                "  void b(SbeDemuxer d) { d.setMaxSupportedVersionForTest(14); }",
                "  void c() { com.openexchange.cluster.MemberCompat.TestSeam.fromSystemProperties(); }",
                "  // new SbeDemuxer(e, 14); TestSeam; d.setEntryLengthsForTest(x);",
                "  void setThingForTest(int x) { }",
                "  void ok(E e) { var d = new SbeDemuxer(e); }",
                "  Runnable r = d::resetForTest;",
                "  int f() { return countForTest(); }",
                "}", ""));
        Files.writeString(root.resolve("SbeDemuxer.java"), String.join("\n",
                "class SbeDemuxer {",
                "  SbeDemuxer(E e) { this(e, 12); }",
                "  public static final int limitForTest(final int x) { return x; }",
                "  void start() { setMaxSupportedVersionForTest(99); }",
                "}", ""));
        final List<String> found = findings(root);
        assertEquals(found.toString(), 6, found.size());
        final List<String> where = found.stream().map(x -> x.substring(0, x.indexOf(' '))).sorted().toList();
        assertEquals(List.of("Boot.java:2", "Boot.java:3", "Boot.java:4", "Boot.java:8", "Boot.java:9",
                "SbeDemuxer.java:4"), where);
    }
}

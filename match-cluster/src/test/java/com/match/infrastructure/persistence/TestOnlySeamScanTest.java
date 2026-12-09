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
 * constructor that raises the accepted wire version ({@code new SbeDemuxer(engine, version)}) and the kit's
 * {@code MemberCompat.TestSeam}. Only tests reach them: no main source calls one, so a release jar never does. The
 * demuxer itself, which declares the constructor and delegates its production constructor to it at the jar's own
 * version, is the one exempt file. Comments do not count.
 */
public class TestOnlySeamScanTest {

    private static final Pattern TEST_SEAM = Pattern.compile("\\bTestSeam\\b");
    /** Two or more arguments: the version-raising constructor. */
    private static final Pattern RAISED_VERSION_DEMUXER = Pattern.compile("new\\s+SbeDemuxer\\s*\\([^;)]*,");
    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*(?s:.*?)\\*/");
    private static final String EXEMPT = "SbeDemuxer.java";

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    static List<String> findings(final Path root) throws IOException {
        final List<String> found = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return found;
        }
        try (Stream<Path> files = Files.walk(root)) {
            for (final Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                if (f.getFileName().toString().equals(EXEMPT)) {
                    continue;
                }
                // blank the comments, keep the line breaks so line numbers stay true
                final String code = COMMENTS.matcher(Files.readString(f))
                        .replaceAll(m -> m.group().replaceAll("[^\\n]", " "));
                final String[] lines = code.split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    for (final Pattern p : List.of(TEST_SEAM, RAISED_VERSION_DEMUXER)) {
                        if (p.matcher(lines[i]).find()) {
                            found.add(root.relativize(f) + ":" + (i + 1) + " " + lines[i].strip());
                        }
                    }
                }
            }
        }
        return found;
    }

    @Test
    public void noMainSourceReachesATestOnlySwitch() throws IOException {
        final List<String> found = new ArrayList<>(findings(Path.of("src", "main", "java")));
        found.addAll(findings(Path.of("..", "match-common", "src", "main", "java")));
        assertEquals("a main source reaches a test-only switch", List.of(), found);
    }

    /** Control: each rule fires on a planted call by file and line; comments and the one-argument form do not. */
    @Test
    public void eachRuleFiresOnAPlantedCall() throws IOException {
        final Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("Boot.java"), String.join("\n",
                "class Boot {",
                "  void a(E e) { var d = new SbeDemuxer(e, 14); }",
                "  void b() { com.openexchange.cluster.MemberCompat.TestSeam.fromSystemProperties(); }",
                "  // new SbeDemuxer(e, 14); TestSeam",
                "  void ok(E e) { var d = new SbeDemuxer(e); }",
                "}", ""));
        Files.writeString(root.resolve(EXEMPT), "class SbeDemuxer { SbeDemuxer(E e) { this(e, 13); } }\n");
        final List<String> found = findings(root);
        assertEquals(found.toString(), 2, found.size());
        assertEquals("Boot.java:2", found.get(0).substring(0, "Boot.java:2".length()));
        assertEquals("Boot.java:3", found.get(1).substring(0, "Boot.java:3".length()));
    }
}

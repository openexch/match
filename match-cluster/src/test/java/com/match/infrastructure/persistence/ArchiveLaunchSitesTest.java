// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Source scan: every archive the engine launches in production code ({@code Archive.launch},
 * {@code ClusteredMediaDriver.launch}, {@code ArchivingMediaDriver.launch}, {@code ClusterBackupMediaDriver.launch}
 * in any module's {@code src/main}) is preceded, in the same file, by the archive boot on the same archive context:
 * the kit's {@code ArchiveBoot.prepare(<context>, ...)}, or {@code MatchArchiveBoot.prepare(<config>, ...)} for the
 * member archive {@code <config>.archiveContext()}.
 *
 * <p>The one exclusion is the backup's archive in {@code ClusterBackupApp.java}: it keeps no record checksums (the
 * replica replaces the backup and the file goes with it). The test fails when that file no longer exists, so the
 * exclusion is removed with it.</p>
 */
public class ArchiveLaunchSitesTest {

    private static final Pattern LAUNCH = Pattern.compile(
            "\\b(Archive|ClusteredMediaDriver|ArchivingMediaDriver|ClusterBackupMediaDriver)\\.launch\\(");
    private static final Pattern KIT_PREPARE = Pattern.compile("\\bArchiveBoot\\.prepare\\(");
    private static final Pattern MATCH_PREPARE = Pattern.compile("\\bMatchArchiveBoot\\.prepare\\(");
    private static final String EXCLUDED = "ClusterBackupApp.java";

    private static Path repoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("match-cluster").resolve("pom.xml"))) {
            p = p.getParent();
        }
        if (p == null) {
            throw new AssertionError("no repository root above " + Path.of("").toAbsolutePath());
        }
        return p;
    }

    /** The source with comments blanked (same length, so offsets stay). */
    static String code(final String source) {
        final StringBuilder out = new StringBuilder(source);
        int i = 0;
        while (i < source.length()) {
            final char c = source.charAt(i);
            if (c == '"') {
                i++;
                while (i < source.length() && source.charAt(i) != '"') {
                    i += source.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
            } else if (source.startsWith("//", i)) {
                while (i < source.length() && source.charAt(i) != '\n') {
                    out.setCharAt(i++, ' ');
                }
            } else if (source.startsWith("/*", i)) {
                final int end = source.indexOf("*/", i + 2);
                final int stop = end < 0 ? source.length() : end + 2;
                while (i < stop) {
                    if (source.charAt(i) != '\n') {
                        out.setCharAt(i, ' ');
                    }
                    i++;
                }
            } else {
                i++;
            }
        }
        return out.toString();
    }

    /** The top-level arguments of the call whose '(' is at {@code open}, whitespace removed. */
    static List<String> arguments(final String code, final int open) {
        final List<String> args = new ArrayList<>();
        int depth = 0;
        final StringBuilder cur = new StringBuilder();
        for (int i = open; i < code.length(); i++) {
            final char c = code.charAt(i);
            if (c == '(' || c == '{' || c == '[') {
                if (depth++ == 0) {
                    continue;
                }
            } else if (c == ')' || c == '}' || c == ']') {
                if (--depth == 0) {
                    args.add(cur.toString());
                    return args;
                }
            } else if (c == ',' && depth == 1) {
                args.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            if (!Character.isWhitespace(c)) {
                cur.append(c);
            }
        }
        throw new AssertionError("unbalanced call at offset " + open);
    }

    /** The archive context argument of a launch: the only one of Archive.launch, the second of the driver launches. */
    static String archiveContext(final String kind, final List<String> args) {
        return kind.equals("Archive") ? args.get(0) : args.get(1);
    }

    /** Every launch site of the file without the boot before it on the same context: "file:line kind(context)". */
    static List<String> unprepared(final String fileName, final String source) {
        final String code = code(source);
        final Map<Integer, String> prepared = new TreeMap<>();
        for (final Pattern p : List.of(KIT_PREPARE, MATCH_PREPARE)) {
            final Matcher m = p.matcher(code);
            while (m.find()) {
                final String first = arguments(code, m.end() - 1).get(0);
                prepared.put(m.start(), p == MATCH_PREPARE ? first + ".archiveContext()" : first);
            }
        }
        final List<String> out = new ArrayList<>();
        final Matcher m = LAUNCH.matcher(code);
        while (m.find()) {
            final String context = archiveContext(m.group(1), arguments(code, m.end() - 1));
            boolean ok = false;
            for (final Map.Entry<Integer, String> e : prepared.entrySet()) {
                if (e.getKey() < m.start() && (context.equals(e.getValue()) || context.startsWith(e.getValue() + "."))) {
                    ok = true;
                }
            }
            if (!ok) {
                final int line = (int)code.substring(0, m.start()).chars().filter(ch -> ch == '\n').count() + 1;
                out.add(fileName + ":" + line + " " + m.group(1) + ".launch(" + context + ")");
            }
        }
        return out;
    }

    @Test
    public void everyArchiveLaunchInProductionCodePassesTheArchiveBootFirst() throws IOException {
        final Path root = repoRoot();
        final List<String> missing = new ArrayList<>();
        final List<String> sites = new ArrayList<>();
        boolean excludedSeen = false;
        try (Stream<Path> modules = Files.list(root)) {
            for (final Path module : modules.filter(p -> Files.isDirectory(p.resolve("src").resolve("main"))).toList()) {
                try (Stream<Path> files = Files.walk(module.resolve("src").resolve("main"))) {
                    for (final Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                        final String source = Files.readString(f);
                        final String name = f.getFileName().toString();
                        if (!LAUNCH.matcher(code(source)).find()) {
                            continue;
                        }
                        sites.add(name);
                        if (name.equals(EXCLUDED)) {
                            excludedSeen = true;
                            continue;
                        }
                        missing.addAll(unprepared(name, source));
                    }
                }
            }
        }
        assertTrue("the exclusion names " + EXCLUDED + ", which no longer launches an archive: remove the exclusion",
                excludedSeen);
        assertTrue("the scan found the engine's launch sites: " + sites,
                sites.contains("AeronCluster.java") && sites.contains("SettlementJournalRuntime.java"));
        if (!missing.isEmpty()) {
            fail("archive launches without the archive boot on the same context before them: " + missing);
        }
    }

    /** The scanner itself: a launch after the boot passes, one before it or on another context does not. */
    @Test
    public void theScannerTellsAPreparedLaunchFromAnUnpreparedOne() {
        assertEquals(List.of(), unprepared("A.java", """
                class A { void a(Archive.Context ctx) {
                    final TailReport r = ArchiveBoot.prepare(ctx, ArchiveRole.MATCH, d, "match", b, l);
                    Archive.launch(ctx);
                } }"""));
        assertEquals(List.of(), unprepared("B.java", """
                class B { void b(ClusterConfig cfg) {
                    MatchArchiveBoot.prepare(cfg, null, d, b, l, null);
                    ClusteredMediaDriver.launch(driver(cfg)
                            .dirDeleteOnStart(true), cfg.archiveContext(), cfg.consensusModuleContext());
                } }"""));
        assertEquals(List.of("C.java:2 Archive.launch(ctx)"), unprepared("C.java", """
                class C { void c(Archive.Context ctx) {
                    Archive.launch(ctx);
                    ArchiveBoot.prepare(ctx, ArchiveRole.MATCH, d, "match", b, l);
                } }"""));
        assertEquals(List.of("D.java:3 Archive.launch(other)"), unprepared("D.java", """
                class D { void d(Archive.Context ctx, Archive.Context other) {
                    ArchiveBoot.prepare(ctx, ArchiveRole.MATCH, d, "match", b, l); // Archive.launch(ctx) in a comment
                    Archive.launch(other);
                } }"""));
    }

    private static final Pattern NEW_ARCHIVE_CONTEXT = Pattern.compile("\\bnew\\s+Archive\\.Context\\(\\)");
    private static final Pattern AUTHORITY_INSTALL = Pattern.compile("\\.install\\(");

    /**
     * Every archive context built in production code (except the backup's own archive) gets an
     * {@code ArchiveAuthority} installed in the same file: Aeron's archive default authenticates everyone and
     * authorises every request (purge, truncate, detach, delete) to any host that reaches the control port.
     */
    @Test
    public void everyArchiveContextInProductionCodeInstallsAnArchiveAuthority() throws IOException {
        final Path root = repoRoot();
        final List<String> missing = new ArrayList<>();
        final List<String> sites = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (final Path module : modules.filter(p -> Files.isDirectory(p.resolve("src").resolve("main"))).toList()) {
                try (Stream<Path> files = Files.walk(module.resolve("src").resolve("main"))) {
                    for (final Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                        final String code = code(Files.readString(f));
                        final String name = f.getFileName().toString();
                        final long contexts = NEW_ARCHIVE_CONTEXT.matcher(code).results().count();
                        if (contexts == 0 || name.equals(EXCLUDED)) {
                            continue;
                        }
                        sites.add(name);
                        final long installs = AUTHORITY_INSTALL.matcher(code).results().count();
                        if (!code.contains("ArchiveAuthority") || installs < contexts) {
                            missing.add(name + " (" + contexts + " archive context(s), " + installs + " install(s))");
                        }
                    }
                }
            }
        }
        assertTrue("the scan found the engine's archive contexts: " + sites,
                sites.contains("ClusterConfig.java") && sites.contains("SettlementJournalRuntime.java"));
        if (!missing.isEmpty()) {
            fail("archive contexts without an ArchiveAuthority installed: " + missing);
        }
    }
}

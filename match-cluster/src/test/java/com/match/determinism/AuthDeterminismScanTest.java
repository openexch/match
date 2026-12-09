// SPDX-License-Identifier: Apache-2.0
package com.match.determinism;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The engine decides only on what the log carries. A credential is checked by the authenticator when a session opens,
 * outside the state machine; the SessionOpen log event carries the minted principal (class, key id, users scope) and
 * every member decodes the same bytes. No code that runs inside the clustered service (the service callbacks, the log
 * applier, the demuxer, the engine, snapshot take and load) may touch a key table, a credential, the authenticator or
 * an auth setting (environment variable or system property).
 *
 * <p>The scan walks every Java source of match-cluster and match-common (main) so a new file is covered without being
 * listed, strips comments, and fails naming {@code path:line RULE} for each forbidden reference. The allowlist names
 * the boot wiring and policy classes that run before launch or in another process, each with its reason; an entry
 * may be narrowed to some rules only. A stale entry (one that matches nothing) also fails.</p>
 */
public class AuthDeterminismScanTest {

    enum AuthRule {
        KEY_TABLE("\\bAuthKeyTable\\b"),
        CREDENTIAL("\\b(ClusterCredentials|encodedCredentials)\\b"),
        CREDENTIALS_SUPPLIER("\\bCredentialsSupplier\\b"),
        AUTHENTICATOR("\\b(ClusterAuthenticator|Authenticator|AuthenticatorSupplier|authenticatorSupplier)\\b"),
        AUTH_POLICY("\\b(AuthPolicy|MatchAuth)\\b"),
        /** An archive's authority, or the owner credential it hands out: never on the log-apply path. */
        ARCHIVE_AUTHORITY("\\b(ArchiveAuthority|ownerCredentials)\\b"),
        AUTH_SETTING_NAME(null),
        AUTH_SETTING_READ("\\b(getenv|getProperty)\\s*\\(.*(?i:auth|secret|credential)");

        final Pattern pattern;

        AuthRule(final String regex) {
            this.pattern = regex == null ? null : Pattern.compile(regex);
        }
    }

    /** An identifier such as ME_AUTH_KEYS outside a string, or a string literal that is exactly a setting name. */
    private static final Pattern SETTING_IDENTIFIER = Pattern.compile("\\b[A-Z0-9_]*_AUTH_(KEYS|CREDENTIAL)\\b");
    private static final Pattern SETTING_LITERAL = Pattern.compile(
            "\"([A-Z0-9_]*_AUTH_(KEYS|CREDENTIAL)|[a-z0-9_.]*auth\\.(keys|credential))\"");
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"");

    record Allowed(Set<AuthRule> rules, String reason) {
    }

    record Finding(String path, int line, AuthRule rule, String text) {
        @Override
        public String toString() {
            return path + ":" + line + " " + rule + " " + text.strip();
        }
    }

    private static final Map<String, Allowed> CLUSTER_ALLOWLIST = new LinkedHashMap<>();
    
    static {
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/auth/MatchAuth.java",
                new Allowed(EnumSet.allOf(AuthRule.class),
                        "the auth policy: setting names, builds the authenticator from the key table at boot"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/persistence/ClusterConfig.java",
                new Allowed(EnumSet.allOf(AuthRule.class),
                        "boot wiring before launch: installs the consensus authenticator"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/persistence/ClusterBackupApp.java",
                new Allowed(EnumSet.allOf(AuthRule.class),
                        "cluster backup process main: presents its REPLICA credential as a client"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/auth/AuthMetrics.java",
                new Allowed(EnumSet.of(AuthRule.AUTHENTICATOR),
                        "renders the authenticator's counters for /metrics, built by ClusterConfig; the service gets text"));
        CLUSTER_ALLOWLIST.put("com/match/MatchSettingNames.java",
                new Allowed(EnumSet.of(AuthRule.AUTH_SETTING_NAME),
                        "the boot's accepted-settings list: names the key table and credential settings so the"
                                + " auth policy's own refusal fires for them; reads nothing"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/auth/ArchiveAuthority.java",
                new Allowed(EnumSet.of(AuthRule.KEY_TABLE, AuthRule.AUTHENTICATOR, AuthRule.CREDENTIAL,
                        AuthRule.CREDENTIALS_SUPPLIER, AuthRule.ARCHIVE_AUTHORITY),
                        "the member and journal archives' authenticator: checks a reader's credential at archive"
                                + " connect, outside the log, and hands the owner its archive credential"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/journal/SettlementJournalRuntime.java",
                new Allowed(EnumSet.of(AuthRule.KEY_TABLE, AuthRule.AUTH_SETTING_READ, AuthRule.ARCHIVE_AUTHORITY),
                        "journal archive boot wiring: reads the reader key ids at bootstrap and builds its"
                                + " ArchiveAuthority before the archive starts"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/auth/ArchiveAuthMetrics.java",
                new Allowed(EnumSet.of(AuthRule.ARCHIVE_AUTHORITY),
                        "renders the archive authorities' counters for /metrics, built by ClusterConfig; the service"
                                + " gets text"));
        CLUSTER_ALLOWLIST.put("com/match/infrastructure/persistence/BundleCaptureMain.java",
                new Allowed(EnumSet.of(AuthRule.AUTH_POLICY),
                        "bundle capture process main: hands the policy to the kit so it presents its REPLICA"
                                + " credential to the member archive"));
    }

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void theClusterModuleKeepsAuthOutOfTheStateMachine() {
        assertClean(Path.of("src", "main", "java"), CLUSTER_ALLOWLIST);
    }

    @Test
    public void theCommonModuleKeepsAuthOutOfTheStateMachine() {
        assertClean(Path.of("..", "match-common", "src", "main", "java"), Map.of());
    }

    /** Control: each rule fires on a planted reference, by path and line; comments do not count. */
    @Test
    public void controlPlantedReferencesAreReportedByPathAndLine() throws IOException {
        final Path root = tmp.getRoot().toPath();
        final Path file = root.resolve("com/match/application/engine/Planted.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, String.join("\n",
                "package com.match.application.engine;",
                "// AuthKeyTable ME_AUTH_KEYS in a comment is fine",
                "/* ClusterCredentials in a block comment is fine */",
                "class Planted {",
                "  Object t = com.openexchange.cluster.auth.AuthKeyTable.fromEnvironment(null);",
                "  String s = System.getenv(\"ME_AUTH_CREDENTIAL\");",
                "  io.aeron.security.CredentialsSupplier c;",
                "  String help = \"authenticated against ME_AUTH_KEYS\";",
                "  Object o = authority.ownerCredentials();",
                "}"), StandardCharsets.UTF_8);

        final List<String> found = scan(root).stream().map(Finding::toString).toList();
        assertTrue(found.toString(), found.stream().anyMatch(f -> f.startsWith(
                "com/match/application/engine/Planted.java:5 KEY_TABLE")));
        assertTrue(found.toString(), found.stream().anyMatch(f -> f.startsWith(
                "com/match/application/engine/Planted.java:6 AUTH_SETTING_NAME")));
        assertTrue(found.toString(), found.stream().anyMatch(f -> f.startsWith(
                "com/match/application/engine/Planted.java:6 AUTH_SETTING_READ")));
        assertTrue(found.toString(), found.stream().anyMatch(f -> f.startsWith(
                "com/match/application/engine/Planted.java:7 CREDENTIALS_SUPPLIER")));
        assertTrue(found.toString(), found.stream().anyMatch(f -> f.startsWith(
                "com/match/application/engine/Planted.java:9 ARCHIVE_AUTHORITY")));
        assertTrue(found.toString(), found.stream().noneMatch(f -> f.contains(".java:2 ")
                || f.contains(".java:3 ") || f.contains(".java:8 ")));
        assertEquals(found.toString(), 5, found.size());
    }

    private static void assertClean(final Path root, final Map<String, Allowed> allowlist) {
        final List<Finding> findings = scan(root);
        final List<String> violations = new ArrayList<>();
        final Set<String> used = new java.util.HashSet<>();
        for (final Finding f : findings) {
            final Allowed a = allowlist.get(f.path());
            if (a != null && a.rules().contains(f.rule())) {
                used.add(f.path());
            } else {
                violations.add(f.toString());
            }
        }
        if (!violations.isEmpty()) {
            fail("auth reference in state-machine code under " + root + " (the log carries the principal; keys,"
                    + " credentials and auth settings stay in the authenticator and boot wiring):\n  "
                    + String.join("\n  ", violations));
        }
        final List<String> stale = allowlist.keySet().stream().filter(p -> !used.contains(p)).toList();
        assertEquals("allowlist entries that match nothing under " + root + "; remove them", List.of(), stale);
    }

    static List<Finding> scan(final Path root) {
        final List<Finding> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(p -> p.toString().endsWith(".java")).sorted().forEach(p -> {
                final String rel = root.relativize(p).toString().replace('\\', '/');
                final List<String> lines = stripComments(read(p));
                for (int i = 0; i < lines.size(); i++) {
                    final String code = lines.get(i);
                    final String noStrings = STRING_LITERAL.matcher(code).replaceAll("\"\"");
                    for (final AuthRule rule : AuthRule.values()) {
                        final boolean hit = rule == AuthRule.AUTH_SETTING_NAME
                                ? SETTING_IDENTIFIER.matcher(noStrings).find() || SETTING_LITERAL.matcher(code).find()
                                : rule.pattern.matcher(rule == AuthRule.AUTH_SETTING_READ ? code : noStrings).find();
                        if (hit) {
                            out.add(new Finding(rel, i + 1, rule, code));
                        }
                    }
                }
            });
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static String read(final Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Lines with comments blanked; string and char literals kept; line numbers preserved. */
    static List<String> stripComments(final String src) {
        final StringBuilder b = new StringBuilder(src.length());
        int i = 0;
        final int n = src.length();
        while (i < n) {
            final char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i < n && !(src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') {
                        b.append('\n');
                    }
                    i++;
                }
                i += 2;
            } else if (c == '"' || c == '\'') {
                final boolean textBlock = c == '"' && src.startsWith("\"\"\"", i);
                if (textBlock) {
                    final int end = src.indexOf("\"\"\"", i + 3);
                    final int stop = end < 0 ? n : end + 3;
                    b.append(src, i, stop);
                    i = stop;
                    continue;
                }
                b.append(c);
                i++;
                while (i < n && src.charAt(i) != c && src.charAt(i) != '\n') {
                    if (src.charAt(i) == '\\' && i + 1 < n) {
                        b.append(src.charAt(i));
                        i++;
                    }
                    b.append(src.charAt(i));
                    i++;
                }
                if (i < n && src.charAt(i) == c) {
                    b.append(c);
                    i++;
                }
            } else {
                b.append(c);
                i++;
            }
        }
        return List.of(b.toString().split("\n", -1));
    }
}

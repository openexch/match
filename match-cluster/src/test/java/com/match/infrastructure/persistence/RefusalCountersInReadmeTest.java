// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/** The README's table of refusal counters and the counters the member registers are the same set. */
public class RefusalCountersInReadmeTest {

    private static final Path SOURCES = Path.of("src", "main", "java", "com", "match", "infrastructure");
    private static final Pattern REGISTERED = Pattern.compile("counter\\((?:sb, )?\"(match_[a-z0-9_]+)\"");
    private static final Pattern NAMED = Pattern.compile("`(match_[a-z0-9_]+)`");
    private static final Pattern REFUSAL = Pattern.compile(
            "reject|refus|invalid|unauthorized|malformed|denied|mismatch|above_ceiling|unknown_template");

    @Test
    public void everyRefusalCounterIsDocumentedAndEveryDocumentedOneExists() throws IOException {
        final Set<String> registered = names(REGISTERED,
                Files.readString(SOURCES.resolve("persistence").resolve("AppClusteredService.java"))
                        + Files.readString(SOURCES.resolve("auth").resolve("AuthMetrics.java")));
        final Set<String> documented = names(NAMED, section(Files.readString(Path.of("..", "README.md"))));
        assertFalse(registered.isEmpty());

        final Set<String> undocumented = new TreeSet<>(registered);
        undocumented.removeIf(n -> !REFUSAL.matcher(n).find());
        undocumented.removeAll(documented);
        assertEquals("refusal counters the README does not name", Set.of(), undocumented);

        final Set<String> gone = new TreeSet<>(documented);
        gone.removeAll(registered);
        assertEquals("counters the README names and nothing registers", Set.of(), gone);
    }

    private static String section(final String readme) {
        final int from = readme.indexOf("### Refused and unreadable input\n");
        return readme.substring(from, readme.indexOf("\n## ", from));
    }

    private static Set<String> names(final Pattern pattern, final String text) {
        final Set<String> out = new TreeSet<>();
        final Matcher m = pattern.matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }
}

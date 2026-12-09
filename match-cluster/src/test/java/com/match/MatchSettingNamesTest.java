// SPDX-License-Identifier: Apache-2.0
package com.match;

import com.openexchange.cluster.UnknownSettings;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The accepted list of {@code match-cluster.jar} is what the jar reads under {@code MATCH_}, {@code ME_} and
 * {@code match.}: every such name in the main sources (match-cluster and match-common) is accepted or a named
 * non-setting. A new setting that is not added to {@link MatchSettingNames} fails here, before a deploy that sets it
 * fails at boot.
 */
public class MatchSettingNamesTest {

    private static final Pattern ENV_NAME = Pattern.compile("\\b(?:MATCH|ME)_[A-Z0-9_]*[A-Z0-9]\\b");
    private static final Pattern PROPERTY_NAME = Pattern.compile("\"(match\\.[a-z0-9.]*[a-z0-9])\"");

    /** Names in the sources that are not settings of this jar, each with its reason. */
    private static final Map<String, String> NOT_SETTINGS = Map.of(
            "MATCH_FIELDS", "a field list constant",
            "MATCH_LIMIT", "an order reject reason",
            "MATCH_JOURNAL", "a journal name constant",
            "MATCH_SETTLEMENT", "a journal name constant",
            "MATCH_JAR", "the launcher's jar path, unset before the JVM starts");

    private static Map<String, String> namesInSources() throws IOException {
        final Map<String, String> found = new TreeMap<>();
        for (final Path root : List.of(Path.of("src", "main", "java"),
                Path.of("..", "match-common", "src", "main", "java"))) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (final Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    if (f.toString().contains("/generated/")) {
                        continue;
                    }
                    final String text = Files.readString(f);
                    for (final Pattern p : List.of(ENV_NAME, PROPERTY_NAME)) {
                        final Matcher m = p.matcher(text);
                        while (m.find()) {
                            found.putIfAbsent(m.groupCount() > 0 ? m.group(1) : m.group(), f.getFileName().toString());
                        }
                    }
                }
            }
        }
        return found;
    }

    @Test
    public void everyNameUnderThePrefixesInTheSourcesIsAcceptedOrANamedNonSetting() throws IOException {
        final Set<String> accepted = MatchSettingNames.accepted();
        final Map<String, String> unexplained = new TreeMap<>();
        namesInSources().forEach((name, file) -> {
            if (!accepted.contains(name) && !NOT_SETTINGS.containsKey(name)) {
                unexplained.put(name, file);
            }
        });
        assertEquals("a name under MATCH_/ME_/match. that match-cluster.jar would refuse at boot: add it to"
                + " MatchSettingNames if the jar reads it, else to NOT_SETTINGS with the reason", Map.of(), unexplained);
    }

    @Test
    public void everyAcceptedNameIsUnderThePrefixesAndInTheSources() throws IOException {
        final Map<String, String> inSources = namesInSources();
        for (final String name : MatchSettingNames.accepted()) {
            assertTrue(name, name.startsWith("MATCH_") || name.startsWith("ME_") || name.startsWith("match."));
            assertTrue("accepted but named nowhere in the sources: " + name, inSources.containsKey(name));
        }
    }

    @Test
    public void theNamesTheDeployFilesSetAreAccepted() {
        assertNull(UnknownSettings.refusal("match-cluster.jar", MatchSettingNames.ENV_PREFIXES,
                MatchSettingNames.PROPERTY_PREFIXES, MatchSettingNames.accepted(),
                List.of("ME_AUTH_KEYS", "ME_AUTH_CREDENTIAL", "MATCH_ENGINE_FROM_CONFIG", "CLUSTER_NODE", "BASE_DIR",
                        "SETTLEMENT_JOURNAL_ENABLED"),
                List.of("match.auth.keys", "match.egress.buffer.max", "aeron.dir")));
    }

    @Test
    public void aMisspeltNameAndAnotherProcesssSettingAreRefused() {
        final String line = UnknownSettings.refusal("match-cluster.jar", MatchSettingNames.ENV_PREFIXES,
                MatchSettingNames.PROPERTY_PREFIXES, MatchSettingNames.accepted(),
                List.of("ME_AUTH_KEY", "MATCH_STATE_DIR"), List.of("match.drills"));
        assertTrue(line, line.contains("the environment variables MATCH_STATE_DIR, ME_AUTH_KEY"
                + " and the system property match.drills are not a setting of this process"));
    }
}

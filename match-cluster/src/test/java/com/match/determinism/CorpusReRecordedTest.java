// SPDX-License-Identifier: Apache-2.0
package com.match.determinism;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The 18 corpus scenarios recorded under behaviour 1 (the legacy CREATE / CANCEL / UPDATE verbs) were re-recorded
 * under behaviour 2 as durable commands ({@code GENESIS}, then {@code DCREATE} / {@code DCANCEL} / {@code DUPDATE}).
 * Their story is unchanged: each new golden, without its {@code OUTCOME} lines (one per durable command, the record 3
 * only behaviour 2 has) and with every omsOrderId set back to 0 (a behaviour-1 command carried none, a durable one
 * carries its own), is the behaviour-1 golden byte for byte. The SHA-256 of each behaviour-1 golden is pinned in
 * {@code corpus-rerecorded/behaviour1-goldens.sha256}.
 */
public class CorpusReRecordedTest {

    private static final Path DIR = Path.of("src", "test", "resources", "determinism");
    private static final Path PINS = Path.of("src", "test", "resources", "corpus-rerecorded",
            "behaviour1-goldens.sha256");

    /** The new golden reduced to what a behaviour-1 run printed. */
    static String withoutTheBehaviourTwoAdditions(final String golden) {
        final StringBuilder sb = new StringBuilder();
        for (final String line : golden.split("\n", -1)) {
            if (line.startsWith("OUTCOME")) {
                continue;
            }
            sb.append(line.replaceAll("\\b(oms|takerOms|makerOms)=\\d+", "$1=0")).append('\n');
        }
        // split keeps the empty tail after the final newline: drop the one extra newline it added
        return sb.substring(0, sb.length() - 1);
    }

    @Test
    public void everyReRecordedGoldenIsItsBehaviourOneGoldenPlusTheOutcomesAndTheOmsIds() throws IOException {
        final List<String> pins = Files.readAllLines(PINS, StandardCharsets.UTF_8);
        assertEquals("18 re-recorded scenarios", 18, pins.size());
        for (final String pin : pins) {
            final String sha = pin.substring(0, 64);
            final String name = pin.substring(66);
            final String golden = Files.readString(DIR.resolve(name), StandardCharsets.UTF_8);
            assertTrue(name + " now carries outcomes", golden.contains("OUTCOME"));
            final String scenario = Files.readString(DIR.resolve(name.replace(".golden", ".scenario")),
                    StandardCharsets.UTF_8);
            assertTrue(name + " starts at its genesis", scenario.contains("GENESIS behaviour=2"));
            assertEquals(name + ": the story changed", sha, sha256(withoutTheBehaviourTwoAdditions(golden)));
        }
    }

    /** Negative control: a changed event line is caught. */
    @Test
    public void aChangedEventLineIsCaught() throws IOException {
        final String pin = Files.readAllLines(PINS, StandardCharsets.UTF_8).get(0);
        final String golden = Files.readString(DIR.resolve(pin.substring(66)), StandardCharsets.UTF_8);
        final String drifted = golden.replaceFirst("status=NEW", "status=FILLED");
        assertTrue(!drifted.equals(golden));
        assertTrue(!pin.substring(0, 64).equals(sha256(withoutTheBehaviourTwoAdditions(drifted))));
    }

    private static String sha256(final String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

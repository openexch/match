// SPDX-License-Identifier: Apache-2.0
package com.match;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A refused membership setting on the real entry point: {@code com.match.Main} in a child JVM without
 * {@code CLUSTER_ADDRESSES}, {@code CLUSTER_PORT_BASE} or {@code BASE_DIR}, or with an ambiguous {@code CLUSTER_NODE},
 * exits 78 (a refused setting, which the units never restart; deploy/bin/match-launch) with one
 * {@code [CLUSTER-MEMBERSHIP] REFUSED} line, and starts nothing.
 */
public class MembershipRefusalProcessTest {

    private record Run(int exit, String out, String err) { }

    private static Run run(final Map<String, String> env, final List<String> jvmArgs) throws Exception {
        final Path dir = Files.createTempDirectory("match-membership-refusal-");
        final List<String> cmd = new ArrayList<>();
        cmd.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(jvmArgs);
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), "com.match.Main"));
        final ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        // A clean child: no engine setting from the developer's shell, then the row's.
        pb.environment().keySet().removeIf(k -> k.startsWith("SETTLEMENT_JOURNAL_") || k.startsWith("SNAPSHOT_")
                || k.startsWith("TRANSPORT_") || k.startsWith("CLUSTER_") || k.startsWith("MATCH_")
                || k.startsWith("ENGINE_") || k.startsWith("ME_AUTH_") || k.startsWith("AERON_")
                || k.equals("BASE_DIR") || k.equals("METRICS_PORT"));
        pb.environment().putAll(env);
        final File out = dir.resolve("out.txt").toFile();
        final File err = dir.resolve("err.txt").toFile();
        pb.redirectOutput(out).redirectError(err);
        final Process p = pb.start();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("the child did not exit within 60 s: it started instead of refusing; stderr="
                    + Files.readString(err.toPath()));
        }
        return new Run(p.exitValue(), Files.readString(out.toPath()), Files.readString(err.toPath()));
    }

    private static void assertRefused(final Run r, final String line) {
        final String all = r.out + r.err;
        assertEquals("exit code; output=" + all, 78, r.exit);
        assertTrue("one refusal line naming the setting: " + all, all.contains(line));
        assertFalse("no Aeron component started: " + all,
                all.contains("Driver mode") || all.contains("SERVICE onStart"));
    }

    @Test
    public void aMemberWithoutClusterAddressesExits78() throws Exception {
        assertRefused(run(Map.of("CLUSTER_NODE", "0"), List.of()),
                "[CLUSTER-MEMBERSHIP] REFUSED CLUSTER_ADDRESSES is required (one host per member)");
    }

    @Test
    public void aMemberWithoutAPortBaseExits78() throws Exception {
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "BASE_DIR", "/nonexistent"),
                        List.of()),
                "[CLUSTER-MEMBERSHIP] REFUSED CLUSTER_PORT_BASE is required"
                        + " (the first port of the member's port block)");
    }

    @Test
    public void aMemberWithoutAStateDirectoryExits78() throws Exception {
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300"),
                        List.of()),
                "[CLUSTER-MEMBERSHIP] REFUSED BASE_DIR is required (the state directory, on disk)");
    }

    @Test
    public void anEnvAndPropertyThatDisagreeExit78() throws Exception {
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost,localhost"),
                        List.of("-Dnode.id=1")),
                "[CLUSTER-MEMBERSHIP] REFUSED CLUSTER_NODE='0' and -Dnode.id='1' disagree; set one");
    }
}

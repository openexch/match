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

    /** What a line starts with outside the systemd journal. */
    private static final String TIME = "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z ";

    private record Run(int exit, String out, String err) { }

    private static Run run(final Map<String, String> env, final List<String> jvmArgs) throws Exception {
        return run(env, jvmArgs, List.of());
    }

    private static Run run(final Map<String, String> env, final List<String> jvmArgs, final List<String> args)
            throws Exception {
        return run("com.match.Main", env, jvmArgs, args);
    }

    private static Run run(final String main, final Map<String, String> env, final List<String> jvmArgs,
                           final List<String> args) throws Exception {
        final Path dir = Files.createTempDirectory("match-membership-refusal-");
        final List<String> cmd = new ArrayList<>();
        cmd.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(jvmArgs);
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), main));
        cmd.addAll(args);
        final ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        // A clean child: no engine setting from the developer's shell, then the row's.
        pb.environment().keySet().removeIf(k -> k.startsWith("SETTLEMENT_JOURNAL_") || k.startsWith("SNAPSHOT_")
                || k.startsWith("TRANSPORT_") || k.startsWith("CLUSTER_") || k.startsWith("MATCH_")
                || k.startsWith("ENGINE_") || k.startsWith("ME_AUTH_") || k.startsWith("AERON_")
                || k.equals("BASE_DIR") || k.equals("METRICS_PORT") || k.startsWith("RETENTION_")
                || k.startsWith("JOURNAL_RETENTION_"));
        // the kit settings a member requires, at the deploy values; a row sets one to "" to leave it unset
        pb.environment().putAll(KitTestSettings.childEnv());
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

    /** A member's lifecycle setting has no default: unset, the member refuses before anything is registered. */
    @Test
    public void aMemberWithoutTheRejoinWaitExits78() throws Exception {
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                        "BASE_DIR", state.toString(), "ENGINE_REJOIN_WAIT_MS", ""), List.of()),
                "[LIFECYCLE] REFUSED ENGINE_REJOIN_WAIT_MS (or -Dengine.rejoin.wait.ms) is required");
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    /** A window no longer than the leader heartbeat timeout: refused before anything starts, not by a restart loop. */
    @Test
    public void aPeerWindowAsShortAsTheHeartbeatTimeoutExits78() throws Exception {
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                        "BASE_DIR", state.toString(), "ENGINE_REJOIN_PEER_WINDOW_MS", "1000"), OPENS),
                "ENGINE_REJOIN_PEER_WINDOW_MS=1000: it must be larger than the leader heartbeat timeout (1000 ms)");
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    @Test
    public void aMemberWithoutAUsableSessionLimitExits78() throws Exception {
        final String[][] rows = {
            {"", "setting refused: MATCH_MAX_CLIENT_SESSIONS is required (16..1024)"},
            {"15", "setting refused: MATCH_MAX_CLIENT_SESSIONS=15: out of range (16..1024)"},
            {"1025", "setting refused: MATCH_MAX_CLIENT_SESSIONS=1025: out of range (16..1024)"},
            {"many", "setting refused: MATCH_MAX_CLIENT_SESSIONS=many: not a whole number (16..1024)"},
            {"+18", "setting refused: MATCH_MAX_CLIENT_SESSIONS=+18: not a whole number (16..1024)"}};
        for (final String[] row : rows) {
            final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
            assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                            "BASE_DIR", state.toString(), "CLUSTER_TIME_UNIT", "us",
                            "MATCH_MAX_CLIENT_SESSIONS", row[0]), OPENS),
                    row[1]);
        }
    }

    @Test
    public void aMemberWithoutAPortStrideExits78() throws Exception {
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                        "BASE_DIR", state.toString(), "CLUSTER_PORT_STRIDE", ""), List.of()),
                "[LIFECYCLE] REFUSED CLUSTER_PORT_STRIDE (or -Dcluster.port.stride) is required");
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    @Test
    public void aMemberWithoutTheRetentionFloorExits78() throws Exception {
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                        "BASE_DIR", state.toString(), "RETENTION_FLOOR", ""), List.of()),
                "[LIFECYCLE] REFUSED RETENTION_FLOOR");
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    /** The jar manifest's Add-Opens, for a child that gets as far as building the service. */
    private static final List<String> OPENS = List.of("--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
            "--add-opens", "java.base/java.nio=ALL-UNNAMED", "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens", "java.base/java.util.zip=ALL-UNNAMED");

    /** An archive control channel never listens on a wildcard: the journal archive's bind, then the member address. */
    @Test
    public void aWildcardArchiveBindExits78BeforeAnything() throws Exception {
        for (final String bind : new String[] {"0.0.0.0", "::", "[::]", "*", ""}) {
            final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
            final Path journal = Files.createTempDirectory("match-refusal-journal-").resolve("journal");
            assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                            "BASE_DIR", state.toString(), "SETTLEMENT_JOURNAL_ENABLED", "true",
                            "SETTLEMENT_JOURNAL_DIR", journal.toString(), "SETTLEMENT_JOURNAL_ARCHIVE_BIND", bind),
                            OPENS),
                    "SETTLEMENT_JOURNAL_ARCHIVE_BIND='" + bind.trim() + "' is a wildcard");
            assertFalse(bind + ": nothing written under BASE_DIR", Files.exists(state));
            assertFalse(bind + ": nothing written under SETTLEMENT_JOURNAL_DIR", Files.exists(journal));
        }
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "0.0.0.0", "CLUSTER_PORT_BASE", "9300",
                        "BASE_DIR", state.toString()), OPENS),
                "CLUSTER_ADDRESSES entry of member 0='0.0.0.0' is a wildcard");
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    /**
     * The journal archive's readers are named, never defaulted: SETTLEMENT_JOURNAL_READER_KEY_IDS unset, blank,
     * malformed, naming a key that is not in ME_AUTH_KEYS or a key of another class exits 78 before anything exists.
     */
    @Test
    public void aMissingOrForeignJournalReaderKeyIdExits78BeforeAnything() throws Exception {
        final String[][] rows = {
            {null, "SETTLEMENT_JOURNAL_READER_KEY_IDS is required"},
            {" ", "SETTLEMENT_JOURNAL_READER_KEY_IDS is required"},
            {"1,x", "SETTLEMENT_JOURNAL_READER_KEY_IDS entry 2 ('x') is not a key id"},
            {"9", "SETTLEMENT_JOURNAL_READER_KEY_IDS names key id 9, which is not in ME_AUTH_KEYS"},
            {"1,7", "SETTLEMENT_JOURNAL_READER_KEY_IDS names key id 7 of class REPLICA"},
        };
        for (final String[] row : rows) {
            final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
            final Path journal = Files.createTempDirectory("match-refusal-journal-").resolve("journal");
            final Map<String, String> env = new java.util.HashMap<>(Map.of("CLUSTER_NODE", "0",
                    "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300", "BASE_DIR", state.toString(),
                    "SETTLEMENT_JOURNAL_ENABLED", "true", "SETTLEMENT_JOURNAL_DIR", journal.toString(),
                    "ME_AUTH_KEYS", com.match.infrastructure.persistence.TestAuth.KEYS,
                    "ME_AUTH_CREDENTIAL", com.match.infrastructure.persistence.TestAuth.MEMBER_CREDENTIAL,
                    "CLUSTER_TIME_UNIT", "us"));
            if (row[0] != null) {
                env.put("SETTLEMENT_JOURNAL_READER_KEY_IDS", row[0]);
            }
            assertRefused(run(env, OPENS), row[1]);
            assertFalse(row[0] + ": nothing written under BASE_DIR", Files.exists(state));
            assertFalse(row[0] + ": nothing written under SETTLEMENT_JOURNAL_DIR", Files.exists(journal));
        }
    }

    /** Which readers are the settlement bridges is named, never defaulted: a bad list exits 78 before anything. */
    @Test
    public void aMissingOrForeignJournalBridgeKeyIdExits78BeforeAnything() throws Exception {
        final String[][] rows = {
            {null, "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS is required"},
            {"3", "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS names key id 3, which is not in"},
        };
        for (final String[] row : rows) {
            final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
            final Path journal = Files.createTempDirectory("match-refusal-journal-").resolve("journal");
            final Map<String, String> env = new java.util.HashMap<>(Map.of("CLUSTER_NODE", "0",
                    "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300", "BASE_DIR", state.toString(),
                    "SETTLEMENT_JOURNAL_ENABLED", "true", "SETTLEMENT_JOURNAL_DIR", journal.toString(),
                    "ME_AUTH_KEYS", com.match.infrastructure.persistence.TestAuth.KEYS,
                    "ME_AUTH_CREDENTIAL", com.match.infrastructure.persistence.TestAuth.MEMBER_CREDENTIAL,
                    "CLUSTER_TIME_UNIT", "us", "SETTLEMENT_JOURNAL_READER_KEY_IDS", "1"));
            if (row[0] != null) {
                env.put("SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS", row[0]);
            }
            assertRefused(run(env, OPENS), row[1]);
            assertFalse(row[0] + ": nothing written under BASE_DIR", Files.exists(state));
            assertFalse(row[0] + ": nothing written under SETTLEMENT_JOURNAL_DIR", Files.exists(journal));
        }
    }

    /**
     * The key table is read from the environment only: a set {@code -Dmatch.auth.keys} beside a valid
     * {@code ME_AUTH_KEYS} exits 78, naming the property and never its value.
     */
    @Test
    public void aSetKeysPropertyExits78() throws Exception {
        final String secret = "7e".repeat(32);
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        final Run r = run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                        "BASE_DIR", state.toString(),
                        "ME_AUTH_KEYS", com.match.infrastructure.persistence.TestAuth.KEYS,
                        "ME_AUTH_CREDENTIAL", com.match.infrastructure.persistence.TestAuth.MEMBER_CREDENTIAL,
                        "CLUSTER_TIME_UNIT", "us"),
                withOpens("-Dmatch.auth.keys=7:REPLICA:" + secret + "::users=*"));
        assertRefused(r, "-Dmatch.auth.keys is set; the match key table is read only from the environment variable"
                + " ME_AUTH_KEYS");
        assertFalse("never the value: " + r.out + r.err, (r.out + r.err).contains(secret));
    }

    /** {@link #OPENS} (the engine's Aeron and Agrona start needs them) and {@code arg}. */
    private static List<String> withOpens(final String arg) {
        final List<String> args = new ArrayList<>(OPENS);
        args.add(arg);
        return args;
    }

    /** The member takes no argument: one refuses the boot before any setting is read, and is not echoed. */
    @Test
    public void anArgumentExits78BeforeAnything() throws Exception {
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        final Run r = run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                "BASE_DIR", state.toString()), List.of(), List.of("member", "s3cr3t"));
        assertRefused(r, "FATAL: match-cluster.jar refused to start: it takes no argument, got 2");
        assertTrue("the line has its time: " + r.err, r.err.matches("(?s)" + TIME + "FATAL: .*"));
        assertFalse("the argument is not printed", (r.out + r.err).contains("s3cr3t"));
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    /** A MATCH_/ME_ variable or match. property the jar does not read refuses the boot, named, its value not printed. */
    @Test
    public void anUnknownSettingUnderTheOwnPrefixesExits78BeforeAnything() throws Exception {
        final Path state = Files.createTempDirectory("match-refusal-state-").resolve("state");
        final Run r = run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost", "CLUSTER_PORT_BASE", "9300",
                "BASE_DIR", state.toString(), "ME_AUTH_KEY", "v4lue"), List.of("-Dmatch.egres.drain.max=1"));
        assertRefused(r, "FATAL: match-cluster.jar refused to start: the environment variable ME_AUTH_KEY and the"
                + " system property match.egres.drain.max are not a setting of this process");
        assertFalse("the value is not printed", (r.out + r.err).contains("v4lue"));
        assertFalse("nothing written under BASE_DIR", Files.exists(state));
    }

    @Test
    public void anEnvAndPropertyThatDisagreeExit78() throws Exception {
        assertRefused(run(Map.of("CLUSTER_NODE", "0", "CLUSTER_ADDRESSES", "localhost,localhost"),
                        List.of("-Dnode.id=1")),
                "[CLUSTER-MEMBERSHIP] REFUSED CLUSTER_NODE='0' and -Dnode.id='1' disagree; set one");
    }
}

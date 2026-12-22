// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The four archive durability settings of the profile, read by the production member process
 * ({@code com.match.Main}): {@code ARCHIVE_FILE_SYNC_LEVEL}, {@code ARCHIVE_HOST_RESTART_VERIFY},
 * {@code ARCHIVE_HOST_RESTART_MIN_SEGMENTS} and {@code ARCHIVE_EVIDENCE_MAX_BYTES}. None has a default: a missing,
 * empty or malformed value, or an Aeron sync property that contradicts the level, stops the member with exit 78 and
 * one {@code [ARCHIVE-TAIL] REFUSED} line naming the key, before any Aeron component and before any archive file is
 * written; on an embedded and on an external driver. A valid level reaches the member archive, the settlement journal
 * archive (never below 1) and the consensus module: the member boots, and its post-launch check would stop it if any
 * of the three did not carry the level.
 */
public class MeArchiveDurabilityBootTest {

    private static final String LEVEL = "ARCHIVE_FILE_SYNC_LEVEL";
    private static final String VERIFY = "ARCHIVE_HOST_RESTART_VERIFY";
    private static final String MIN_SEGMENTS = "ARCHIVE_HOST_RESTART_MIN_SEGMENTS";
    private static final String EVIDENCE = "ARCHIVE_EVIDENCE_MAX_BYTES";

    /** A free port whose stride-0 member block (the child's port base is this minus the endpoint offset) is free too. */
    private static int freePort() {
        return com.match.TestPorts.base() + com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET;
    }

    /** A standalone member with the profile's four values, {@code overrides} applied (null removes a key). */
    private static Map<String, String> env(final Path work, final int probe, final Map<String, String> overrides) {
        final Map<String, String> env = new HashMap<>(MemberProcess.standaloneEnv(work,
                probe - com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET));
        env.put(LEVEL, "0");
        env.put(VERIFY, "recent");
        env.put(MIN_SEGMENTS, "2");
        env.put(EVIDENCE, "268435456");
        env.putAll(overrides);
        return env;
    }

    private static Map<String, String> one(final String key, final String value) {
        final Map<String, String> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    private static void assertRefused(final MemberProcess.Driver mode, final Map<String, String> overrides,
                                      final List<String> jvmArgs, final String reason, final String key)
            throws Exception {
        final Path work = Files.createTempDirectory("archive-durability-" + mode + "-");
        try (MemberProcess p = MemberProcess.launch(work, mode, MatchMemberCompat.MEMBER_COMPAT,
                env(work, freePort(), overrides), jvmArgs)) {
            final MemberProcess.Exit exit = p.awaitExit(60_000);
            final String log = p.log();
            final String what = mode + " " + overrides + " " + jvmArgs;
            assertEquals(what + " exit: " + log, 78, exit.code());
            assertTrue(what + " names the reason and the key: " + log,
                    log.contains("[ARCHIVE-TAIL] REFUSED reason=" + reason) && log.contains("key=" + key));
            assertFalse(what + " refused before any Aeron component: " + log, log.contains("Driver mode"));
            assertFalse(what + " no archive file written",
                    Files.exists(work.resolve("state").resolve(ClusterConfig.ARCHIVE_SUB_DIR).resolve("oe-archive-format")));
        } finally {
            org.agrona.IoUtil.delete(work.toFile(), true);
        }
    }

    @Test
    public void everyMissingOrMalformedSettingRefusesTheStartNamingTheKey() throws Exception {
        final MemberProcess.Driver e = MemberProcess.Driver.EMBEDDED;
        assertRefused(e, one(LEVEL, null), List.of(), "ARCHIVE_SETTING_MISSING", LEVEL);
        for (final String bad : new String[]{"", "3", "-1", "01", " 1"}) {
            assertRefused(e, one(LEVEL, bad), List.of(), "ARCHIVE_SETTING_INVALID", LEVEL);
        }
        assertRefused(e, one(VERIFY, null), List.of(), "ARCHIVE_SETTING_MISSING", VERIFY);
        assertRefused(e, one(VERIFY, "Recent"), List.of(), "ARCHIVE_SETTING_INVALID", VERIFY);
        assertRefused(e, one(MIN_SEGMENTS, "0"), List.of(), "ARCHIVE_SETTING_INVALID", MIN_SEGMENTS);
        assertRefused(e, one(MIN_SEGMENTS, "1025"), List.of(), "ARCHIVE_SETTING_INVALID", MIN_SEGMENTS);
        assertRefused(e, one(EVIDENCE, ""), List.of(), "ARCHIVE_SETTING_INVALID", EVIDENCE);
        assertRefused(e, one(EVIDENCE, Long.toString((1L << 40) + 1)), List.of(), "ARCHIVE_SETTING_INVALID",
                EVIDENCE);
        // an Aeron property that contradicts the profile's level
        assertRefused(e, one(LEVEL, "1"), List.of("-Daeron.archive.file.sync.level=0"), "ARCHIVE_SETTING_CONFLICT",
                LEVEL);
        assertRefused(e, one(LEVEL, "0"), List.of("-Daeron.cluster.file.sync.level=2"), "ARCHIVE_SETTING_CONFLICT",
                LEVEL);
        // the external driver mode reads the same settings at the same point
        assertRefused(MemberProcess.Driver.EXTERNAL, one(LEVEL, null), List.of(), "ARCHIVE_SETTING_MISSING", LEVEL);
        assertRefused(MemberProcess.Driver.EXTERNAL, one(LEVEL, "01"), List.of(), "ARCHIVE_SETTING_INVALID", LEVEL);
    }

    /**
     * A valid level boots: both archives prepared at their level (the settlement journal at {@code max(level, 1)}),
     * then the member is ready, which it is only after its post-launch check found the member archive, the journal
     * archive and the consensus module at that level.
     */
    private static void assertBootsAt(final MemberProcess.Driver mode, final String level, final int journalLevel)
            throws Exception {
        final Path work = Files.createTempDirectory("archive-durability-ok-" + mode + "-");
        final int probe = freePort();
        final Map<String, String> overrides = new HashMap<>();
        overrides.put(LEVEL, level);
        overrides.put("SETTLEMENT_JOURNAL_ENABLED", "true");
        overrides.put("SETTLEMENT_JOURNAL_DIR", work.resolve("journal").toString());
        overrides.put("SETTLEMENT_JOURNAL_READER_KEY_IDS", TestAuth.JOURNAL_READER_KEY_IDS);
        overrides.put("SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS", TestAuth.JOURNAL_BRIDGE_KEY_IDS);
        try (MemberProcess p = MemberProcess.launch(work, mode, MatchMemberCompat.MEMBER_COMPAT,
                env(work, probe, overrides), new ArrayList<>())) {
            p.awaitReady(probe, 90_000);
            final String log = p.log();
            assertTrue(mode + " member archive prepared at " + level + ": " + log, log.contains(
                    "[ARCHIVE-TAIL] archive=match dir=") && containsLine(log, "archive=match dir=",
                    "effective_sync_level=" + level + " file_sync_level=" + level + " "));
            assertTrue(mode + " journal archive prepared at " + journalLevel + ": " + log, containsLine(log,
                    "archive=match-journal dir=", "effective_sync_level=" + journalLevel + " file_sync_level=" + level
                            + " "));
            assertTrue(mode + " marker written in the member archive", Files.exists(work.resolve("state")
                    .resolve(ClusterConfig.ARCHIVE_SUB_DIR).resolve("oe-archive-format")));
            final String[] metrics = ArchiveFiles.get(probe, "/metrics");
            assertEquals("200", metrics[0]);
            for (final String archive : new String[]{"match", "match-journal"}) {
                assertEquals(mode + " " + archive + " loss gauge: " + metrics[1], Long.valueOf(0), ArchiveFiles.series(
                        metrics[1], "match_archive_host_restart_loss_unacked{archive=\"" + archive + "\"}"));
                assertEquals(mode + " " + archive + " repairs", Long.valueOf(0), ArchiveFiles.series(metrics[1],
                        "match_archive_tail_repairs_total{archive=\"" + archive + "\"}"));
            }
        } finally {
            org.agrona.IoUtil.delete(work.toFile(), true);
        }
    }

    private static boolean containsLine(final String log, final String marker, final String text) {
        for (final String line : log.split("\n")) {
            if (line.contains(marker) && line.contains(" prepared ") && line.contains(text)) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void aValidLevelReachesBothArchivesAndTheConsensusModuleInBothDriverModes() throws Exception {
        assertBootsAt(MemberProcess.Driver.EMBEDDED, "1", 1);
        assertBootsAt(MemberProcess.Driver.EXTERNAL, "0", 1);
        assertBootsAt(MemberProcess.Driver.EMBEDDED, "2", 2);
    }
}

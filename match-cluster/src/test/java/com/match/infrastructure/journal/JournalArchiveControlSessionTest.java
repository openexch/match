// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.persistence.AppClusteredService;
import com.match.infrastructure.persistence.ClusterConfig;
import com.match.infrastructure.persistence.TestAuth;
import com.openexchange.cluster.ArchiveBoot;
import com.openexchange.cluster.ArchiveDurability;
import com.openexchange.cluster.BuildInfo;
import io.aeron.ChannelUri;
import io.aeron.archive.Archive;
import org.agrona.SystemUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;

/** An archive ends a session whose unread messages fill the window: on both archives of a member pings alone must not. */
public class JournalArchiveControlSessionTest {

    /** One ping: the frame header (32), the message header (8) and the session id (8), aligned to a frame (32). */
    private static final long PING_FRAME_BYTES = 64;

    @Rule
    public final TemporaryFolder dir = new TemporaryFolder();

    @Test
    public void anIdleClientOfTheMemberArchiveKeepsItsSessionForWeeks() {
        final ClusterConfig cfg = ClusterConfig.create(TestAuth.memberEnv(), 0, 0, List.of("localhost"),
                List.of("localhost"), 27_000, dir.getRoot(), new AppClusteredService());
        assertWeeks(cfg.archiveContext());
    }

    @Test
    public void anIdleClientOfTheJournalArchiveKeepsItsSessionForWeeks() {
        final SettlementJournalRuntime runtime = SettlementJournalRuntime.create(0, 27_000, dir.getRoot().toPath(),
                1 << 20, TestAuth.keyTable(), TestAuth.JOURNAL_READERS, TestAuth.JOURNAL_BRIDGES);
        try (ArchiveBoot.TailReport prepared = runtime.prepareArchive(ArchiveDurability.fromEnv(),
                BuildInfo.of(AppClusteredService.class), line -> { }, Set.of())) {
            assertWeeks(runtime.archiveContext());
        }
    }

    private static void assertWeeks(final Archive.Context archive) {
        final long term = SystemUtil.parseSize("term-length",
                ChannelUri.parse(archive.localControlChannel()).get("term-length"));
        final long pings = term / 2 / PING_FRAME_BYTES;
        final long days = TimeUnit.NANOSECONDS.toDays(archive.sessionLivenessCheckIntervalNs() * pings);
        assertTrue("an idle archive client is cut off after " + days + " day(s)", days >= 60);
    }
}

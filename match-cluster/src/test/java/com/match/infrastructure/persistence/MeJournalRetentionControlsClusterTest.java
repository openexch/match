// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.persistence.MeClusterHarness.Member;
import com.openexchange.cluster.journal.JournalRetention;
import org.junit.After;
import org.junit.Test;

import static com.match.infrastructure.persistence.MeRetentionStory.GENESIS;
import static com.match.infrastructure.persistence.MeRetentionStory.JOURNAL;
import static com.match.infrastructure.persistence.MeRetentionStory.SEG;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The holds of {@link MeJournalRetentionHoldsClusterTest} can fail through the engine: each row here switches one
 * rule of the kit's retention off on a real three-member engine whose journal is more than three segments long, and
 * the members then cut what the rule held, so the assertion "nothing was purged" fails by name. (The behaviour-1
 * rows are gone with behaviour 1: a member journals nothing before its genesis, so no journal exists without one.)
 */
public class MeJournalRetentionControlsClusterTest {

    @After
    public void seamsOff() {
        JournalRetention.Seams.reset();
    }

    private interface Setup {
        void files(MeRetentionStory s, long head);
    }

    /** A purge is irreversible, so every control has its own cluster. */
    private static void control(final int port, final String name, final Runnable seam, final String named,
                                final Setup setup) throws Exception {
        try (MeRetentionStory s = new MeRetentionStory(port, name, false, "journal.retention.settlement", "readers",
                "journal.retention.poll.ms", "1000").boot()) {
            s.orders(1_500);
            final long head = s.head();
            s.await(() -> s.live().stream().allMatch(m -> s.recorded(m) == head && s.active(m).end() > 3L * SEG),
                    60_000, s::describe);
            setup.files(s, head);
            // with the rule on, the same files hold: two passes, nothing moves
            s.pumpMs(2_500);
            for (final Member m : s.h.members) {
                assertEquals(name + ": member " + m.id + " holds with the rule on", 0, s.active(m).start());
            }
            seam.run();
            MeJournalRetentionClusterTest.nc(name, named, () -> {
                final long until = System.currentTimeMillis() + 15_000;
                while (System.currentTimeMillis() < until) {
                    for (final Member m : s.h.members) {
                        if (s.active(m).start() > 0) {
                            throw new AssertionError(named + ": member " + m.id + " start " + s.active(m).start()
                                    + " " + s.describe());
                        }
                    }
                    s.pumpMs(200);
                }
            });
        }
    }

    @Test(timeout = 300_000)
    public void withNoReadersAsNoConstraintAMemberCutsWithNobodyRegistered() throws Exception {
        control(28_100, "mjr-nc-noreaders", () -> JournalRetention.Seams.noReadersIsNoConstraint = true,
                "purged with no registered reader", (s, head) -> { });
    }

    @Test(timeout = 300_000)
    public void withoutTheIdentityCheckAFileOfAnotherGenesisCutsTheJournal() throws Exception {
        control(28_500, "mjr-nc-foreign", () -> JournalRetention.Seams.foreignCheckOff = true,
                "purged on a reader file of another genesis", (s, head) -> {
                    for (final Member m : s.h.members) {
                        assertEquals(0, s.tool(m, "set", "--engine", "match", "--cluster-id", "0", "--genesis-id",
                                String.valueOf(GENESIS + 1), "--journal", JOURNAL, "--reader", "ct-bridge",
                                "--applied-journal-seq", String.valueOf(head), "--source", "stale-console"));
                    }
                });
    }

    @Test(timeout = 300_000)
    public void withoutTheTailBoundACursorInTheWrongUnitCutsTheJournal() throws Exception {
        control(28_900, "mjr-nc-ahead", () -> JournalRetention.Seams.aheadCheckOff = true,
                "purged on a cursor above the member's tail", (s, head) -> s.setAll("ct-bridge", head + 1_000_000));
    }

    @Test(timeout = 300_000)
    public void withTheMaximumInsteadOfTheMinimumADeadReaderIsCutPast() throws Exception {
        control(29_300, "mjr-nc-dead", () -> JournalRetention.Seams.minIsMax = true,
                "purged a record above reader oe-marketdata's cursor", (s, head) -> {
                    // The reader that holds the journal is registered first. A reader with no file is not
                    // protected, and a member's pass may fall between two registrations: with ct-bridge alone
                    // at the head, that pass is right to purge up to the head.
                    s.setAll("oe-marketdata", 0);
                    s.setAll("ct-bridge", head);
                });
    }
}

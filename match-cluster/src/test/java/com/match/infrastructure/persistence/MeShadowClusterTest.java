// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.persistence.MeClusterHarness.Member;
import com.openexchange.cluster.log.FrameKind;
import com.openexchange.cluster.member.SnapshotModeCounters;
import com.openexchange.cluster.member.SnapshotModeCounters.C;
import com.openexchange.cluster.member.SnapshotModeSettings.Key;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Three matching engine members in shadow mode: a snapshot is a stub on every member, both followers write their image
 * beside it, and a restarted member comes back from an image with the state it had. That two members have one state is
 * asked of the images: a restarted follower's next image must equal the other follower's, byte for byte, or the pair
 * never verifies.
 */
public class MeShadowClusterTest {

    private static final long PATH_FULL = SnapshotModeCounters.PATH_FULL;
    private static final long PATH_EQUAL = 2;
    private static final long PATH_SKIP = 3;
    private static final long PATH_TAIL = 4;

    /** The log is freed on all three members behind the pair, and each member, the leader too, restarts from an image. */
    @Test(timeout = 600_000)
    public void theLogIsFreedAndEveryMemberRestartsFromAnImage() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27000, "shadow-restart").start()) {
            r.orders(600);
            r.awaitVerified(r.snapshot());
            r.orders(600);
            r.awaitVerified(r.snapshot());
            r.orders(600);
            final long third = r.snapshot();
            r.awaitVerified(third);
            for (final Member m : r.live()) {
                assertEquals("member " + m.id + " wrote stubs", 3, MeShadowRig.count(m, C.SNAPSHOT_STUB_TOTAL));
                assertEquals("member " + m.id + " wrote no full image", 0, MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL));
            }
            r.await(() -> r.live().stream().allMatch(m -> m.logStart() > 0), "a freed log on every member");
            for (final Member m : r.live()) {
                assertTrue("member " + m.id + " keeps the log from the newest pair on", m.logStart() <= third);
            }

            final Member leader = r.h.awaitLeaderQuietly();
            for (final Member f : r.followers(leader)) {
                r.restart(f);
                r.awaitJoined(f);
                assertEquals("member " + f.id + " came back from the image at its snapshot", PATH_EQUAL,
                        MeShadowRig.count(f, C.RESTORE_PATH));
                r.orders(100);
                r.awaitVerified(r.snapshot());
                assertEquals("after a stub its first snapshot is one", 1, MeShadowRig.count(f, C.SNAPSHOT_STUB_TOTAL));
                assertEquals(0, MeShadowRig.count(f, C.SNAPSHOT_FULL_TOTAL));
            }
            r.restart(leader);
            r.awaitJoined(leader);
            assertNotEquals("the former leader came back from an image too", PATH_FULL,
                    MeShadowRig.count(leader, C.RESTORE_PATH));
            assertTrue(MeShadowRig.count(leader, C.RESTORE_PATH) > 0);
            r.orders(100);
            r.awaitVerified(r.snapshot());
            assertEquals("no journal differs", 0, r.h.unionMismatches.get());
        }
    }

    /** A stop between the images and the snapshot's entry: the image is newer than the snapshot the member starts from. */
    @Test(timeout = 600_000)
    public void anImageAheadOfTheSnapshotSkipsTheEntriesItHolds() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27100, "shadow-skip")) {
            r.h.journalArchives = true;
            r.start();
            r.orders(200);
            final long first = r.snapshot();
            r.awaitVerified(first);
            r.orders(200);
            r.awaitVerified(r.snapshot());
            final Member f = r.followers(r.h.awaitLeaderQuietly()).get(0);
            f.service.shadow().close();
            f.service.shadow().awaitClosed(10_000);
            // an image at the snapshot it starts from would be taken before a newer one
            assertEquals("both images at " + first, 2, r.deleteImages(f, first));
            f.close();
            MeShadowRig.forgetNewestSnapshot(f);
            f.start();
            r.restarted(f);
            r.awaitJoined(f);
            assertEquals(PATH_SKIP, MeShadowRig.count(f, C.RESTORE_PATH));
            assertEquals("the window closed", 1, MeShadowRig.count(f, C.SKIP_WINDOW_CLOSED_TOTAL));
            // the command ids would absorb a second pass over the 200 orders: the images alone would not show it
            assertTrue("the orders the image holds did not reach the engine again: " + f.service.shadow().counters()
                    .dropped(FrameKind.SESSION_MESSAGE), f.service.shadow().counters()
                    .dropped(FrameKind.SESSION_MESSAGE) >= 200);
            r.orders(100);
            r.awaitVerified(r.snapshot());
        }
    }

    /**
     * As above, but the journal lacks one record between the snapshot and the image: its publication was lost with it and
     * the next recording starts behind it. The image is not taken, the log is applied again, and that writes the record.
     */
    @Test(timeout = 600_000)
    public void anImageAheadOfAJournalWithAGapIsNotTaken() throws Exception {
        try (MeShadowRig r = new MeShadowRig(28200, "shadow-skip-gap")) {
            r.h.journalArchives = true;
            r.start();
            r.orders(200);
            final long first = r.snapshot();
            r.awaitVerified(first);
            r.orders(200);
            r.awaitVerified(r.snapshot());
            final Member f = r.followers(r.h.awaitLeaderQuietly()).get(0);
            f.service.shadow().close();
            f.service.shadow().awaitClosed(10_000);
            assertEquals("both images at " + first, 2, r.deleteImages(f, first));
            final long head = f.engine().meIdentity().nextJournalSeq() - 1;
            MeShadowRig.loseJournalRecord(f, head - 100);
            assertEquals("the journal ends before the gap", head - 101, MeShadowRig.journalWithoutGapTo(f));
            f.close();
            MeShadowRig.forgetNewestSnapshot(f);
            f.start();
            r.restarted(f);
            r.awaitJoined(f);
            assertEquals("the skip was refused", 1, MeShadowRig.count(f, C.SKIP_UNSAFE_TOTAL));
            assertNotEquals(PATH_SKIP, MeShadowRig.count(f, C.RESTORE_PATH));
            r.orders(100);
            r.awaitVerified(r.snapshot());
            assertEquals("every record is in the journal", f.engine().meIdentity().nextJournalSeq() - 1,
                    MeShadowRig.journalWithoutGapTo(f));
        }
    }

    /**
     * Full snapshots. A member's log lost its end, its journal holds the records of the lost entries, and its next writer
     * records nothing. No snapshot of that run can stand above the journal, because a snapshot waits for the archive: the
     * start after it replays the log and writes the records again.
     */
    @Test(timeout = 600_000)
    public void withFullSnapshotsNoStateGetsAheadOfAJournalThatRecordsNothing() throws Exception {
        try (MeShadowRig r = new MeShadowRig(28500, "full-journal-lost-end")) {
            r.extra.put(Key.SNAPSHOT_MODE, "off");
            r.h.journalArchives = true;
            r.start();
            r.orders(200);
            final long first = r.snapshot();
            r.orders(50);
            final Member f = r.followers(r.h.awaitLeaderQuietly()).get(0);
            final long end = MeShadowRig.logEnd(f);
            r.orders(50);
            final long lost = f.engine().meIdentity().nextJournalSeq() - 1;
            r.await(() -> MeShadowRig.journalWithoutGapTo(f) == lost, "the journal of the entries that are lost next");
            f.close();
            MeShadowRig.cutLog(f, end);
            com.match.infrastructure.journal.JournalDrainGate.install(() -> false);
            try {
                f.start();
            } finally {
                com.match.infrastructure.journal.JournalDrainGate.install(null);
            }
            r.restarted(f);
            r.awaitJoined(f);
            r.orders(50);
            final Member leader = r.h.awaitLeaderQuietly();
            r.h.snapshot(leader, r.client);
            assertTrue("the others have the snapshot", leader.newestSnapshot() > first);
            final long until = System.nanoTime() + 40_000_000_000L; // the wait at a snapshot ends the member after 30 s
            r.await(() -> {
                assertEquals("no snapshot over records that are not there", first, f.newestSnapshot());
                return System.nanoTime() - until > 0;
            }, "the end of the snapshot's wait");
            f.close();
            f.start();
            r.restarted(f);
            r.awaitJoined(f);
            r.orders(50);
            // orders() does not wait for a member that restarted
            final Member ahead = r.h.awaitLeaderQuietly();
            r.await(() -> f.engine().meIdentity().nextJournalSeq() == ahead.engine().meIdentity().nextJournalSeq(),
                    "every order on the member that restarted");
            final long head = f.engine().meIdentity().nextJournalSeq() - 1;
            assertTrue("past the lost ones: " + lost + " < " + head, lost < head);
            r.await(() -> MeShadowRig.journalWithoutGapTo(f) == head, "every record in the journal, up to " + head);
        }
    }

    /**
     * No image at the snapshot: the older one, and the log up to the snapshot. In that piece of the log one session
     * closes that the image holds open, and another opens, trades and closes.
     */
    @Test(timeout = 600_000)
    public void anOlderImageReplaysTheLogUpToTheSnapshot() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27200, "shadow-tail")) {
            r.start();
            try (AeronCluster inTheImage = r.h.connect()) {
                r.ordersOf(inTheImage, 10);
                r.orders(200);
                r.awaitVerified(r.snapshot());
                r.ordersOf(inTheImage, 10);
            }
            try (AeronCluster notInAnyImage = r.h.connect()) {
                r.ordersOf(notInAnyImage, 10);
            }
            r.orders(200);
            final long second = r.snapshot();
            r.awaitVerified(second);
            final Member leader = r.h.awaitLeaderQuietly();
            final Member f = r.followers(leader).get(0);
            final Member g = r.followers(leader).get(1);
            // g goes first, so that nobody can give f the image again
            g.close();
            f.service.shadow().close();
            f.service.shadow().awaitClosed(10_000);
            assertEquals("both images at " + second, 2, r.deleteImages(f, second));
            f.close();
            g.start();
            r.restarted(g);
            f.start();
            r.restarted(f);
            r.h.awaitLeader(null, 60_000);
            r.awaitJoined(f);
            r.awaitJoined(g);
            assertEquals(PATH_TAIL, MeShadowRig.count(f, C.RESTORE_PATH));
            assertTrue(MeShadowRig.count(f, C.TAIL_FRAMES_TOTAL) >= 200);
            r.orders(100);
            r.awaitVerified(r.snapshot());
        }
    }

    /** With one follower down nothing verifies: no log is freed, then full images bound it, and stubs come back after. */
    @Test(timeout = 600_000)
    public void aMissingFollowerTurnsStubsIntoFullSnapshotsUntilItReturns() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27300, "shadow-one-down").start()) {
            r.orders(200);
            r.awaitVerified(r.snapshot());
            final Member leader = r.h.awaitLeaderQuietly();
            final Member down = r.followers(leader).get(0);
            down.close();
            int snapshots = 0;
            while (r.live().stream().anyMatch(m -> MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL) == 0)) {
                assertTrue("full snapshots right after the third without a pair: " + r.state(), ++snapshots <= 4);
                r.orders(50);
                r.snapshot();
            }
            assertTrue("not at the first one", snapshots >= 3);
            assertTrue("an operator sees it", leader.metrics().contains("\nsnapshot_full_fallback 1\n"));
            down.start();
            r.restarted(down);
            r.awaitJoined(down);
            for (int i = 0; r.live().stream().anyMatch(m -> m.service.shadow().fallback().full()); i++) {
                assertTrue("stubs come back: " + r.state(), i < 8);
                r.orders(50);
                r.awaitVerified(r.snapshot());
            }
            final long stubs = MeShadowRig.count(leader, C.SNAPSHOT_STUB_TOTAL);
            r.snapshot();
            assertEquals(stubs + 1, MeShadowRig.count(leader, C.SNAPSHOT_STUB_TOTAL));
        }
    }

    /** The archives end every session that nobody reads: images, pairs and the full snapshots after them still work. */
    @Test(timeout = 600_000)
    public void imagesAndThenFullSnapshotsAfterTheArchivesEndedQuietSessions() throws Exception {
        final String ping = "aeron.archive.session.liveness.check.interval"; // the image archive sets none of its own
        System.setProperty(ping, "10ms");
        final List<AeronArchive> quiet = new ArrayList<>();
        try (MeShadowRig r = new MeShadowRig(28100, "shadow-ended-session")) {
            r.h.afterConfig = m -> SnapshotAfterEndedSessionClusterTest.endQuietSessionsSoon(m.cfg);
            r.start();
            r.orders(200);
            r.awaitVerified(r.snapshot());
            for (final Member m : r.live()) {
                quiet.add(AeronArchive.connect(m.cfg.clusteredServiceContext().archiveContext().clone()));
            }
            r.await(() -> quiet.stream().noneMatch(a -> a.controlResponsePoller().subscription().isConnected()),
                    "the end of the quiet sessions");
            r.orders(200);
            r.awaitVerified(r.snapshot());
            r.followers(r.h.awaitLeaderQuietly()).get(0).close();
            for (int i = 0; r.live().stream().anyMatch(m -> MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL) == 0); i++) {
                assertTrue("full snapshots after the third without a pair: " + r.state(), i < 4);
                r.orders(50);
                r.snapshot();
            }
            r.orders(50);
            for (final Member m : r.live()) {
                assertEquals("member " + m.id + " goes on", 0, m.failFast.get());
            }
        } finally {
            org.agrona.CloseHelper.quietCloseAll(quiet);
            System.clearProperty(ping);
        }
    }

    /** SNAPSHOT_MODE=off again: a member that finds a stub restores from its image, and the next snapshot is full. */
    @Test(timeout = 600_000)
    public void switchedOffTheMembersStartFromTheirImagesAndWriteFullSnapshots() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27400, "shadow-off").start()) {
            r.orders(300);
            r.awaitVerified(r.snapshot());
            r.extra.putAll(Map.of(Key.SNAPSHOT_MODE, "off"));
            for (final Member m : r.h.members) {
                r.restart(m);
                r.awaitJoined(m);
                assertTrue("member " + m.id + " came back from an image: " + r.state(),
                        MeShadowRig.count(m, C.RESTORE_PATH) > PATH_FULL);
            }
            r.orders(100);
            final long full = r.snapshot();
            final long[][] seen = r.h.awaitSnapshotSeries(r.client, full - 1, 30_000);
            for (final Member m : r.h.members) {
                assertEquals("member " + m.id + " wrote a full image", 1, MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL));
                assertNotEquals("its hash is known", -1L, seen[m.id][1]);
                assertEquals("one state on every member", seen[0][1], seen[m.id][1]);
            }
            r.restart(r.h.members[0]);
            r.awaitJoined(r.h.members[0]);
            assertEquals(PATH_FULL, MeShadowRig.count(r.h.members[0], C.RESTORE_PATH));
        }
    }

    /**
     * SNAPSHOT_MODE=shadow on members whose newest snapshot is a full one: the first snapshots are full too, with the
     * images beside them, and stubs come once two pairs in a row verified. Then a member restarts from an image.
     */
    @Test(timeout = 600_000)
    public void aStartFromAFullSnapshotWritesFullOnesUntilPairsArrive() throws Exception {
        try (MeShadowRig r = new MeShadowRig(28400, "shadow-from-full")) {
            r.extra.put(Key.SNAPSHOT_MODE, "off");
            r.start();
            r.orders(300);
            r.snapshot();
            r.extra.clear();
            for (final Member m : r.h.members) {
                r.restart(m);
                r.awaitJoined(m);
                assertEquals("member " + m.id, PATH_FULL, MeShadowRig.count(m, C.RESTORE_PATH));
                assertTrue(m.metrics().contains("\nsnapshot_full_fallback 1\n"));
            }
            for (int i = 1; i <= 2; i++) {
                r.orders(100);
                r.awaitVerified(r.snapshot());
                for (final Member m : r.live()) {
                    assertEquals("member " + m.id, i, MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL));
                    assertEquals("member " + m.id, 0, MeShadowRig.count(m, C.SNAPSHOT_STUB_TOTAL));
                }
            }
            r.orders(100);
            r.awaitVerified(r.snapshot());
            for (final Member m : r.live()) {
                assertEquals("member " + m.id + " writes stubs", 1, MeShadowRig.count(m, C.SNAPSHOT_STUB_TOTAL));
                assertTrue(m.metrics().contains("\nsnapshot_full_fallback 0\n"));
                assertTrue("a normal start is no alarm", m.metrics().contains("\nsnapshot_full_fallback_total 0\n"));
                assertTrue("full snapshots are wired", m.metrics().contains("\nshadow_producer_fallback_missing 0\n"));
            }
            final Member f = r.followers(r.h.awaitLeaderQuietly()).get(0);
            r.restart(f);
            r.awaitJoined(f);
            assertEquals(PATH_EQUAL, MeShadowRig.count(f, C.RESTORE_PATH));
        }
    }

    /** Two followers whose states differ, on stubs: neither goes over to full snapshots, which would free the log. */
    @Test(timeout = 600_000)
    public void twoDifferentImagesOfOnePositionStartNoFullSnapshots() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27500, "shadow-conflict").start()) {
            r.orders(600);
            r.awaitVerified(r.snapshot());
            r.orders(600);
            final long good = r.snapshot();
            r.awaitVerified(good);
            final Member leader = r.h.awaitLeaderQuietly();
            final Member wrong = r.followers(leader).get(0);
            wrong.engine().advanceLogTime(Long.MAX_VALUE / 2); // a state no log gives
            r.orders(600);
            r.snapshot();
            // the followers see it once each has fetched the other's image: before that it is only a missing pair
            for (final Member m : r.followers(leader)) {
                r.await(() -> m.service.shadow().shadowCounters()
                        .get(com.openexchange.cluster.shadow.ShadowCounters.Counter.CATALOG_CONFLICT_TOTAL) > 0, "the conflict on member " + m.id);
                r.awaitPass(m); // the choice of the next snapshot's kind reads what the last pass knew
            }
            for (int i = 0; i < 5; i++) {
                r.orders(600);
                r.snapshot();
            }
            for (final Member m : r.followers(leader)) {
                assertEquals("the newest pair stays the good one", good, MeShadowRig.anchor(m));
                assertTrue("member " + m.id + " keeps the log from it on: " + m.logStart(), m.logStart() <= good);
                assertEquals("no full image moves past it", 0, MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL));
            }
        }
    }

    /** The same on a member that writes full snapshots already: they go on, and free no log from the conflict on. */
    @Test(timeout = 600_000)
    public void twoDifferentImagesOfOnePositionHoldTheLogBehindFullSnapshots() throws Exception {
        try (MeShadowRig r = new MeShadowRig(28300, "shadow-conflict-full").start()) {
            r.orders(600);
            r.awaitVerified(r.snapshot());
            final Member leader = r.h.awaitLeaderQuietly();
            final Member wrong = r.followers(leader).get(0);
            final Member full = r.followers(leader).get(1);
            wrong.close();
            for (int i = 0; MeShadowRig.count(full, C.SNAPSHOT_FULL_TOTAL) < 2; i++) {
                assertTrue("full snapshots after the third without a pair: " + r.state(), i < 6);
                r.orders(600);
                r.snapshot();
            }
            final long before = full.logStart();
            r.orders(600);
            final long freeing = r.snapshot();
            r.await(() -> full.logStart() > before && full.logStart() <= freeing, "the log a full snapshot frees");

            wrong.start();
            r.restarted(wrong);
            r.awaitJoined(wrong);
            wrong.engine().advanceLogTime(Long.MAX_VALUE / 2); // a state no log gives
            r.orders(600);
            r.snapshot();
            r.await(() -> full.service.shadow().shadowCounters().get(com.openexchange.cluster.shadow.ShadowCounters
                    .Counter.CATALOG_CONFLICT_TOTAL) > 0, "the conflict on member " + full.id);
            r.awaitPass(full);
            final long held = full.logStart();
            final long written = MeShadowRig.count(full, C.SNAPSHOT_FULL_TOTAL);
            for (int i = 1; i <= 4; i++) {
                r.orders(600);
                r.snapshot();
                r.awaitPass(full);
                assertEquals("it goes on with full snapshots", written + i,
                        MeShadowRig.count(full, C.SNAPSHOT_FULL_TOTAL));
                assertEquals("and keeps the log from the conflict on", held, full.logStart());
            }
        }
    }

    /** A follower without any image at its snapshot fetches the other follower's while it starts. */
    @Test(timeout = 600_000)
    public void aFollowerWithoutItsImageFetchesTheOtherFollowersAtTheStart() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27600, "shadow-pull").start()) {
            r.orders(200);
            final long first = r.snapshot();
            r.awaitVerified(first);
            r.orders(200);
            final long second = r.snapshot();
            r.awaitVerified(second);
            final Member f = r.followers(r.h.awaitLeaderQuietly()).get(0);
            f.service.shadow().close();
            f.service.shadow().awaitClosed(10_000);
            // with an older image of its own it would replay the log from there and ask nobody
            assertEquals("both images at " + first, 2, r.deleteImages(f, first));
            assertEquals("both images at " + second, 2, r.deleteImages(f, second));
            r.restart(f);
            r.awaitJoined(f);
            assertEquals("it fetched the image at its snapshot", PATH_EQUAL, MeShadowRig.count(f, C.RESTORE_PATH));
            r.orders(100);
            r.awaitVerified(r.snapshot());
        }
    }

    /** A leader dies and stays away for several snapshots, twice over: each comes back from an image it never wrote. */
    @Test(timeout = 600_000)
    public void aDeadLeaderReturnsAfterManySnapshotsAndTwoElections() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27700, "shadow-old-leader").start()) {
            for (int i = 0; i < 3; i++) {
                r.orders(200);
                r.awaitVerified(r.snapshot());
            }
            for (int round = 0; round < 2; round++) {
                final Member old = r.h.awaitLeaderQuietly();
                old.close();
                r.h.awaitLeader(null, 60_000);
                for (int i = 0; i < 5; i++) {
                    r.orders(200);
                    r.snapshot();
                }
                old.start();
                r.restarted(old);
                r.awaitJoined(old);
                assertTrue("member " + old.id + " came back from an image: " + r.state(),
                        MeShadowRig.count(old, C.RESTORE_PATH) > PATH_FULL);
                // five snapshots with one member away were full ones: go on until all write stubs again
                for (int i = 0; i < 2 || r.live().stream().anyMatch(m -> m.service.shadow().fallback().full()); i++) {
                    assertTrue("stubs come back: " + r.state(), i < 10);
                    r.orders(100);
                    r.awaitVerified(r.snapshot());
                }
                r.orders(100);
                r.awaitVerified(r.snapshot()); // a stub, the newest snapshot of the next one to go
            }
            assertEquals("no journal differs", 0, r.h.unionMismatches.get());
        }
    }

    /** An operator's "snapshot now" twice in a row, then five times: stubs, then full images at worst, and one state. */
    @Test(timeout = 600_000)
    public void snapshotsRightAfterEachOtherEndInASoundState() throws Exception {
        try (MeShadowRig r = new MeShadowRig(28000, "shadow-in-a-row")) {
            r.h.journalArchives = true;
            r.start();
            r.orders(600);
            r.awaitVerified(r.snapshot());
            for (final int inARow : new int[] {2, 5}) {
                r.orders(600);
                for (int i = 0; i < inARow; i++) {
                    r.h.snapshot(r.h.awaitLeaderQuietly(), r.client);
                }
                if (inARow == 2) {
                    for (final Member m : r.live()) {
                        assertEquals("two change nothing", 0, MeShadowRig.count(m, C.SNAPSHOT_FULL_TOTAL));
                    }
                }
                r.orders(100);
                for (final Member m : r.h.members) { // from what those snapshots left, no newer one between
                    r.restart(m);
                    r.awaitJoined(m);
                    assertTrue(r.state(), MeShadowRig.count(m, C.RESTORE_PATH) > 0);
                }
                r.orders(100);
                for (int i = 0; i < 2 || r.live().stream().anyMatch(m -> m.service.shadow().fallback().full()); i++) {
                    assertTrue("stubs and pairs at the normal pace: " + r.state(), i < 10);
                    r.orders(100);
                    r.awaitVerified(r.snapshot());
                }
            }
            assertEquals("no journal differs", 0, r.h.unionMismatches.get());
        }
    }

    /** An image is not an off-box copy: under RETENTION_OFFBOX=required the pair alone frees nothing. */
    @Test(timeout = 600_000)
    public void theOffBoxPositionStillHoldsTheLogBehindAPair() throws Exception {
        try (MeShadowRig r = new MeShadowRig(27800, "shadow-offbox")) {
            r.h.beforeLaunch = (m, service) ->
                    service.offBoxModeOverride = com.openexchange.cluster.OffBoxWatermark.Mode.REQUIRED;
            r.start();
            long newest = 0;
            for (int i = 0; i < 3; i++) {
                r.orders(600);
                newest = r.snapshot();
                r.awaitVerified(newest);
            }
            final long until = System.nanoTime() + 5_000_000_000L; // the pruner looks again every second
            r.await(() -> System.nanoTime() > until, "five more looks of the pruner");
            for (final Member m : r.live()) {
                assertEquals("member " + m.id + " waits for its off-box copy", 0, m.logStart());
            }
            for (final Member m : r.live()) {
                MeOffBoxRetentionClusterTest.tool(0, "set", "--cluster-dir", MeShadowRig.clusterDir(m).getAbsolutePath(),
                        "--engine", "match", "--cluster-id", "0", "--genesis-id", Long.toString(MeShadowRig.GENESIS),
                        "--log-position-bytes", Long.toString(newest), "--source", "test-archiver");
            }
            r.await(() -> r.live().stream().allMatch(m -> m.logStart() > 0), "a log freed behind the copy and the pair");
            for (final Member m : r.live()) {
                assertTrue(m.logStart() <= newest);
            }
        }
    }
}

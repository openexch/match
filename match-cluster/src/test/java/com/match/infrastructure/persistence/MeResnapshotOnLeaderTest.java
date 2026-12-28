// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.domain.enums.OrderSide;
import com.match.infrastructure.marketdata.PublisherRig;
import io.aeron.cluster.service.Cluster;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Who sends market data across a leader change: the member that leads, under the term it leads, starting with full
 * books. The role reaches the service before the event of its term, so there is a moment in which a member has a role
 * and no term; it sends nothing then. The publishers read the service's own answer ({@link EpochHelloNode}).
 */
public class MeResnapshotOnLeaderTest {

    /** A follower restored from the image, with books on both markets and publishers that already ran once. */
    private static EpochHelloNode followerWithBooks(final byte[] image, final long sessionId) {
        final EpochHelloNode n = new EpochHelloNode(sessionId).restoreByCodec(image);
        n.attach(Cluster.Role.FOLLOWER, 5);
        n.open();
        n.rig.flushAll();
        n.create(1, 10_000, 9101, OrderSide.BID, 59_500);
        n.create(2, 10_128, 9102, OrderSide.BID, 60_000);
        n.rig.flushAll();
        return n;
    }

    @Test
    public void aPromotedMemberStartsWithEveryFullBook() {
        final EpochHelloNode n = followerWithBooks(EpochHelloNode.image(), 77);
        assertEquals("a follower offers nothing", 0, n.reader.offers);
        n.promote(6);
        n.rig.flushAll();
        for (int m : EpochHelloNode.MARKETS) {
            final List<PublisherRig.BookFrame> frames = n.received(m);
            assertEquals("market " + m + ": " + frames, 1, frames.size());
            final PublisherRig.BookFrame snap = frames.get(0);
            assertTrue(snap.isSnapshot());
            assertEquals("the market's book version", n.bookVersion(m), snap.bookVersion);
            assertEquals("the term it leads", 6, snap.term);
            assertEquals("the recorded epoch", com.match.application.engine.BehaviourTwoHarness.G, snap.meEpoch);
        }
        assertEquals("market 1: the image's bid and the new one", 2, n.received(1).get(0).bids);
    }

    @Test
    public void marketDataTouchesNothingReplicated() {
        final byte[] image = EpochHelloNode.image();
        final EpochHelloNode leader = followerWithBooks(image, 81);
        final EpochHelloNode a = followerWithBooks(image, 82);
        final EpochHelloNode b = followerWithBooks(image, 83);
        leader.promote(6);
        a.follow(6);
        b.follow(6);
        final byte[] before = leader.snapshot();
        assertArrayEquals(before, a.snapshot());
        assertArrayEquals(before, b.snapshot());

        for (int i = 0; i < 3; i++) {
            for (EpochHelloNode n : List.of(leader, a, b)) {
                n.rig.flushAll();
            }
        }
        assertFalse("the leader sent its books", leader.received(1).isEmpty());
        assertEquals("a follower offers nothing", 0, a.reader.offers + b.reader.offers);
        assertArrayEquals(before, leader.snapshot());
        assertArrayEquals(before, a.snapshot());
        assertArrayEquals(before, b.snapshot());
    }

    /** The role is there and its term is not: a frame now would carry the term of the former leader. */
    @Test
    public void nothingIsSentBetweenTheRoleAndItsTerm() {
        final EpochHelloNode n = followerWithBooks(EpochHelloNode.image(), 91);
        n.cluster.role = Cluster.Role.LEADER;
        n.s.onRoleChange(Cluster.Role.LEADER);
        n.rig.flushAll();
        assertEquals("no frame before the term is known", 0, n.reader.offers);

        n.s.onNewLeadershipTermEvent(6, n.cluster.nextPosition(), n.cluster.time, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
        n.rig.flushAll();
        n.create(1, 10_384, 9104, OrderSide.BID, 59_700);
        n.rig.flushAll();
        n.create(1, 10_512, 9105, OrderSide.BID, 59_800);
        n.rig.flushAll();
        final List<PublisherRig.BookFrame> frames = n.received(1);
        assertEquals("a snapshot and two deltas: " + frames, 3, frames.size());
        assertTrue(frames.get(0).isSnapshot());
        EpochHelloNode.assertChainedAfterFirstSnapshot("market 1", frames);
        assertTrue(frames.stream().allMatch(f -> f.term == 6));
        assertEquals("the last frame carries the last command's version", n.bookVersion(1), frames.get(2).bookVersion);
    }

    /** The term's event names another member as its leader: this one leads no term, whatever its role says. */
    @Test
    public void aTermOfAnotherLeaderIsNeverSentUnder() {
        final EpochHelloNode n = followerWithBooks(EpochHelloNode.image(), 92);
        n.cluster.role = Cluster.Role.LEADER;
        n.s.onRoleChange(Cluster.Role.LEADER);
        n.s.onNewLeadershipTermEvent(6, n.cluster.nextPosition(), n.cluster.time, 0, 2, 7, TimeUnit.MICROSECONDS, 0);
        n.rig.flushAll();
        assertEquals(0, n.reader.offers);
    }

    @Test
    public void aDeposedLeaderStopsAndALaterLeadershipStartsOver() {
        final EpochHelloNode n = followerWithBooks(EpochHelloNode.image(), 93);
        n.promote(6);
        n.rig.flushAll();
        n.cluster.role = Cluster.Role.FOLLOWER;
        n.s.onRoleChange(Cluster.Role.FOLLOWER);
        final int sent = n.reader.offers;
        n.create(1, 10_256, 9103, OrderSide.BID, 59_600);
        n.rig.flushAll();
        assertEquals("a deposed leader offers nothing", sent, n.reader.offers);

        n.follow(7);
        n.rig.flushAll();
        n.promote(8);
        n.rig.flushAll();
        final List<PublisherRig.BookFrame> frames = n.received(1);
        assertEquals(frames.toString(), 2, frames.size());
        assertTrue("the new leadership starts with a full book", frames.get(1).isSnapshot());
        assertEquals(8, frames.get(1).term);
        assertEquals(n.bookVersion(1), frames.get(1).bookVersion);
    }
}

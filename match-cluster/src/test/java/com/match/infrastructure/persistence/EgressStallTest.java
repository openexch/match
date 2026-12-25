// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.DirectBufferVector;
import io.aeron.Publication;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.BufferClaim;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * A client that keeps its session open but does not read its egress costs the leader a fixed number of offers per
 * flush, however many frames are queued, and the leader asks the cluster to close it once it accepted nothing for the
 * session timeout. The other sessions receive every frame. A shorter stall, a follower and a pause of the leader
 * itself close nothing.
 */
public class EgressStallTest {

    private static final int FRAMES = 2_000;

    /** A session whose offers answer {@code result} (above 0: accepted). */
    private static final class ScriptedSession implements ClientSession {
        final long id;
        final byte[] principal;
        long result = 1;
        boolean closeTaken = true; // whether the consensus module takes a close request
        int offers;
        int accepted;
        int closeRequests;
        boolean closing;

        ScriptedSession(final long id, final ClusterSessionClass c) {
            this.id = id;
            this.principal = TestAuth.principal(c);
        }

        public long id() { return id; }
        public int responseStreamId() { return 0; }
        public String responseChannel() { return "aeron:ipc"; }
        public byte[] encodedPrincipal() { return principal; }

        public void close() {
            closeRequests++;
            closing = closeTaken;
        }

        public boolean isClosing() { return closing; }

        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            offers++;
            accepted += result > 0 ? 1 : 0;
            return result;
        }

        public long offer(final DirectBufferVector[] vectors) { throw new UnsupportedOperationException(); }

        public long tryClaim(final int length, final BufferClaim claim) { throw new UnsupportedOperationException(); }
    }

    private final MeStubCluster cluster = new MeStubCluster();
    private AppClusteredService service;
    private final ScriptedSession reader = new ScriptedSession(1, ClusterSessionClass.GATEWAY);
    private final ScriptedSession silent = new ScriptedSession(2, ClusterSessionClass.FORWARDER);

    @Before
    public void setUp() {
        service = MeStubCluster.attach(new AppClusteredService(), cluster);
        service.onNewLeadershipTermEvent(5, cluster.nextPosition(), cluster.time, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
        for (final ScriptedSession s : new ScriptedSession[] {reader, silent}) {
            cluster.sessions.add(s);
            service.onSessionOpen(s, cluster.time);
        }
    }

    private void enqueue(final int frames) {
        final UnsafeBuffer frame = new UnsafeBuffer(new byte[64]);
        for (int i = 0; i < frames; i++) {
            service.egressBroadcaster().broadcast(frame, 0, 64);
        }
    }

    /** One fire of the flush timer with one frame queued. */
    private void fire() {
        enqueue(1);
        service.onTimerEvent(service.currentFlushTimerId(), cluster.time);
    }

    private void fire(final int times) {
        for (int i = 0; i < times; i++) {
            fire();
        }
    }

    @Test
    public void aSessionThatRefusesEveryOfferCostsAFixedNumberOfOffersPerFlush() {
        silent.result = Publication.BACK_PRESSURED;
        enqueue(FRAMES);
        service.egressBroadcaster().flush();
        assertEquals("the reading session receives every frame", FRAMES, reader.accepted);
        assertTrue("offers to the refusing session in its first flush: " + silent.offers,
                silent.offers <= EgressStalls.REFUSALS_PER_FLUSH);

        silent.offers = 0;
        enqueue(FRAMES);
        service.egressBroadcaster().flush();
        assertEquals(2 * FRAMES, reader.accepted);
        assertEquals("one offer per flush while the stall lasts", 1, silent.offers);
    }

    @Test
    public void bothDrainsOfAFlushShareTheOffersOfASession() {
        silent.result = Publication.BACK_PRESSURED;
        fire();
        silent.offers = 0;
        final UnsafeBuffer frame = new UnsafeBuffer(new byte[64]);
        for (int i = 0; i < 100; i++) {
            service.egressBroadcaster().broadcastReliable(frame, 0, 64);
        }
        enqueue(100);
        service.egressBroadcaster().flush();
        assertEquals("settlement and market data together", 1, silent.offers);
    }

    @Test
    public void aSessionThatReadsAgainReceivesEveryFrameFromThen() {
        silent.result = Publication.BACK_PRESSURED;
        fire(EgressStalls.CLOSE_AFTER_FIRES - 1);
        silent.result = 1;
        silent.accepted = 0;
        enqueue(FRAMES);
        service.egressBroadcaster().flush();
        assertEquals(FRAMES, silent.accepted);

        // the count starts again: a second stall of the same length closes nothing
        silent.result = Publication.BACK_PRESSURED;
        fire(EgressStalls.CLOSE_AFTER_FIRES - 1);
        assertEquals("a stall shorter than the bound closes nothing", 0, silent.closeRequests);
    }

    @Test
    public void aSessionThatAcceptsNothingForTheSessionTimeoutIsClosedOnce() {
        assertEquals("the bound is the session timeout, at 250 ms per fire", 40, EgressStalls.CLOSE_AFTER_FIRES);
        silent.result = Publication.BACK_PRESSURED;
        fire(EgressStalls.CLOSE_AFTER_FIRES - 1);
        assertEquals(0, silent.closeRequests);
        fire();
        assertEquals(1, silent.closeRequests);
        assertEquals(0, reader.closeRequests);

        // until its SessionClose comes back through the log it is offered nothing and not asked again
        silent.offers = 0;
        fire(3);
        assertEquals(0, silent.offers);
        assertEquals(1, silent.closeRequests);
        assertEquals("the reading session received every frame", EgressStalls.CLOSE_AFTER_FIRES + 3, reader.accepted
                - (int) service.epochHelloSentCount());
    }

    @Test
    public void aCloseTheConsensusModuleDidNotTakeIsAskedAgain() {
        silent.result = Publication.BACK_PRESSURED;
        silent.closeTaken = false;
        fire(EgressStalls.CLOSE_AFTER_FIRES + 1);
        assertEquals(2, silent.closeRequests);
        silent.closeTaken = true;
        fire(5);
        assertEquals(3, silent.closeRequests);
    }

    @Test
    public void aSessionThatIsNotConnectedIsClosedAfterTheSameBound() {
        silent.result = Publication.NOT_CONNECTED;
        fire(EgressStalls.CLOSE_AFTER_FIRES);
        assertEquals(1, silent.closeRequests);
    }

    @Test
    public void onlyTheLeaderAsks_andANewLeaderCountsFromZero() {
        silent.result = Publication.BACK_PRESSURED;
        fire(EgressStalls.CLOSE_AFTER_FIRES - 1);
        cluster.role = Cluster.Role.FOLLOWER;
        service.onRoleChange(Cluster.Role.FOLLOWER);
        fire(2 * EgressStalls.CLOSE_AFTER_FIRES);
        assertEquals("a follower closes nothing", 0, silent.closeRequests);

        cluster.role = Cluster.Role.LEADER;
        service.onRoleChange(Cluster.Role.LEADER);
        fire(EgressStalls.CLOSE_AFTER_FIRES - 1);
        assertEquals(0, silent.closeRequests);
        fire();
        assertEquals(1, silent.closeRequests);
    }
}

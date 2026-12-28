// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.domain.FixedPoint;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import com.match.application.engine.Engine;
import com.match.infrastructure.marketdata.PublisherRig;
import io.aeron.cluster.service.Cluster;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static org.junit.Assert.*;

/**
 * After the onStart restore step every configured market's top of book is republished past the dirty gate,
 * labelled with the book version and book time the image recorded (the snapshot's time trailer), so a restored
 * node publishes a quiet market as a node that never restarted does. Before, a restored ARRAY node published an
 * empty top for every market without a command since the restore, so a quiet market's resnapshot sent nothing.
 */
public class MeRestoreRepublishTest {

    /** The stub cluster's log position at onStart: the snapshot position P. */
    private static final long P = 4_096;
    /** The image's market 1: its one command at log position 192 and entry time 1001 (BehaviourTwoLog.positioned). */
    private static final long V1 = 192, T1 = 1_001;

    private static EpochHelloNode restoredLeader(final byte[] image, final long sessionId) {
        final EpochHelloNode n = new EpochHelloNode(sessionId);
        assertEquals(P, n.cluster.logPosition);
        n.restoreByOnStartStep(image);
        n.attach(Cluster.Role.LEADER, 5);
        return n;
    }

    @Test
    public void restoredQuietMarketPublishesTheImagesBookClock() {
        final EpochHelloNode n = restoredLeader(EpochHelloNode.image(), 71);
        n.rig.flushAll();
        final PublisherRig.BookFrame snap = n.received(1).stream().filter(PublisherRig.BookFrame::isSnapshot)
                .findFirst().orElse(null);
        if (snap == null) {
            fail("expected a BookSnapshot for market 1 after the restore, got none");
        }
        assertEquals("the restored bid", 1, snap.bids);
        assertEquals("bookVersion: the image's (its last command's position), not P", V1, snap.bookVersion);
        assertEquals("clusterTimeUs: the image's (its last command's time)", T1, snap.clusterTimeUs);
        // market 2 was never touched: an empty book of version 0, exactly as on a node that never restarted
        assertEquals(0, n.bookVersion(2));
        assertEquals("market 2: its one full book", 1, n.received(2).size());
        assertTrue(n.received(2).get(0).isSnapshot());
        assertEquals(0, n.received(2).get(0).bookVersion);
        assertEquals(0, n.received(2).get(0).bids + n.received(2).get(0).asks);
    }

    @Test
    public void restoreRepublishIsEgressOnly() {
        final byte[] image = EpochHelloNode.image();
        final EpochHelloNode republished = restoredLeader(image, 72);
        final EpochHelloNode plain = new EpochHelloNode(73).restoreByCodec(image); // the codec only: no republish
        republished.open();
        for (int i = 0; i < 2; i++) {
            republished.rig.flushAll();
        }
        assertFalse("the republished node delivered its book", republished.received(1).isEmpty());
        assertArrayEquals(image, plain.snapshot());
        // the whole image, log time included: the republished node applied a term event and a session open,
        // both at the stub cluster's time, so its log time is max(the image's, that time), its term is that event
        // and nothing else moved
        final long logTime = Math.max(LaunchModeServices.logTimeOf(image), republished.cluster.time);
        assertTrue("the entries moved the log time", logTime > LaunchModeServices.logTimeOf(image));
        assertArrayEquals(LaunchModeServices.withTerm(LaunchModeServices.withLogTime(image, logTime),
                republished.cluster.logPosition, 0), republished.snapshot());
    }

    @Test
    public void restoredNodeConvergesAtTheNextCommand() {
        final List<byte[]> frames = new ArrayList<>();
        frames.add(engineConfigWith(1, 2, G, 15, 50_000, false, 4096, 100, 0, EpochHelloNode.MARKETS));
        frames.add(durableCreate(1, 100, 9001, 0, 59_000, 1));
        final List<Entry> log = positioned(frames);
        final long q = 8_192;
        try (Replica replayed = new Replica()) {
            replayed.apply(log, 0, log.size());
            final byte[] image = replayed.snapshot();
            final EpochHelloNode restored = restoredLeader(image, 74);
            assertEquals("restored: the image's version before its first command", V1, restored.bookVersion(1));
            assertEquals("replayed: labelled with its last command's position", V1,
                    replayed.h.engine.getEngine(1).getBookVersion());
            assertEquals("and the same book time", replayed.h.engine.getEngine(1).getBookTime(),
                    restored.svc.engine().getEngine(1).getBookTime());

            // the restored node opened a term: the replica applies the same event
            assertTrue(replayed.h.engine.onLeadershipTerm(restored.cluster.logPosition,
                    com.openexchange.cluster.MemberCompat.fromAppVersion(0)));
            // the same next command at log position q and cluster time on both nodes, through the clamp
            restored.create(1, q, 9201, OrderSide.BID, 59_100);
            replayed.h.engine.setCurrentLogPosition(q);
            final CreateOrderCommand cmd = new CreateOrderCommand();
            cmd.setUserId(500 + 9201);
            cmd.setOmsOrderId(9201);
            cmd.setPrice(FixedPoint.fromDouble(59_100));
            cmd.setQuantity(FixedPoint.fromDouble(1.0));
            cmd.setTotalPrice(0L);
            cmd.setOrderSide(OrderSide.BID);
            cmd.setOrderType(OrderType.LIMIT);
            com.match.application.engine.TestEngines.accept(replayed.h.engine, 1, Engine.CMD_CREATE, cmd,
                    replayed.h.engine.advanceLogTime(restored.cluster.time));

            assertEquals("converged at the next command", replayed.h.engine.getEngine(1).getBookVersion(),
                    restored.bookVersion(1));
            assertEquals(q, restored.bookVersion(1));
            // the restored node's term and session entries carried the command's time, so the log times agree too:
            // the whole image is equal
            assertArrayEquals("same replicated state, log time and book clocks included", replayed.snapshot(),
                    restored.snapshot());
        }
    }
}

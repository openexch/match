// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.application.engine.NextBuild;
import com.match.application.engine.TestEngines;
import com.match.domain.FixedPoint;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.match.application.engine.BehaviourTwoHarness.*;
import static org.junit.Assert.assertEquals;

/** Every market egress frame carries the order wire of the recorded behaviour, on a build that has two behaviours. */
public class MarketPublisherWireVersionTest {

    /** BookSnapshot, BookDelta, LastTrade. */
    private static final Set<Integer> EVERY_TEMPLATE = Set.of(
            com.match.infrastructure.generated.BookSnapshotDecoder.TEMPLATE_ID,
            com.match.infrastructure.generated.BookDeltaDecoder.TEMPLATE_ID,
            com.match.infrastructure.generated.LastTradeDecoder.TEMPLATE_ID);

    @Test
    public void everyFrameFollowsTheRecordedBehaviour() throws Exception {
        final Engine engine = NextBuild.inTermOf(NextBuild.engine(), 32L, NextBuild.LEVEL);
        try (BehaviourTwoHarness h = new BehaviourTwoHarness(engine)) {
            assertEquals(Decision.FRESH, h.apply(fresh2(), 64L));
            final RecordingAudience.RecordingReader out = new RecordingAudience.RecordingReader();
            final MarketPublisher pub = new MarketPublisher(MARKET, engine.getEngine(MARKET), engine.versions(),
                    new RecordingAudience(out));

            egress(engine, pub, 128L, 1);
            assertEquals("behaviour 2 on the next build", 15, only(out, EVERY_TEMPLATE));

            assertEquals(Decision.SWITCH, h.apply(config(2, 3, G, 16, 50_000), 1_024L));
            out.frames.clear();
            egress(engine, pub, 1_152L, 11);
            // the book is a delta now: its snapshot went out before
            final Set<Integer> later = new TreeSet<>(EVERY_TEMPLATE);
            later.remove(com.match.infrastructure.generated.BookSnapshotDecoder.TEMPLATE_ID);
            assertEquals("behaviour 3", 16, only(out, later));
        }
    }

    private static void egress(final Engine engine, final MarketPublisher pub, final long position, final long id)
            throws Exception {
        rest(engine, position, id, 60_000);
        PublisherRig.flush(pub);
        rest(engine, position + 128, id + 1, 60_010);
        PublisherRig.flush(pub);
        pub.view().traded((int) (100 + id), FixedPoint.fromDouble(60_000.0), 2_000L);
        rest(engine, position + 256, id + 2, 60_020); // the publisher sees a trade by the change of its book
        PublisherRig.flush(pub);
    }

    private static void rest(final Engine engine, final long position, final long id, final double price) {
        engine.setCurrentLogPosition(position);
        final CreateOrderCommand cmd = new CreateOrderCommand();
        cmd.setUserId(500 + id);
        cmd.setOmsOrderId(id);
        cmd.setPrice(FixedPoint.fromDouble(price));
        cmd.setQuantity(FixedPoint.fromDouble(1.0));
        cmd.setTotalPrice(0L);
        cmd.setOrderSide(OrderSide.BID);
        cmd.setOrderType(OrderType.LIMIT);
        TestEngines.accept(engine, MARKET, Engine.CMD_CREATE, cmd, engine.advanceLogTime(1_000L + position));
    }

    /** The one version every frame of {@code templates} (and no other) carried. */
    private static int only(final RecordingAudience.RecordingReader reader, final Set<Integer> templates) {
        final TreeMap<Integer, Set<Integer>> seen = new TreeMap<>();
        for (final byte[] frame : reader.frames) {
            final MessageHeaderDecoder header = new MessageHeaderDecoder().wrap(new UnsafeBuffer(frame), 0);
            seen.computeIfAbsent(header.templateId(), k -> new TreeSet<>()).add(header.version());
        }
        assertEquals("templates seen", new TreeSet<>(templates), new TreeSet<>(seen.keySet()));
        final Set<Integer> versions = new TreeSet<>();
        seen.values().forEach(versions::addAll);
        assertEquals("one version on " + seen, 1, versions.size());
        return versions.iterator().next();
    }
}

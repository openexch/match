// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.websocket;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.application.engine.NextBuild;
import com.match.application.engine.TestEngines;
import com.match.application.publisher.MarketDataBroadcaster;
import com.match.application.publisher.OrderStatusType;
import com.match.application.publisher.PublishEvent;
import com.match.domain.FixedPoint;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.match.application.engine.BehaviourTwoHarness.*;
import static org.junit.Assert.assertEquals;

/** Every market egress frame carries the order wire of the recorded behaviour, on a build that has two behaviours. */
public class MarketPublisherWireVersionTest {

    /** TradesBatch, BookSnapshot, BookDelta, OrderStatusBatch, TradeExecutionBatch. */
    private static final Set<Integer> EVERY_TEMPLATE = Set.of(
            com.match.infrastructure.generated.TradesBatchDecoder.TEMPLATE_ID,
            com.match.infrastructure.generated.BookSnapshotDecoder.TEMPLATE_ID,
            com.match.infrastructure.generated.BookDeltaDecoder.TEMPLATE_ID,
            com.match.infrastructure.generated.OrderStatusBatchDecoder.TEMPLATE_ID,
            com.match.infrastructure.generated.TradeExecutionBatchDecoder.TEMPLATE_ID);

    @Test
    public void everyFrameFollowsTheRecordedBehaviour() throws Exception {
        final Engine engine = NextBuild.inTermOf(NextBuild.engine(), 32L, NextBuild.LEVEL);
        try (BehaviourTwoHarness h = new BehaviourTwoHarness(engine)) {
            assertEquals(Decision.FRESH, h.apply(fresh2(), 64L));
            final MarketPublisher pub = new MarketPublisher(MARKET, "BTC-USD", null, engine.versions());
            final Versions out = new Versions();
            pub.setMatchingEngine(engine.getEngine(MARKET));
            pub.setBroadcaster(out);

            egress(engine, pub, 128L, 1);
            assertEquals("behaviour 2 on the next build", 14, out.only(EVERY_TEMPLATE));

            assertEquals(Decision.SWITCH, h.apply(config(2, 3, G, 15, 50_000), 1_024L));
            out.seen.clear();
            egress(engine, pub, 1_152L, 11);
            // the book is a delta now: its snapshot went out before
            final Set<Integer> later = new TreeSet<>(EVERY_TEMPLATE);
            later.remove(com.match.infrastructure.generated.BookSnapshotDecoder.TEMPLATE_ID);
            assertEquals("behaviour 3", 15, out.only(later));
        }
    }

    private static void egress(final Engine engine, final MarketPublisher pub, final long position, final long id)
            throws Exception {
        rest(engine, position, id, 60_000);
        pub.flushBuffers();
        rest(engine, position + 128, id + 1, 60_010);
        pub.flushBuffers();
        final PublishEvent trade = new PublishEvent();
        trade.setTradeExecution(MARKET, 2_000L, (int) (100 + id), 700, 7, 800, 8, FixedPoint.fromDouble(60_000.0),
                FixedPoint.fromDouble(1.0), true, 0, 0, 0L);
        pub.onEvent(trade, 0, false);
        final PublishEvent status = new PublishEvent();
        status.setOrderStatusUpdate(MARKET, 2_000L, 500 + id, 200L, OrderStatusType.NEW, FixedPoint.fromDouble(1.0), 0L,
                FixedPoint.fromDouble(60_000.0), true, 0L, 0, 0L);
        pub.onEvent(status, 1, false);
        pub.flushBuffers();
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

    private static final class Versions implements MarketDataBroadcaster {
        final TreeMap<Integer, Set<Integer>> seen = new TreeMap<>();

        /** The one version every frame of {@code templates} (and no other) carried. */
        int only(final Set<Integer> templates) {
            assertEquals("templates seen", new TreeSet<>(templates), new TreeSet<>(seen.keySet()));
            final Set<Integer> versions = new TreeSet<>();
            seen.values().forEach(versions::addAll);
            assertEquals("one version on " + seen, 1, versions.size());
            return versions.iterator().next();
        }

        private void take(final DirectBuffer buffer, final int offset) {
            final MessageHeaderDecoder header = new MessageHeaderDecoder().wrap(new UnsafeBuffer(buffer, offset, 8), 0);
            seen.computeIfAbsent(header.templateId(), k -> new TreeSet<>()).add(header.version());
        }

        @Override
        public boolean hasSubscribers() {
            return true;
        }

        @Override
        public void broadcast(final DirectBuffer buffer, final int offset, final int length) {
            take(buffer, offset);
        }

        @Override
        public void broadcastReliable(final DirectBuffer buffer, final int offset, final int length) {
            take(buffer, offset);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.publisher.MatchEventPublisher;
import com.match.application.publisher.MatchEventSink;
import com.match.domain.commands.DurableOutcomeView;

import java.util.ArrayList;
import java.util.List;

/**
 * Test scope: the trades and order statuses an engine hands to its sink, taken on the calling thread, in front of the
 * real publisher, which still journals them. No order status leaves a member, so this seam is where one is seen.
 */
final class EngineEventTap implements MatchEventSink {

    /** One trade ({@code status} -1) or one order status. */
    record Event(int marketId, long orderId, long userId, long omsOrderId, int status, int rejectReason, long price,
                 long quantity, long tradeId) {
        boolean isTrade() {
            return status < 0;
        }
    }

    final List<Event> events = new ArrayList<>();
    private final MatchEventPublisher publisher;

    EngineEventTap(final MatchEventPublisher publisher) {
        this.publisher = publisher;
    }

    List<Event> trades() {
        return events.stream().filter(Event::isTrade).toList();
    }

    List<Event> statuses() {
        return events.stream().filter(e -> !e.isTrade()).toList();
    }

    @Override
    public boolean publishTradeExecution(final int marketId, final long timestamp, final long tradeId,
                                         final long journalSeq, final long takerOrderId, final long takerUserId,
                                         final long makerOrderId, final long makerUserId, final long price,
                                         final long quantity, final boolean takerIsBuy, final long takerOmsOrderId,
                                         final long makerOmsOrderId, final long egressSeq) {
        events.add(new Event(marketId, takerOrderId, takerUserId, takerOmsOrderId, -1, 0, price, quantity, tradeId));
        return publisher.publishTradeExecution(marketId, timestamp, tradeId, journalSeq, takerOrderId, takerUserId,
                makerOrderId, makerUserId, price, quantity, takerIsBuy, takerOmsOrderId, makerOmsOrderId, egressSeq);
    }

    @Override
    public boolean publishOrderStatusUpdate(final int marketId, final long timestamp, final long orderId,
                                            final long userId, final int orderStatus, final long remainingQty,
                                            final long filledQty, final long orderPrice, final boolean orderIsBuy,
                                            final long omsOrderId, final int rejectReason, final long egressSeq) {
        return publishOrderStatusUpdate(marketId, timestamp, orderId, userId, orderStatus, remainingQty, filledQty,
                orderPrice, orderIsBuy, omsOrderId, rejectReason, egressSeq, false, 0L);
    }

    @Override
    public boolean publishOrderStatusUpdate(final int marketId, final long timestamp, final long orderId,
                                            final long userId, final int orderStatus, final long remainingQty,
                                            final long filledQty, final long orderPrice, final boolean orderIsBuy,
                                            final long omsOrderId, final int rejectReason, final long egressSeq,
                                            final boolean journalTerminal, final long journalSeq) {
        events.add(new Event(marketId, orderId, userId, omsOrderId, orderStatus, rejectReason, orderPrice, remainingQty, 0));
        return publisher.publishOrderStatusUpdate(marketId, timestamp, orderId, userId, orderStatus, remainingQty,
                filledQty, orderPrice, orderIsBuy, omsOrderId, rejectReason, egressSeq, journalTerminal, journalSeq);
    }

    @Override
    public void publishCommandOutcome(final long egressSeq, final long journalSeq, final DurableOutcomeView outcome,
                                      final int ledgerSizeAfter, final int ledgerCapacity) {
        publisher.publishCommandOutcome(egressSeq, journalSeq, outcome, ledgerSizeAfter, ledgerCapacity);
    }
}

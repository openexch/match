// SPDX-License-Identifier: Apache-2.0
package com.match.application.publisher;

import com.match.infrastructure.Logger;
import org.agrona.collections.Int2ObjectHashMap;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes the engine's decisions on the service thread: writes them to the settlement journal, on every member, and
 * remembers the newest trade of each market for the market data. It hands nothing to another thread but the journal's
 * ring, and allocates nothing per call.
 */
public class MatchEventPublisher implements MatchEventSink {

    private static final Logger logger = Logger.getLogger(MatchEventPublisher.class);

    // Service thread only.
    private final Int2ObjectHashMap<MarketView> views = new Int2ObjectHashMap<>();

    // No trade-id counter here. The engine allocates tradeId and journalSeq before any
    // sink call; this publisher only carries them.

    // Terminal order statuses (FILLED/CANCELLED/REJECTED) the engine decided. Service thread.
    private long terminalStatusCount;

    // Settlement journal (money-loss surface): every trade and every terminal status is
    // appended HERE, on the deterministic service thread, on every replica regardless of leadership. null = journaling disabled (dark); the volatile
    // read is the only overhead on the hot path in that case.
    private volatile com.match.infrastructure.journal.SettlementJournal settlementJournal;

    /**
     * Arm the settlement journal. Called once at node bootstrap (before the cluster starts
     * processing) when SETTLEMENT_JOURNAL_ENABLED; never called on the hot path.
     */
    // Durable command outcomes this node could not journal because journaling is off here.
    // The command itself was applied like on every other replica; only this node's output is dark.
    private final AtomicLong darkCommandOutcomeCount = new AtomicLong();

    /** Record 3; the journal copies the view's fields into the frame. */
    @Override public void publishCommandOutcome(long position, long journalSeq,
                                                com.match.domain.commands.DurableOutcomeView outcome,
                                                int ledgerSizeAfter, int ledgerCapacity) {
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        if (journal == null) {
            if (darkCommandOutcomeCount.getAndIncrement() == 0) {
                logger.error("DURABLE COMMAND OUTCOME NOT JOURNALED: settlement journal is off on this node"
                        + " (logged once)");
            }
            return;
        }
        journal.appendCommandOutcome(journalSeq, position, outcome, ledgerSizeAfter, ledgerCapacity);
    }

    // Record 4 release frames this node could not journal because journaling is off here.
    // The release itself applied like on every other replica.
    private final AtomicLong darkCommandReleaseCount = new AtomicLong();

    @Override public void publishCommandRelease(long egressSeq, long journalSeq, long releaseSeq, int ledgerSize,
                                                int ledgerCapacity, int tombstoneRanges, int count,
                                                long[] commandIdHigh, long[] idLowFloor, int[] scope,
                                                int[] result, int[] removed) {
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        if (journal == null) {
            if (darkCommandReleaseCount.getAndIncrement() == 0) {
                logger.error("COMMAND RELEASE NOT JOURNALED: settlement journal is off on this node"
                        + " (logged once)");
            }
            return;
        }
        journal.appendCommandRelease(journalSeq, egressSeq, releaseSeq, ledgerSize, ledgerCapacity,
                tombstoneRanges, count, commandIdHigh, idLowFloor, scope, result, removed);
    }

    public long getDarkCommandReleaseCount() { return darkCommandReleaseCount.get(); }

    public long getDarkCommandOutcomeCount() { return darkCommandOutcomeCount.get(); }

    // EngineConfig record 5 decisions this node could not journal because journaling is
    // off here. The decision itself applied like on every other replica.
    private final AtomicLong darkEngineConfigCount = new AtomicLong();

    @Override public void publishEngineConfig(long egressSeq, long journalSeq,
                                              com.match.application.engine.EngineConfigState recorded,
                                              int decision) {
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        if (journal == null) {
            if (darkEngineConfigCount.getAndIncrement() == 0) {
                logger.error("ENGINE CONFIG DECISION NOT JOURNALED: settlement journal is off on this node"
                        + " (logged once)");
            }
            return;
        }
        journal.appendEngineConfig(journalSeq, egressSeq, recorded.configVersion, recorded.behaviorVersion,
                recorded.commandLedgerCapacity, (int) recorded.maxWireVersion, decision);
    }

    public long getDarkEngineConfigCount() { return darkEngineConfigCount.get(); }

    // Added markets (record 6) this node could not journal because journaling is off here.
    private final AtomicLong darkMarketAddedCount = new AtomicLong();

    /** Journal-only side output of an accepted AddMarket (ME journal record 6). */
    public void publishMarketAdded(long egressSeq, long journalSeq, long configVersion,
                                   com.match.application.engine.EngineConfigState.MarketDef market) {
        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        if (journal == null) {
            if (darkMarketAddedCount.getAndIncrement() == 0) {
                logger.error("ADDED MARKET NOT JOURNALED: settlement journal is off on this node"
                        + " (logged once)");
            }
            return;
        }
        journal.appendMarketAdded(journalSeq, egressSeq, configVersion, market.marketId, market.symbol,
                market.minPrice, market.maxPrice, market.tickSize);
    }

    public long getDarkMarketAddedCount() { return darkMarketAddedCount.get(); }

    public void setSettlementJournal(final com.match.infrastructure.journal.SettlementJournal journal) {
        this.settlementJournal = journal;
    }

    /**
     * The market data of one more market. Service thread (or the bootstrap before it runs).
     *
     * @throws IllegalStateException when the market already has a view
     */
    public void add(final MarketView view) {
        if (views.putIfAbsent(view.marketId(), view) != null) {
            throw new IllegalStateException("market " + view.marketId() + " already has a publisher");
        }
    }

    /**
     * Journal a trade, then remember it as the newest one of its market.
     *
     * @return false if the market has no market data; the trade is in the journal all the same
     */
    @Override
    public boolean publishTradeExecution(
            int marketId,
            long timestamp,
            long tradeId,
            long journalSeq,
            long takerOrderId,
            long takerUserId,
            long makerOrderId,
            long makerUserId,
            long price,
            long quantity,
            boolean takerIsBuy,
            long takerOmsOrderId,
            long makerOmsOrderId,
            long egressSeq) {

        final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
        if (journal != null) {
            journal.appendTrade(journalSeq, egressSeq, tradeId, marketId, takerOrderId, takerUserId,
                    makerOrderId, makerUserId, price, quantity, takerIsBuy, timestamp,
                    takerOmsOrderId, makerOmsOrderId);
        }

        final MarketView view = views.get(marketId);
        if (view == null) {
            return false;
        }
        view.traded(tradeId, price, timestamp);
        return true;
    }

    /**
     * Publish order status update to egress only (never journals).
     * ZERO allocations.
     *
     * @return true if published, false if market not found
     */
    @Override
    public boolean publishOrderStatusUpdate(
            int marketId,
            long timestamp,
            long orderId,
            long userId,
            int orderStatus,
            long remainingQty,
            long filledQty,
            long orderPrice,
            boolean orderIsBuy,
            long omsOrderId,
            int rejectReason,
            long egressSeq) {
        return publishOrderStatusUpdate(marketId, timestamp, orderId, userId, orderStatus,
            remainingQty, filledQty, orderPrice, orderIsBuy, omsOrderId, rejectReason, egressSeq,
            false, 0L);
    }

    /**
     * The engine decides which terminals are journaled. {@code journalTerminal} is false
     * for a pre-cancel amend rejection and the old-leg CANCELLED of an accepted cancel-replace
     * (neither closes the OMS order, the core money key); the wire status itself is unchanged:
     * the OMS's replace leg-routing depends on it. The journal append comes FIRST, before the
     * view lookup, so a market without market data loses nothing else.
     *
     * @param journalTerminal true iff the engine journals this status (only ever with
     *                        {@code orderStatus >= FILLED}; anything else is a programming error)
     * @param journalSeq      the engine-allocated journalSeq of record 2
     */
    @Override
    public boolean publishOrderStatusUpdate(
            int marketId,
            long timestamp,
            long orderId,
            long userId,
            int orderStatus,
            long remainingQty,
            long filledQty,
            long orderPrice,
            boolean orderIsBuy,
            long omsOrderId,
            int rejectReason,
            long egressSeq,
            boolean journalTerminal,
            long journalSeq) {

        if (journalTerminal && orderStatus < OrderStatusType.FILLED) {
            throw new IllegalArgumentException("journalTerminal on a non-terminal status " + orderStatus
                    + " (orderId=" + orderId + "): the engine journals FILLED/CANCELLED/REJECTED only");
        }
        if (orderStatus >= OrderStatusType.FILLED) {
            terminalStatusCount++;
        }
        if (journalTerminal) {
            final com.match.infrastructure.journal.SettlementJournal journal = settlementJournal;
            if (journal != null) {
                journal.appendTerminal(journalSeq, egressSeq, orderId, userId, marketId, orderStatus, timestamp,
                        omsOrderId, rejectReason);
            }
        }

        return views.containsKey(marketId);
    }

    public long terminalStatusCount() {
        return terminalStatusCount;
    }
}

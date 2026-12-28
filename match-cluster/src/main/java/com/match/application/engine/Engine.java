// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.index.SteadyLongMap;
import com.match.application.orderbook.ArrayMatchingEngine;
import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.OrderRejectReason;
import com.match.application.orderbook.QuoteFloor;
import com.match.application.publisher.MatchEventSink;
import com.match.application.publisher.OrderStatusType;
import com.match.domain.FixedPoint;
import com.match.domain.commands.CancelOrderCommand;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.commands.UpdateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import com.match.infrastructure.Logger;
import org.agrona.collections.Int2ObjectHashMap;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Ultra-low latency matching engine.
 * One {@link ArrayMatchingEngine} per market, ZERO allocations in the hot path.
 *
 * Target: Sub-microsecond stable latency.
 */
public class Engine {
    private static final Logger logger = Logger.getLogger(Engine.class);

    // Matching engines per market, built from the recorded config (buildBook).
    private final Int2ObjectHashMap<MatchingEngine> engines;

    // Atomic order ID generator
    private final AtomicLong orderIdGenerator = new AtomicLong(1);

    // The trade-id generator, engine-owned REPLICATED state
    // (snapshot payload offset 8). One getAndIncrement per match in publishTradeExecutions, before
    // any sink call and outside every sink guard, so a journal-dark or sink-less member
    // allocates exactly what a production member does. AtomicLong like orderIdGenerator: the
    // /metrics scraper reads it (match_trades_total).
    private final AtomicLong tradeIdGenerator = new AtomicLong(1);

    // Equal-intent duplicates of a recorded outcome suppressed by the ledger. Not
    // replicated (never snapshotted); single writer (service thread), volatile for the scraper.
    private volatile long suppressedDuplicateCount;

    // Aeron log position of the session message currently being processed
    // (set by the clustered service before demux; single-threaded).
    private long currentLogPosition;

    /** Called by the clustered service with Header.position() before dispatching each message. */
    public void setCurrentLogPosition(long position) {
        this.currentLogPosition = position;
    }

    /** Log position of the command being processed (egressSeq source; EngineConfig reject emission). */
    public long getCurrentLogPosition() {
        return currentLogPosition;
    }

    // The monotone log time: max over the timestamps of every log entry applied so far (0 before the first).
    // Replicated state: deterministic from the log, written into the snapshot and restored from it, so a restored
    // member clamps exactly as a member that replayed the whole log.
    private long logTime;

    /**
     * Apply one log entry's cluster timestamp: {@code logTime = max(logTime, timestamp)}; returns the new log time,
     * the only time the entry's processing may use (engine calls, the ME journal, egress entries). A new leader
     * whose clock is behind the last stamped time, or a backward clock step on a leader, cannot make it decrease.
     */
    public long advanceLogTime(long timestamp) {
        if (timestamp > logTime) {
            logTime = timestamp;
        }
        return logTime;
    }

    /** The monotone log time (the last value {@link #advanceLogTime} returned; 0 before any entry). */
    public long logTime() {
        return logTime;
    }

    /** Snapshot restore only: the log time the image recorded. */
    public void restoreLogTime(long logTime) {
        this.logTime = logTime;
    }

    // The member level of the current term's leader, from the app version its term event carries in the log, and the
    // log position of that event; -1 before the first one. Replicated state like the log time: written into the
    // snapshot, because a member restored in mid-term never sees that term's event again.
    private int termLevel = -1;
    private long termPosition = -1L;

    /**
     * Apply the leadership term event at {@code position}: {@code leader} is the member version its leader runs. An
     * event at or below the last applied one is a repeat (a reader that starts at an image can be handed an event the
     * image already holds) and changes nothing.
     *
     * @return false for a repeat
     */
    public boolean onLeadershipTerm(final long position, final com.openexchange.cluster.MemberCompat leader) {
        if (position <= termPosition) {
            return false;
        }
        termPosition = position;
        termLevel = leader.level();
        return true;
    }

    /** The member level of the current term's leader; -1 before the first term event. */
    public int termLevel() {
        return termLevel;
    }

    /** The log position of the last applied term event; -1 before the first one. */
    public long termPosition() {
        return termPosition;
    }

    /** Snapshot restore only: the term the image recorded. */
    public void restoreTerm(final long termPosition, final int termLevel) {
        this.termPosition = termPosition;
        this.termLevel = termLevel;
    }

    // Event sink (optional - set via setEventPublisher). Interface, not the concrete
    // MatchEventPublisher, so matching output can be captured synchronously in tests.
    private MatchEventSink eventPublisher;

    // Maps cluster orderId → omsOrderId for maker order correlation in trade executions
    // When a maker order is on the book, we need to look up its omsOrderId when it matches.
    // Owned by LegIndex together with the omsOrderId -> resting leg count;
    // every put and remove below goes through it, and so does the snapshot restore.
    private final LegIndex legIndex = new LegIndex();

    // The durable command ledger. null until the genesis (a FRESH EngineConfig) installs it with
    // the recorded capacity C, or a snapshot restore installs it from the marker-4 block. Non-null
    // exactly when a config is recorded and the identity is bound.
    private DurableCommandLedgerV2 ledgerV2;
    // The durable command being applied (captureCommandStatus / publishReplaceCancelStatus). Every order
    // operation runs inside applyDurable, so these always describe the command in flight.
    private long applyingOldOrderId;
    private long outcomeOrder, expectedNewOrder;
    private int outcomeStatus, outcomeReason;
    private boolean outcomeOldCancelled;
    // The durable apply context: the command's timeInForce and expectedOldRemaining, armed by
    // applyDurable from the intent and reset in its finally.
    private int applyTif;
    private long applyExpectedOldRemaining;
    /** Order-schema v12 timeInForce values. */
    public static final int TIF_GTC = 0, TIF_IOC = 1, TIF_FOK = 2;
    // TIF / amend counters. Node-local, single writer (service thread), volatile for the scraper.
    private volatile long invalidTifCount;
    private volatile long invalidAmendReferenceCount;
    private volatile long invalidAmendTypeCount;
    private volatile long invalidMarketPriceCount;
    private volatile long invalidExecuteBeforeCount;
    private volatile long tooLateCount;
    private volatile long immediateWithoutLimitCount;
    private volatile long iocCount;
    private volatile long iocRemainderCount;
    private volatile long fokCount;
    private volatile long fokUnfillableCount;
    private volatile long marketBudgetExhaustedCount;
    private volatile long amendReducedCount;
    private volatile long amendNoRemainderCount;
    private volatile long amendRemainingMismatchCount;
    private volatile long restingLimitCount;
    private volatile long matchLimitCount;
    // Node-local like the counters: read by none of the decisions.
    private long limitsCountedFrom = Long.MIN_VALUE;
    private volatile long restingOrdersGauge;
    /** The books in marketId order for the scraper, which must not read {@link #engines}. Replaced whole. */
    private volatile Book[] books = {};
    private record Book(int marketId, MatchingEngine engine) { }
    // Pooled command objects of the durable apply.
    private final CreateOrderCommand durableCreate = new CreateOrderCommand();
    private final CancelOrderCommand durableCancel = new CancelOrderCommand();
    private final UpdateOrderCommand durableUpdate = new UpdateOrderCommand();
    // The single mutable outcome scratch handed to the sink as a view.
    private final OutcomeScratch outcome = new OutcomeScratch();
    // The slot of the prior outcome of the last suppressed duplicate, else -1.
    private int lastSuppressedSlot = -1;
    // The release apply's preallocated result arrays (record 4 cap 48).
    private final int[] releaseResult = new int[MAX_RELEASE_ENTRIES];
    private final int[] releaseRemoved = new int[MAX_RELEASE_ENTRIES];

    // Ledger v2 counters. Node-local (never replicated, never read by a decision); single
    // writer (service thread), volatile for the scraper.
    private volatile long releasedCount;
    private volatile long invalidKindBitsCount;
    private volatile long invalidOwnerIdCount;
    private volatile long invalidSignCount;
    private volatile long capacityCount;
    private volatile long releaseAppliedCount;
    private volatile long releaseNoopCount;
    private volatile long releaseLegLiveCount;
    private volatile long releaseNoopFrameCount;

    /** The record 4 entry cap, the size of the release scratch. */
    public static final int MAX_RELEASE_ENTRIES = 48;

    /** The durable command ledger, or null before the genesis (no config recorded). */
    public DurableCommandLedgerV2 ledgerV2() { return ledgerV2; }

    /** The omsMap owner (read accessors; mutation is the engine's and the restore's). */
    public LegIndex legIndex() { return legIndex; }

    /**
     * The durable command entry that returns the outcome as a record: {@link #acceptDurableV2} with every rule,
     * no time limit, then the outcome copied into a record (allocates; tests only, the demuxer calls
     * {@link #acceptDurableV2}).
     * Before the genesis it is refused like the demuxer's entry and returns null.
     */
    public com.match.domain.commands.DurableCommandOutcome acceptDurable(
            com.match.domain.commands.DurableOrderIntent c, long timestamp) {
        if (refusedUnconfigured()) {
            return null;
        }
        acceptDurableV2(c, 0L, timestamp);
        return lastSuppressedSlot >= 0 ? ledgerV2.outcomeAt(lastSuppressedSlot) : outcome.toRecord();
    }

    /**
     * Apply a durable CREATE / CANCEL / UPDATE through the matching path with the pooled command
     * objects, capturing the command's own status. The command's timeInForce and expectedOldRemaining
     * arm the TIF and amend rules for this apply only.
     */
    private void applyDurable(MatchingEngine engine, com.match.domain.commands.DurableIntentView c, long timestamp) {
        applyTif = c.timeInForce();
        applyExpectedOldRemaining = c.expectedOldRemaining();
        applyingOldOrderId = c.oldOrderId();
        expectedNewOrder = orderIdGenerator.get();
        outcomeOrder = 0; outcomeStatus = -1; outcomeReason = 0; outcomeOldCancelled = false;
        try {
            final OrderSide side = c.side() == 0 ? OrderSide.BID : OrderSide.ASK;
            final OrderType type = c.type() == 0 ? OrderType.LIMIT : c.type() == 1 ? OrderType.MARKET : OrderType.LIMIT_MAKER;
            if (c.kind() == CMD_CREATE) {
                final CreateOrderCommand cmd = durableCreate;
                cmd.reset();
                cmd.setUserId(c.userId()); cmd.setOmsOrderId(c.omsOrderId());
                cmd.setPrice(c.price()); cmd.setQuantity(c.quantity()); cmd.setTotalPrice(c.budget());
                cmd.setOrderSide(side); cmd.setOrderType(type);
                acceptOrder(engine, c.marketId(), CMD_CREATE, cmd, timestamp);
            } else if (c.kind() == CMD_CANCEL) {
                final CancelOrderCommand cmd = durableCancel;
                cmd.reset();
                cmd.setUserId(c.userId()); cmd.setOrderId(c.oldOrderId());
                acceptOrder(engine, c.marketId(), CMD_CANCEL, cmd, timestamp);
            } else {
                final UpdateOrderCommand cmd = durableUpdate;
                cmd.reset();
                cmd.setUserId(c.userId()); cmd.setOrderId(c.oldOrderId());
                cmd.setPrice(c.price()); cmd.setQuantity(c.quantity()); cmd.setOrderSide(side); cmd.setOrderType(type);
                acceptOrder(engine, c.marketId(), CMD_UPDATE, cmd, timestamp);
            }
            if (outcomeStatus < 0) throw new IllegalStateException("Command applied without an outcome");
        } finally {
            applyTif = TIF_GTC;
            applyExpectedOldRemaining = 0L;
        }
    }

    /**
     * An immediate order past its time limit: the answer a MARKET order without liquidity gets (an order id of its
     * own, REJECTED with nothing filled and nothing remaining, one terminal), reason TOO_LATE, for all three order
     * kinds. No book is touched: not its orders, version or time, and nothing is matched or validated against it.
     */
    private void rejectTooLate(com.match.domain.commands.DurableIntentView c, long timestamp) {
        applyingOldOrderId = 0;
        expectedNewOrder = orderIdGenerator.get();
        outcomeOrder = 0; outcomeStatus = -1; outcomeReason = 0; outcomeOldCancelled = false;
        tooLateCount = tooLateCount + 1;
        // The price of a MARKET order is its worst price, not a limit: its statuses carry price 0.
        publishOrderStatus(c.marketId(), timestamp, orderIdGenerator.getAndIncrement(), c.userId(),
                OrderStatusType.REJECTED, 0, 0, c.type() == 1 ? 0L : c.price(), c.side() == 0, c.omsOrderId(),
                OrderRejectReason.TOO_LATE);
        if (outcomeStatus < 0) throw new IllegalStateException("Command applied without an outcome");
    }

    // ==================== durable path ====================

    /**
     * The durable command entry, rows B1-B7. Allocation-free after warm-up. Returns the outcome's result code
     * (a suppressed duplicate returns the prior's). Before the genesis it changes nothing and returns
     * {@link #REFUSED_UNCONFIGURED} (the engine belt; the demuxer refuses first).
     *
     * @param executeBeforeUs the time limit of an immediate order (MARKET, IOC or FOK create), epoch microseconds,
     *                        0 = none. An argument of its own and not a field of the view, because it is not part
     *                        of the command's identity: the outcome, the ledger, the journal and the snapshot are
     *                        built from the view and so cannot carry it
     * @param timestamp       the command's log time ({@link #advanceLogTime}), epoch microseconds: the time its
     *                        journal records carry and the one the limit is compared with
     */
    public int acceptDurableV2(com.match.domain.commands.DurableIntentView c, long executeBeforeUs, long timestamp) {
        if (refusedUnconfigured()) {
            return REFUSED_UNCONFIGURED;
        }
        final DurableCommandLedgerV2 ledger = ledgerV2;
        lastSuppressedSlot = -1;
        // B1: the identity, TIF and amend rules, the worst price every MARKET create carries, the time limit.
        final int cause = com.match.domain.commands.DurableOrderIntent.behaviourTwoCause(c.idHigh(), c.idLow(),
                c.omsOrderId(), c.kind(), c.type(), c.timeInForce(), c.expectedOldRemaining(), c.price(),
                executeBeforeUs);
        if (cause != com.match.domain.commands.DurableOrderIntent.B2_OK) {
            if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_SIGN) {
                invalidSignCount = invalidSignCount + 1;
            } else if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_KIND_BITS) {
                invalidKindBitsCount = invalidKindBitsCount + 1;
            } else if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_TIF) {
                invalidTifCount = invalidTifCount + 1;
            } else if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_AMEND_REFERENCE) {
                invalidAmendReferenceCount = invalidAmendReferenceCount + 1;
            } else if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_AMEND_TYPE) {
                invalidAmendTypeCount = invalidAmendTypeCount + 1;
            } else if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_MARKET_PRICE) {
                invalidMarketPriceCount = invalidMarketPriceCount + 1;
            } else if (cause == com.match.domain.commands.DurableOrderIntent.B2_INVALID_EXECUTE_BEFORE) {
                invalidExecuteBeforeCount = invalidExecuteBeforeCount + 1;
            } else {
                invalidOwnerIdCount = invalidOwnerIdCount + 1;
            }
            return journalRejectionV2(c, timestamp, com.match.domain.commands.DurableCommandOutcome.INVALID);
        }
        final long h = c.idHigh(), l = c.idLow();
        // B2: released (tombstone or floor).
        if (ledger.covered(h, l)) {
            releasedCount = releasedCount + 1;
            return journalRejectionV2(c, timestamp, com.match.domain.commands.DurableCommandOutcome.RELEASED);
        }
        // B3: inflight hit.
        final int prior = ledger.find(h, l);
        if (prior >= 0) {
            if (ledger.sameIntent(prior, c)) {
                // No sink call, no journalSeq; the prior is durable at its own seq.
                suppressedDuplicateCount = suppressedDuplicateCount + 1;
                lastSuppressedSlot = prior;
                return ledger.result(prior);
            }
            return journalRejectionV2(c, timestamp, com.match.domain.commands.DurableCommandOutcome.CONFLICT);
        }
        // Resolve the command before capacity admission. UNKNOWN_MARKET, UNKNOWN_LEG and WRONG_OWNER
        // are cheap for a forwarder to manufacture, so they may consume at most the lower half of C.
        // Retained copies still have normal durable duplicate semantics; once the high-water mark is
        // reached, CAPACITY is unrecorded and the upper half remains available to resolved commands.
        final MatchingEngine engine = engines.get(c.marketId());
        int reject = 0;
        if (engine == null) {
            reject = com.match.domain.commands.DurableCommandOutcome.UNKNOWN_MARKET;
        } else if (c.kind() != CMD_CREATE) {
            reject = derivedOwnership(engine, c);
        }
        if ((reject != 0 && ledger.size() >= ledger.rejectionRetentionLimit())
                || ledger.size() >= ledger.capacity()) {
            capacityCount = capacityCount + 1;
            return journalRejectionV2(c, timestamp, com.match.domain.commands.DurableCommandOutcome.CAPACITY);
        }
        // B5 / B6 / B7: recorded.
        if (reject != 0) {
            outcome.set(c, currentLogPosition, timestamp, 0L, -1, 0, false, reject);
        } else {
            // The time limit comes last: a repeat was answered above with the first answer however late it is, and a
            // create refused CAPACITY is judged by the time of the attempt that gets a slot.
            if (executeBeforeUs == 0 && com.match.domain.commands.DurableOrderIntent.isImmediate(c.kind(), c.type(),
                    c.timeInForce())) {
                immediateWithoutLimitCount = immediateWithoutLimitCount + 1;
            }
            if (executeBeforeUs != 0 && timestamp > executeBeforeUs) {
                rejectTooLate(c, timestamp);
            } else {
                applyDurable(engine, c, timestamp);
            }
            restingOrdersGauge = legIndex.size();
            engine.publishFullerSide();
            outcome.set(c, currentLogPosition, timestamp, outcomeOrder, outcomeStatus, outcomeReason,
                    outcomeOldCancelled, outcomeStatus == OrderStatusType.REJECTED ? 1 : 0);
        }
        // Record 3 after the command's trades and terminals; ledgerSize after the record.
        final long seq = journalSeqFor();
        if (eventPublisher != null) {
            eventPublisher.publishCommandOutcome(currentLogPosition, seq, outcome, ledger.size() + 1,
                    ledger.capacity());
        }
        ledger.record(outcome);
        return outcome.result();
    }

    /**
     * CANCEL / UPDATE ownership derived from the book. Pass (0) when the leg
     * rests on this market with the command's userId, its omsMap value is the command's omsOrderId
     * and (UPDATE) its side is the command's side; WRONG_OWNER (5) when it rests here with any of
     * those different or rests on another market (still mapped); UNKNOWN_LEG (4) otherwise.
     */
    private int derivedOwnership(MatchingEngine engine, com.match.domain.commands.DurableIntentView c) {
        final long leg = c.oldOrderId();
        boolean onBid = true;
        long owner = engine.restingUserId(leg, true);
        if (owner == -1L) {
            owner = engine.restingUserId(leg, false);
            onBid = false;
        }
        if (owner != -1L) {
            if (owner != c.userId() || legIndex.get(leg) != c.omsOrderId()
                    || (c.kind() == CMD_UPDATE && (onBid ? 0 : 1) != c.side())) {
                return com.match.domain.commands.DurableCommandOutcome.WRONG_OWNER;
            }
            return 0;
        }
        return legIndex.get(leg) != LegIndex.MISSING
                ? com.match.domain.commands.DurableCommandOutcome.WRONG_OWNER
                : com.match.domain.commands.DurableCommandOutcome.UNKNOWN_LEG;
    }

    /** B0-B4: journal the commandRejection shape, record nothing. */
    private int journalRejectionV2(com.match.domain.commands.DurableIntentView c, long timestamp, int result) {
        outcome.set(c, currentLogPosition, timestamp, 0L, -1, 0, false, result);
        final long seq = journalSeqFor();
        if (eventPublisher != null) {
            final DurableCommandLedgerV2 ledger = ledgerV2;
            eventPublisher.publishCommandOutcome(currentLogPosition, seq, outcome, ledger.size(), ledger.capacity());
        }
        return result;
    }

    /**
     * Apply one {@code ReleaseCommandIds} frame already validated by the
     * demuxer (4.1). Entries in group order, each against the state the previous one left. A frame
     * with an APPLIED or LEG_LIVE entry journals exactly one record 4 (journalSeq consumed whether or
     * not this node journals); an all-NOOP frame (0 entries included) journals nothing and consumes
     * no journalSeq. Allocation-free. Refused (nothing changes) before the genesis.
     */
    public void applyRelease(long releaseSeq, int count, long[] commandIdHigh, long[] idLowFloor, int[] scope) {
        if (refusedUnconfigured()) {
            return;
        }
        final DurableCommandLedgerV2 ledger = ledgerV2;
        if (count < 0 || count > releaseResult.length) {
            throw new IllegalStateException("release frame with " + count + " entries reached the engine");
        }
        boolean journal = false;
        for (int i = 0; i < count; i++) {
            final long h = commandIdHigh[i];
            int result;
            int removed = 0;
            if (scope[i] == DurableCommandLedgerV2.SCOPE_UP_TO) {
                final int r = ledger.releaseUpTo(h, idLowFloor[i]);
                if (r < 0) {
                    result = DurableCommandLedgerV2.RELEASE_NOOP;
                } else {
                    result = DurableCommandLedgerV2.RELEASE_APPLIED;
                    removed = r;
                }
            } else if (ledger.tombstoned(h)) {
                result = DurableCommandLedgerV2.RELEASE_NOOP;
            } else if (legIndex.count(h) > 0) {
                result = DurableCommandLedgerV2.RELEASE_LEG_LIVE;
            } else {
                removed = ledger.releaseOrder(h);
                result = DurableCommandLedgerV2.RELEASE_APPLIED;
            }
            releaseResult[i] = result;
            releaseRemoved[i] = removed;
            if (result == DurableCommandLedgerV2.RELEASE_NOOP) {
                releaseNoopCount = releaseNoopCount + 1;
            } else {
                journal = true;
                if (result == DurableCommandLedgerV2.RELEASE_APPLIED) {
                    releaseAppliedCount = releaseAppliedCount + 1;
                } else {
                    releaseLegLiveCount = releaseLegLiveCount + 1;
                }
            }
        }
        if (!journal) {
            releaseNoopFrameCount = releaseNoopFrameCount + 1;
            return;
        }
        final long seq = journalSeqFor();
        if (eventPublisher != null) {
            eventPublisher.publishCommandRelease(currentLogPosition, seq, releaseSeq, ledger.size(),
                    ledger.capacity(), ledger.rangeCount(), count, commandIdHigh, idLowFloor, scope,
                    releaseResult, releaseRemoved);
        }
    }

    /**
     * A template-9 frame above the recorded wire ceiling whose v12
     * prefix decoded to a valid intent. Journals record 3 with {@code result 8} (INVALID) in the
     * commandRejection shape: appliedPosition = egressSeq = the entry's log position, the cluster
     * timestamp, orderId 0, status -1, reason 0, oldCancelled false, the frame's intent echoed,
     * ledgerSize unchanged. Never recorded; no capacity check, no apply, no trade or terminal (the
     * record carries the recorded capacity). Refused (nothing journaled) before the genesis.
     */
    public void journalInvalid(com.match.domain.commands.DurableIntentView c, long timestamp) {
        if (refusedUnconfigured()) {
            return;
        }
        journalRejectionV2(c, timestamp, com.match.domain.commands.DurableCommandOutcome.INVALID);
    }

    /**
     * The engine's journalSeq allocation point, called exactly when the engine decides a record will
     * be journaled, immediately before the sink call that carries it: the next dense seq from the one
     * allocator, {@link MeIdentity#allocateJournalSeq()} (which refuses an unbound identity). Never
     * guarded by the sink, the ring, the journal or leadership. Record 4 and the B0-B2 records call
     * it too.
     */
    long journalSeqFor() {
        return meIdentity.allocateJournalSeq();
    }

    /**
     * The genesis (FRESH) binds the identity and installs the empty ledger with the recorded
     * capacity C.
     */
    void bindFreshIdentity(long genesisId, long recordedBehaviorVersion, long commandLedgerCapacity) {
        meIdentity.bindFresh(genesisId, recordedBehaviorVersion);
        ledgerV2 = new DurableCommandLedgerV2(Math.toIntExact(commandLedgerCapacity));
    }

    /**
     * The snapshot restore of the identity block (already range-checked by the codec) binds the
     * identity, as FRESH did on the original members.
     */
    public void restoreIdentity(long meEpoch, long nextJournalSeq, long behaviorVersion) {
        meIdentity.restore(meEpoch, nextJournalSeq, behaviorVersion);
    }

    /** The snapshot restore installs the ledger read from the marker-4 block. */
    public void restoreLedgerV2(DurableCommandLedgerV2 restored) {
        if (!meIdentity.isBound()) {
            throw new IllegalStateException("ledger v2 restored without a bound identity");
        }
        this.ledgerV2 = restored;
        restingOrdersGauge = legIndex.size();
    }

    /** The result code a refused pre-genesis entry returns (never a wire result). */
    public static final int REFUSED_UNCONFIGURED = -1;

    // The engine belt: durable entry points reached before the genesis. The demuxer refuses them
    // first, so this stays 0. Node-local counter, single writer (service thread), volatile for the scraper.
    private volatile long unconfiguredRefusalCount;

    /** True (and counted, nothing changed) when no config is recorded yet. */
    private boolean refusedUnconfigured() {
        if (configured()) {
            return false;
        }
        unconfiguredRefusalCount = unconfiguredRefusalCount + 1;
        return true;
    }

    /** Scrapeable (match_engine_unconfigured_refusals_total): engine entries refused before the genesis. */
    public long unconfiguredRefusalCount() {
        return unconfiguredRefusalCount;
    }

    /**
     * True when this engine holds nothing a genesis could overwrite: no config, no engines, no ledger,
     * an unbound identity, both id generators at their initial value and an empty omsMap. The log time
     * may have moved (it moves before the genesis).
     */
    public boolean isVirgin() {
        return engineConfig == null && engines.isEmpty() && ledgerV2 == null && !meIdentity.isBound()
                && orderIdGenerator.get() == 1L && tradeIdGenerator.get() == 1L && legIndex.size() == 0;
    }

    private void captureCommandStatus(long order,int status,int reason) {
        if (order==expectedNewOrder || order==applyingOldOrderId) {
            outcomeOrder=order; outcomeStatus=status; outcomeReason=reason;
        }
    }

    // Ledger v2 counters (scraper).
    public long releasedCount() { return releasedCount; }
    public long invalidKindBitsCount() { return invalidKindBitsCount; }
    public long invalidOwnerIdCount() { return invalidOwnerIdCount; }
    public long invalidSignCount() { return invalidSignCount; }
    public long capacityCount() { return capacityCount; }
    public long releaseAppliedCount() { return releaseAppliedCount; }
    public long releaseNoopCount() { return releaseNoopCount; }
    public long releaseLegLiveCount() { return releaseLegLiveCount; }
    public long releaseNoopFrameCount() { return releaseNoopFrameCount; }

    // TIF / amend counters (scraper).
    public long invalidTifCount() { return invalidTifCount; }
    public long invalidAmendReferenceCount() { return invalidAmendReferenceCount; }
    public long invalidAmendTypeCount() { return invalidAmendTypeCount; }
    public long invalidMarketPriceCount() { return invalidMarketPriceCount; }
    public long invalidExecuteBeforeCount() { return invalidExecuteBeforeCount; }
    /** Immediate orders refused TOO_LATE. Node-local: it decides nothing. */
    public long tooLateCount() { return tooLateCount; }
    /** Immediate orders admitted without a time limit, each once. Node-local: it decides nothing. */
    public long immediateWithoutLimitCount() { return immediateWithoutLimitCount; }
    public long iocCount() { return iocCount; }
    public long iocRemainderCount() { return iocRemainderCount; }
    public long fokCount() { return fokCount; }
    public long fokUnfillableCount() { return fokUnfillableCount; }
    public long marketBudgetExhaustedCount() { return marketBudgetExhaustedCount; }
    public long amendReducedCount() { return amendReducedCount; }
    public long amendNoRemainderCount() { return amendNoRemainderCount; }
    public long amendRemainingMismatchCount() { return amendRemainingMismatchCount; }

    /** Creates that found no place because the engine held as many resting orders as it may. */
    public long restingLimitCount() { return restingLimitCount; }
    /** Orders and amends that ended at the match limit of one order with something left to match. */
    public long matchLimitCount() { return matchLimitCount; }
    /** Count only commands with this log time or a later one: the older ones of a replay were counted when they were new. */
    public void countLimitsFrom(final long logTime) { limitsCountedFrom = logTime; }
    /** Orders resting on all books together. */
    public long restingOrdersGauge() { return restingOrdersGauge; }

    /** Show {@code book}, empty or filled from a snapshot, to the scraper. */
    private void showBook(final int marketId, final MatchingEngine book) {
        book.publishFullerSide();
        final Book[] next = java.util.Arrays.copyOf(books, books.length + 1);
        next[books.length] = new Book(marketId, book);
        books = next;
    }

    /** Orders resting on the fullest side of any book: that side is full at the book capacity. Any thread. */
    public long fullestBookSideOrders() {
        int most = 0;
        for (final Book b : books) {
            most = Math.max(most, b.engine.fullerSideOrders());
        }
        return most;
    }

    /** The market of {@link #fullestBookSideOrders}, the lowest id of several; 0 while no order rests. Any thread. */
    public long fullestBookSideMarket() {
        int most = 0;
        int market = 0;
        for (final Book b : books) {
            final int orders = b.engine.fullerSideOrders();
            if (orders > most) {
                most = orders;
                market = b.marketId;
            }
        }
        return market;
    }

    /**
     * The engine's single mutable outcome, handed to the sink as a view (the
     * sink must not retain it). The intent half is copied from the incoming view.
     */
    static final class OutcomeScratch implements com.match.domain.commands.DurableOutcomeView {
        private long idHigh, idLow, userId, omsOrderId, oldOrderId, price, quantity, budget, expectedOldRemaining;
        private int marketId, kind, type, side, timeInForce;
        private long appliedPosition, timestamp, orderId;
        private int status, reason, result;
        private boolean oldCancelled;

        void set(com.match.domain.commands.DurableIntentView c, long appliedPosition, long timestamp, long orderId,
                 int status, int reason, boolean oldCancelled, int result) {
            this.idHigh = c.idHigh(); this.idLow = c.idLow(); this.userId = c.userId();
            this.omsOrderId = c.omsOrderId(); this.oldOrderId = c.oldOrderId(); this.price = c.price();
            this.quantity = c.quantity(); this.budget = c.budget(); this.marketId = c.marketId();
            this.kind = c.kind(); this.type = c.type(); this.side = c.side();
            this.timeInForce = c.timeInForce(); this.expectedOldRemaining = c.expectedOldRemaining();
            this.appliedPosition = appliedPosition; this.timestamp = timestamp; this.orderId = orderId;
            this.status = status; this.reason = reason; this.oldCancelled = oldCancelled; this.result = result;
        }

        com.match.domain.commands.DurableCommandOutcome toRecord() {
            return new com.match.domain.commands.DurableCommandOutcome(new com.match.domain.commands.DurableOrderIntent(
                    idHigh, idLow, userId, omsOrderId, oldOrderId, price, quantity, budget, marketId, kind, type,
                    side, timeInForce, expectedOldRemaining), appliedPosition, timestamp, orderId, status, reason,
                    oldCancelled, result);
        }

        @Override public long idHigh() { return idHigh; }
        @Override public long idLow() { return idLow; }
        @Override public long userId() { return userId; }
        @Override public long omsOrderId() { return omsOrderId; }
        @Override public long oldOrderId() { return oldOrderId; }
        @Override public long price() { return price; }
        @Override public long quantity() { return quantity; }
        @Override public long budget() { return budget; }
        @Override public int marketId() { return marketId; }
        @Override public int kind() { return kind; }
        @Override public int type() { return type; }
        @Override public int side() { return side; }
        @Override public int timeInForce() { return timeInForce; }
        @Override public long expectedOldRemaining() { return expectedOldRemaining; }
        @Override public long appliedPosition() { return appliedPosition; }
        @Override public long timestamp() { return timestamp; }
        @Override public long orderId() { return orderId; }
        @Override public int status() { return status; }
        @Override public int reason() { return reason; }
        @Override public boolean oldCancelled() { return oldCancelled; }
        @Override public int result() { return result; }
    }

    private long overflowRejectCount;

    // match#91: orders rejected at admission for a non-positive quantity (LIMIT / LIMIT_MAKER /
    // UPDATE) or a non-positive market size (MARKET buy budget / sell quantity). Plain long:
    // written on the service thread only, exported as match_invalid_qty_rejects_total.
    private long invalidQuantityRejectCount;

    // Market ID constants
    public static final int MARKET_BTC_USD = 1;
    public static final int MARKET_ETH_USD = 2;
    public static final int MARKET_SOL_USD = 3;
    public static final int MARKET_XRP_USD = 4;
    public static final int MARKET_DOGE_USD = 5;

    // Command type constants (int for zero-allocation dispatch)
    public static final int CMD_CREATE = 0;
    public static final int CMD_CANCEL = 1;
    public static final int CMD_UPDATE = 2;

    // ---- Slice C (EngineConfig): engine-creation config replicated via the cluster log ----

    // The recorded EngineConfig — REPLICATED STATE (arrives only as a logged cluster command or
    // from a snapshot that recorded it; never from this node's env). null = not yet configured
    // (before the genesis). Once non-null it is the cluster's declared engine-creation truth and is written
    // into every snapshot (SnapshotCodec trailing block).
    private EngineConfigState engineConfig;

    // The genesis identity (engine-owned). Unbound at construction; bound by
    // the genesis (FRESH) or filled by a snapshot restore. The journal and the heartbeat
    // hold this reference.
    private final MeIdentity meIdentity = new MeIdentity();
    private final BehaviorVersions behaviors;
    private final RecordedVersions versions;

    // Deferred construction: builds NO engines.
    private Engine(final BehaviorVersions behaviors) {
        this.behaviors = behaviors;
        this.versions = new RecordedVersions(meIdentity, behaviors);
        this.engines = new Int2ObjectHashMap<>();
        logger.info("Engine deferred: no engines until an EngineConfig is logged"
                + " (order commands before that are refused, nothing changes)");
    }

    /**
     * The only engine: created EMPTY, with engine creation deferred until the genesis
     * {@code EngineConfig} command arrives from the cluster log (or a config-bearing snapshot is
     * restored). The replicated config is the only source of the market set, the implementation
     * and the capacities.
     */
    public static Engine deferredUntilConfig() {
        return new Engine(BehaviorVersions.PRODUCTION);
    }

    /** Tests only, and package-private for that: an engine of a build with another version table. */
    static Engine deferredUntilConfig(final BehaviorVersions behaviors) {
        return new Engine(behaviors);
    }

    /** The version table of the build this engine runs in. */
    public BehaviorVersions behaviors() {
        return behaviors;
    }

    /** The versions of the frames this member writes now. */
    public RecordedVersions versions() {
        return versions;
    }

    /** The engine-owned genesis identity (one instance for the engine's lifetime). */
    public MeIdentity meIdentity() {
        return meIdentity;
    }

    /**
     * True past the genesis: a config is recorded (FRESH, or a config-bearing snapshot restore). The one
     * "past the genesis" predicate: the demuxer's order gate, the engine belt, the wire-ceiling gate, the epoch
     * hello and the capability tokens all read this. The genesis and the restore install the config, the
     * engines, the bound identity and the ledger together, with nothing applied in between.
     */
    public boolean configured() {
        return engineConfig != null;
    }

    /** The recorded replicated engine config, or null before the genesis. */
    public EngineConfigState getEngineConfig() {
        return engineConfig;
    }

    /**
     * Replace the recorded config WITHOUT touching engines: the BUMP and SWITCH decisions (a raised
     * configVersion, wire ceiling or behaviour over the same creation values).
     */
    void setEngineConfig(EngineConfigState config) {
        this.engineConfig = config;
    }

    /**
     * Create every matching engine from the (already validated) replicated config (capacity, match
     * caps, markets) and record it. Never reads env. Markets are inserted in the config's
     * normalized (marketId-ascending) order, so the engines-map iteration order — which the
     * snapshot byte layout depends on — is identical on every replica and on every
     * fresh-from-snapshot rebuild.
     *
     * @throws IllegalStateException if engines already exist (the adopt path must never recreate)
     */
    public void createEnginesFromConfig(EngineConfigState config) {
        installEngines(config, buildEngines(config));
    }

    /**
     * The market engines of {@code config}, built apart from any {@link Engine}: the snapshot reader fills and
     * checks them before it installs anything ({@link #installEngines}).
     */
    public static Int2ObjectHashMap<MatchingEngine> buildEngines(EngineConfigState config) {
        final Int2ObjectHashMap<MatchingEngine> built = new Int2ObjectHashMap<>();
        for (EngineConfigState.MarketDef m : config.markets) {
            built.put(m.marketId, buildBook(config, m));
        }
        return built;
    }

    /** The empty book of {@code m} with the creation values of {@code config}, its memory touched. Any thread. */
    public static MatchingEngine buildBook(EngineConfigState config, EngineConfigState.MarketDef m) {
        return new ArrayMatchingEngine(m.minPrice, m.maxPrice, m.tickSize,
                (int) config.bookCapacity, (int) config.maxMatchesPerOrder);
    }

    /**
     * Install the market engines {@link #buildEngines} built for {@code config} and record the config. Markets
     * are inserted in the config's normalized (marketId-ascending) order whatever map they arrive in, so the
     * engines-map iteration order is the one the genesis produces.
     *
     * @throws IllegalStateException if engines already exist (the adopt path must never recreate)
     */
    public void installEngines(EngineConfigState config, Int2ObjectHashMap<MatchingEngine> built) {
        if (!engines.isEmpty()) {
            throw new IllegalStateException(
                    "createEnginesFromConfig on an engine that already has " + engines.size()
                    + " engines — the adopt path records, it never recreates");
        }
        if (built.size() != config.markets.length) {
            throw new IllegalStateException(built.size() + " built engine(s) for " + config.markets.length
                    + " configured market(s)");
        }
        for (EngineConfigState.MarketDef m : config.markets) {
            if (built.get(m.marketId) == null) {
                throw new IllegalStateException("no built engine for configured market " + m.marketId);
            }
        }
        for (EngineConfigState.MarketDef m : config.markets) {
            engines.put(m.marketId, built.get(m.marketId));
            showBook(m.marketId, built.get(m.marketId));
            logger.info("Initialized {} engine from EngineConfig (marketId={})", m.symbol, m.marketId);
        }
        this.engineConfig = config;
        logger.info("Engine created {} markets from replicated EngineConfig (configVersion={}, impl={})",
                config.markets.length, config.configVersion, config.impl);
    }

    /**
     * Append one market to a configured engine and record the config that holds it. The book is built, from the
     * recorded creation values, before anything changes: a member that cannot build it throws here with its state
     * untouched. The id is above every recorded one, so the engines-map insertion order stays the config's.
     *
     * @param prepared the book {@link #buildBook} made for exactly this row and the recorded config, or null to build it
     * @return the recorded config
     */
    EngineConfigState appendMarket(EngineConfigState.MarketDef m, MatchingEngine prepared) {
        final String refusal = engineConfig.listingRefusal(m);
        if (refusal != null) {
            throw new IllegalArgumentException(refusal);
        }
        final EngineConfigState next = engineConfig.withMarket(m);
        final MatchingEngine book = prepared == null ? buildBook(next, m) : prepared;
        engines.put(m.marketId, book);
        showBook(m.marketId, book);
        this.engineConfig = next;
        return next;
    }

    /**
     * Apply one durable command's order operation (reached only through {@link #applyDurable}, after
     * {@link #acceptDurableV2} resolved the market: an unknown market is UNKNOWN_MARKET there and never gets here).
     * ZERO allocations in hot path.
     *
     * @param engine      the market's engine
     * @param marketId    the market ID
     * @param commandType the command type (CMD_CREATE, CMD_CANCEL, CMD_UPDATE)
     * @param command     the command object
     * @param timestamp   the cluster timestamp in nanoseconds
     */
    private void acceptOrder(MatchingEngine engine, int marketId, int commandType, Object command, long timestamp) {
        // Stamp the market-data book version BEFORE processing so every state
        // this command publishes carries it. max(current+1, logPosition) is
        // deterministic across replicas (same log) and never regresses across
        // restarts/failovers; the version and the time ride the snapshot's time trailer.
        engine.setBookVersion(Math.max(engine.getBookVersion() + 1, currentLogPosition));
        // The book's cluster time rides with its version: the (clamped) time of this command.
        engine.setBookTime(timestamp);

        // Direct int switch - no string comparison
        switch (commandType) {
            case CMD_CREATE:
                processCreate(engine, (CreateOrderCommand) command, marketId, timestamp);
                break;
            case CMD_CANCEL:
                processCancel(engine, (CancelOrderCommand) command, marketId, timestamp);
                break;
            case CMD_UPDATE:
                processUpdate(engine, (UpdateOrderCommand) command, marketId, timestamp);
                break;
        }
    }

    /**
     * Process create order - ZERO allocations in matching path
     */
    private void processCreate(MatchingEngine engine, CreateOrderCommand cmd, int marketId, long timestamp) {
        long orderId = orderIdGenerator.getAndIncrement();
        long userId = cmd.getUserId();
        long price = cmd.getPrice();
        long quantity = cmd.getQuantity();
        long totalPrice = cmd.getTotalPrice();
        OrderSide side = cmd.getOrderSide();
        OrderType type = cmd.getOrderType();
        long omsOrderId = cmd.getOmsOrderId();

        // Store omsOrderId mapping for maker correlation in trades
        legIndex.put(orderId, omsOrderId);

        boolean isBuy = (side == OrderSide.BID);
        int matchCount = 0;

        if (type == OrderType.MARKET) {
            // Loud-limits (match#91): a market order with no economic size (buy budget <= 0,
            // sell quantity <= 0) can never match. Reject at admission with INVALID_QUANTITY and
            // skip the matching sweep entirely, rather than silently falling through to the
            // no-liquidity REJECTED branch (which would misattribute the cause).
            // A BUY also needs quantity > 0 (its bound). cmd.price is the worst level the order may take
            // (> 0, B1); the order has no limit price, so its statuses carry price 0.
            final long worstPrice = price;
            price = 0L;
            long marketSize = isBuy ? totalPrice : quantity;
            if (marketSize <= 0 || (isBuy && quantity <= 0)) {
                invalidQuantityRejectCount++;
                if (logger.isWarn()) logger.warn("Market order rejected: market={} userId={} isBuy={} reason={}",
                    marketId, userId, isBuy, OrderRejectReason.describe(OrderRejectReason.INVALID_QUANTITY));
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                    0, 0, price, isBuy, omsOrderId, OrderRejectReason.INVALID_QUANTITY);
                legIndex.remove(orderId);
                return;
            }
            // Market order: a buy passes its bound (> 0 by admission above) and its budget, both sides the worst price.
            if (isBuy) {
                matchCount = engine.processMarketOrder(orderId, userId, true, worstPrice, quantity, totalPrice);
            } else {
                matchCount = engine.processMarketOrder(orderId, userId, false, worstPrice, quantity, 0);
            }
            countMatchLimit(engine, timestamp);
            // Publish trades
            publishTradeExecutions(engine, marketId, timestamp, orderId, userId, isBuy, matchCount, omsOrderId);
            long filledQty = calculateFilledQuantity(engine, matchCount);
            publishBoundedMarketStatus(engine, marketId, timestamp, orderId, userId, isBuy, price, omsOrderId,
                    matchCount, quantity, filledQty);
            // Clean up mapping for fully consumed market orders
            legIndex.remove(orderId);
        } else if (type == OrderType.LIMIT) {
            // Loud-limits: validate price before matching — reject the whole
            // order upfront rather than partially matching an invalid price
            int validity = engine.validateLimitPrice(price);
            // match#91: a non-positive quantity is rejected BEFORE the overflow check, so
            // INVALID_QUANTITY wins over OVERFLOW for garbage input (both would otherwise fire).
            if (validity == OrderRejectReason.NONE && invalidQuantity(quantity)) {
                validity = OrderRejectReason.INVALID_QUANTITY;
            }
            if (validity == OrderRejectReason.NONE && notionalOverflows(price, quantity)) {
                validity = OrderRejectReason.OVERFLOW;
            }
            if (validity != OrderRejectReason.NONE) {
                if (logger.isWarn()) logger.warn("Order rejected: market={} userId={} price={} reason={}",
                    marketId, userId, price, OrderRejectReason.describe(validity));
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                    quantity, 0, price, isBuy, omsOrderId, validity);
                legIndex.remove(orderId);
                return;
            }

            if (applyTif != TIF_GTC) {
                // Native IOC / FOK; the taker never rests.
                processImmediateLimit(engine, marketId, timestamp, orderId, userId, isBuy, price, quantity, omsOrderId);
                return;
            }

            final boolean place = placeForOneMore();
            matchCount = place ? engine.processLimitOrder(orderId, userId, isBuy, price, quantity)
                    : engine.processLimitOrderNoRest(orderId, userId, isBuy, price, quantity);
            countMatchLimit(engine, timestamp);
            publishTradeExecutions(engine, marketId, timestamp, orderId, userId, isBuy, matchCount, omsOrderId);
            // Publish order status
            long remainingQty = engine.getTakerRemainingQuantity();
            long filledQty = quantity - remainingQty;
            int restReason = engine.getLastRestRejectReason();
            if (!place && restReason == OrderRejectReason.IOC_REMAINDER) {
                // The makers it filled are off the books and the leg index by now: one of them may have left it a place.
                restReason = restWithinLimit(engine, orderId, userId, isBuy, price, remainingQty, timestamp);
            }
            if (remainingQty == 0 && matchCount > 0) {
                // Fully filled
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.FILLED,
                    0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.NONE);
                // Clean up mapping for fully filled orders
                legIndex.remove(orderId);
            } else if (restReason != OrderRejectReason.NONE) {
                // Remainder could not rest on the book — loud terminal status,
                // never a phantom NEW/PARTIALLY_FILLED for an order that isn't resting
                if (logger.isWarn()) logger.warn("Order remainder could not rest: market={} orderId={} userId={} price={} reason={}",
                    marketId, orderId, userId, price, OrderRejectReason.describe(restReason));
                if (matchCount == 0) {
                    publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                        remainingQty, 0, price, isBuy, omsOrderId, restReason);
                } else {
                    // Filled what it could; remainder cancelled (terminal) — carry the rest-fail reason
                    publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
                        0, filledQty, price, isBuy, omsOrderId, restReason);
                }
                legIndex.remove(orderId);
            } else if (matchCount > 0 && remainingQty > 0) {
                // Partially filled, rest on book — keep mapping for future maker matches
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.PARTIALLY_FILLED,
                    remainingQty, filledQty, price, isBuy, omsOrderId, OrderRejectReason.NONE);
            } else if (matchCount == 0 && remainingQty > 0) {
                // No match, order added to book — keep mapping for future maker matches
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.NEW,
                    remainingQty, 0, price, isBuy, omsOrderId, OrderRejectReason.NONE);
            }
        } else if (type == OrderType.LIMIT_MAKER) {
            // Loud-limits: validate price before book checks
            int validity = engine.validateLimitPrice(price);
            // match#91: reject a non-positive quantity before the overflow check (INVALID_QUANTITY
            // wins over OVERFLOW). A qty=0 LIMIT_MAKER would otherwise rest as a head-of-level
            // poison pill that permanently abandons the whole price level.
            if (validity == OrderRejectReason.NONE && invalidQuantity(quantity)) {
                validity = OrderRejectReason.INVALID_QUANTITY;
            }
            if (validity == OrderRejectReason.NONE && notionalOverflows(price, quantity)) {
                validity = OrderRejectReason.OVERFLOW;
            }
            if (validity != OrderRejectReason.NONE) {
                if (logger.isWarn()) logger.warn("LIMIT_MAKER rejected: market={} userId={} price={} reason={}",
                    marketId, userId, price, OrderRejectReason.describe(validity));
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                    quantity, 0, price, isBuy, omsOrderId, validity);
                legIndex.remove(orderId);
                return;
            }

            // Limit maker - only add if won't match immediately (post-only). Shared with the
            // LIMIT_MAKER amend path (match#92) so crossing is decided identically in both.
            boolean wouldMatch = wouldCrossOpposite(engine, isBuy, price);

            if (!wouldMatch) {
                int addResult = restWithinLimit(engine, orderId, userId, isBuy, price, quantity, timestamp);
                if (addResult != OrderRejectReason.NONE) {
                    // Could not rest (e.g. level full) — loud rejection, not phantom NEW
                    if (logger.isWarn()) logger.warn("LIMIT_MAKER could not rest: market={} orderId={} userId={} price={} reason={}",
                        marketId, orderId, userId, price, OrderRejectReason.describe(addResult));
                    publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                        quantity, 0, price, isBuy, omsOrderId, addResult);
                    legIndex.remove(orderId);
                    return;
                }
                // Order added to book — keep mapping for future maker matches
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.NEW,
                    quantity, 0, price, isBuy, omsOrderId, OrderRejectReason.NONE);
            } else {
                // Order would cross spread - rejected (post-only guarantee)
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                    0, 0, price, isBuy, omsOrderId, OrderRejectReason.WOULD_CROSS);
                legIndex.remove(orderId);
            }
        }
    }

    /**
     * Whether one more order may rest: the engine holds at most {@code commandLedgerCapacity} resting orders over all
     * its books, so that a member's heap has a bound that a snapshot fits beside. The leg index has one entry for each
     * of them and one for the order being placed, and is part of the snapshot, so every member answers the same. A
     * replacement is not asked: its old leg left in the same command, so it never raises the count.
     */
    private boolean placeForOneMore() {
        return legIndex.size() - 1 < ledgerV2.capacity();
    }

    /** After a sweep: count an order that the match limit ended. A FOK never gets there. Node-local, decides nothing. */
    private void countMatchLimit(final MatchingEngine engine, final long timestamp) {
        if (engine.wasMatchLimitReached() && timestamp >= limitsCountedFrom) {
            matchLimitCount = matchLimitCount + 1;
        }
    }

    /** Rest a create that matches nothing (more): NONE, or why it could not, BOOK_FULL at the limit of the engine too. */
    private int restWithinLimit(MatchingEngine engine, long orderId, long userId, boolean isBuy, long price,
                                long quantity, long timestamp) {
        if (!placeForOneMore()) {
            if (timestamp >= limitsCountedFrom) {
                restingLimitCount = restingLimitCount + 1;
            }
            return OrderRejectReason.BOOK_FULL;
        }
        return engine.addOrderNoMatch(orderId, userId, isBuy, price, quantity);
    }

    /**
     * An IOC or FOK LIMIT create after the price,
     * quantity and overflow validations. One command, atomic on the service thread: the taker is
     * never rested, so its mapping is removed on every path, and no per-order log line is written
     * (an IOC remainder and an infeasible FOK are normal outcomes).
     */
    private void processImmediateLimit(MatchingEngine engine, int marketId, long timestamp, long orderId,
                                       long userId, boolean isBuy, long price, long quantity, long omsOrderId) {
        if (applyTif == TIF_FOK) {
            fokCount = fokCount + 1;
            if (!engine.canFillCompletely(isBuy, price, quantity)) {
                // Infeasible by quantity or by the match cap: no book call that mutates.
                fokUnfillableCount = fokUnfillableCount + 1;
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
                    0, 0, price, isBuy, omsOrderId, OrderRejectReason.FOK_UNFILLABLE);
            } else {
                final int matchCount = engine.processLimitOrderNoRest(orderId, userId, isBuy, price, quantity);
                // FOK divergence fence: before the first trade is published, so a
                // diverged FOK journals no record and consumes no journalSeq or tradeId. 3.5 proves it
                // unreachable; every replica halts here at the same log position (apply failure).
                if (engine.getTakerRemainingQuantity() != 0 || engine.wasMatchLimitReached()) {
                    throw new IllegalStateException("FOK feasibility diverged");
                }
                publishTradeExecutions(engine, marketId, timestamp, orderId, userId, isBuy, matchCount, omsOrderId);
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.FILLED,
                    0, quantity, price, isBuy, omsOrderId, OrderRejectReason.NONE);
            }
        } else {
            iocCount = iocCount + 1;
            final int matchCount = engine.processLimitOrderNoRest(orderId, userId, isBuy, price, quantity);
            countMatchLimit(engine, timestamp);
            publishTradeExecutions(engine, marketId, timestamp, orderId, userId, isBuy, matchCount, omsOrderId);
            final long filledQty = quantity - engine.getTakerRemainingQuantity();
            final int reason = engine.getLastRestRejectReason();
            if (reason == OrderRejectReason.NONE) {
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.FILLED,
                    0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.NONE);
            } else {
                // MATCH_LIMIT or ZERO_QUOTE when blocked, IOC_REMAINDER otherwise (also for no match: an IOC
                // that found no liquidity at its price is CANCELLED, never REJECTED).
                iocRemainderCount = iocRemainderCount + 1;
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
                    0, filledQty, price, isBuy, omsOrderId, reason);
            }
        }
        legIndex.remove(orderId);
    }

    /**
     * The MARKET status map, rows top to bottom, first
     * match wins. FILLED means the bound filled.
     */
    private void publishBoundedMarketStatus(MatchingEngine engine, int marketId, long timestamp, long orderId,
                                            long userId, boolean isBuy, long price, long omsOrderId,
                                            int matchCount, long quantity, long filledQty) {
        final boolean makerSideEmpty = isBuy ? engine.isAskEmpty() : engine.isBidEmpty();
        if (engine.getLastRestRejectReason() == OrderRejectReason.ZERO_QUOTE) {
            publishOrderStatus(marketId, timestamp, orderId, userId,
                    matchCount == 0 ? OrderStatusType.REJECTED : OrderStatusType.CANCELLED,
                    0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.ZERO_QUOTE);
        } else if (engine.getLastRestRejectReason() == OrderRejectReason.PROTECTION_PRICE) {
            // set only with quantity left, a maker still resting and the match cap not reached
            publishOrderStatus(marketId, timestamp, orderId, userId,
                    matchCount == 0 ? OrderStatusType.REJECTED : OrderStatusType.CANCELLED,
                    0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.PROTECTION_PRICE);
        } else if (matchCount == 0) {
            if (makerSideEmpty) {
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                    0, 0, price, isBuy, omsOrderId, OrderRejectReason.NO_LIQUIDITY);                     // row 1
            } else {
                marketBudgetExhaustedCount = marketBudgetExhaustedCount + 1;
                publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.REJECTED,
                    0, 0, price, isBuy, omsOrderId, OrderRejectReason.BUDGET_EXHAUSTED);                 // row 2
            }
        } else if (engine.wasMatchLimitReached()) {
            publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
                0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.MATCH_LIMIT);                  // row 3
        } else if (filledQty == quantity) {
            publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.FILLED,
                0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.NONE);                         // row 4
        } else if (isBuy && !makerSideEmpty) {
            marketBudgetExhaustedCount = marketBudgetExhaustedCount + 1;
            publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
                0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.BUDGET_EXHAUSTED);             // row 5
        } else {
            publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
                0, filledQty, price, isBuy, omsOrderId, OrderRejectReason.IOC_REMAINDER);                // row 6
        }
    }

    /**
     * True if price * quantity does not fit 64-bit fixed-point (match#30).
     * Checked at ADMISSION (LIMIT / LIMIT_MAKER / UPDATE) so no order whose
     * notional overflows ever enters the book — every downstream cost product
     * is then bounded by an admitted notional and cannot overflow mid-match.
     */
    private boolean notionalOverflows(long price, long quantity) {
        try {
            FixedPoint.multiply(price, quantity);
            return false;
        } catch (ArithmeticException e) {
            overflowRejectCount++;
            return true;
        }
    }

    /** Orders rejected at admission for notional overflow (diag counter). */
    public long getOverflowRejectCount() {
        return overflowRejectCount;
    }

    /**
     * True if {@code quantity} is not strictly positive (match#91). Bumps the diag counter as a
     * side effect at the point of decision, mirroring {@link #notionalOverflows}. Checked at
     * ADMISSION (LIMIT / LIMIT_MAKER / UPDATE) so no order with a zero/negative quantity ever
     * enters the book — such an order silently loses (no status) or poisons its price level.
     */
    private boolean invalidQuantity(long quantity) {
        if (quantity <= 0) {
            invalidQuantityRejectCount++;
            return true;
        }
        return false;
    }

    /** Orders rejected at admission for a non-positive quantity/market size (diag counter, match#91). */
    public long getInvalidQuantityRejectCount() {
        return invalidQuantityRejectCount;
    }

    /**
     * True if a would-be maker resting at {@code price} on the given side would cross the opposite
     * best and thus execute immediately — violating the post-only (LIMIT_MAKER) guarantee. Shared by
     * the LIMIT_MAKER create branch and the LIMIT_MAKER amend branch (match#92) so post-only is
     * decided by the exact same expression in both. Exact for the single-threaded engine: a maker
     * rests on its OWN side, so placing or cancelling it cannot move the opposite best read here.
     */
    private static boolean wouldCrossOpposite(MatchingEngine engine, boolean isBuy, long price) {
        long bestOpposite = isBuy ? engine.getBestAsk() : engine.getBestBid();
        return isBuy
            ? (!engine.isAskEmpty() && price >= bestOpposite)
            : (!engine.isBidEmpty() && price <= bestOpposite);
    }

    /**
     * omsOrderId for a resting order, or 0 when unknown (match#31: the mapping
     * is not part of the snapshot, so orders restored from a snapshot have no
     * correlation until they trade — OMS reconciles by cluster orderId).
     */
    public long getOmsOrderIdFor(long orderId) {
        final long v = legIndex.get(orderId);
        return v == -1 ? 0 : v;
    }

    /**
     * Calculate total filled quantity from match results.
     */
    private long calculateFilledQuantity(MatchingEngine engine, int matchCount) {
        long total = 0;
        for (int i = 0; i < matchCount; i++) {
            total += engine.getMatchQuantity(i);
        }
        return total;
    }

    /**
     * Publish trade executions only.
     */
    private void publishTradeExecutions(MatchingEngine engine, int marketId, long timestamp,
            long takerOrderId, long takerUserId, boolean takerIsBuy, int matchCount, long takerOmsOrderId) {
        // The loop runs whatever the sink. tradeId and journalSeq are
        // allocated per match before any sink call, and the replicated maker bookkeeping below runs
        // regardless of the sink, so a sink-less engine keeps the same orderIdToOmsOrderId (an
        // input of the durable owner check, snapshotted) as a sink-attached one.
        if (matchCount == 0) {
            return;
        }

        for (int i = 0; i < matchCount; i++) {
            long makerOrderId = engine.getMatchMakerOrderId(i);
            long makerUserId = engine.getMatchMakerUserId(i);
            long matchPrice = engine.getMatchPrice(i);
            long matchQty = engine.getMatchQuantity(i);

            // Look up maker's omsOrderId from stored mapping
            final long makerOmsOrderId = restingLegOms(makerOrderId);

            final long tradeId = tradeIdGenerator.getAndIncrement();
            final long seq = journalSeqFor();
            if (eventPublisher != null) {
                eventPublisher.publishTradeExecution(
                    marketId, timestamp, tradeId, seq,
                    takerOrderId, takerUserId,
                    makerOrderId, makerUserId,
                    matchPrice, matchQty, takerIsBuy,
                    takerOmsOrderId, makerOmsOrderId,
                    currentLogPosition
                );
            }

            // A fully-consumed maker gets an explicit terminal FILLED. The OMS derives maker fill
            // state from the TradeExecutions above (late/duplicate statuses for terminal orders are
            // dropped there), but the settlement journal derives the core's TerminalRelease from
            // terminal statuses — without this the maker's hold is never feed-released. Quantities
            // are zeros like processCancel's ack: trades are the quantity source of record.
            if (engine.isMatchMakerFilled(i)) {
                legIndex.remove(makerOrderId);
                publishOrderStatus(marketId, timestamp, makerOrderId, makerUserId,
                    OrderStatusType.FILLED, 0, 0, 0, !takerIsBuy, makerOmsOrderId,
                    OrderRejectReason.NONE);
            }
        }
    }

    /**
     * Process cancel order - O(1)
     */
    private void processCancel(MatchingEngine engine, CancelOrderCommand cmd, int marketId, long timestamp) {
        long orderId = cmd.getOrderId();
        long userId = cmd.getUserId();

        // Try both sides since we don't store order side
        boolean cancelled = engine.cancelOrder(orderId, true);
        boolean isBuy = true;
        if (!cancelled) {
            cancelled = engine.cancelOrder(orderId, false);
            isBuy = false;
        }

        // derivedOwnership passed only for a leg resting on this market: a cancel that finds nothing is a broken
        // invariant (the apply-failure fence), never a reconciliation ack. A gone leg is UNKNOWN_LEG there.
        if (!cancelled) {
            throw new IllegalStateException("cancel of leg " + orderId + " that derivedOwnership found resting on"
                    + " market " + marketId + " removed nothing");
        }
        final long omsOrderId = restingLegOms(orderId);
        legIndex.remove(orderId);
        publishOrderStatus(marketId, timestamp, orderId, userId, OrderStatusType.CANCELLED,
            0, 0, 0, isBuy, omsOrderId, OrderRejectReason.NONE);
    }

    /**
     * The omsOrderId of a leg resting on a book. Every resting leg has one: a CREATE (omsOrderId = idHigh &gt;= 1,
     * rule B1) and an amend replacement map the leg before it can rest, and a restore refuses an image whose
     * resting legs and omsMap keys are not in bijection (R11). A miss is a broken invariant, not a pre-OMS order.
     */
    private long restingLegOms(long orderId) {
        final long omsOrderId = legIndex.get(orderId);
        if (omsOrderId == LegIndex.MISSING) {
            throw new IllegalStateException("resting leg " + orderId + " without an omsMap entry");
        }
        return omsOrderId;
    }

    /**
     * Process update order - cancel-and-replace. O(1) cancel + O(1) limit placement.
     * Atomic within the single-threaded engine — no external matches can occur between cancel and re-place.
     */
    private void processUpdate(MatchingEngine engine, UpdateOrderCommand cmd, int marketId, long timestamp) {
        long oldOrderId = cmd.getOrderId();
        long userId = cmd.getUserId();
        long newPrice = cmd.getPrice();
        long newQuantity = cmd.getQuantity();
        OrderSide side = cmd.getOrderSide();
        boolean isBuy = (side == OrderSide.BID);

        // Preserve omsOrderId before cancel removes the mapping (derivedOwnership: the leg rests here, mapped)
        final long omsOrderId = restingLegOms(oldOrderId);

        // Loud-limits: validate the NEW price BEFORE cancelling the old order.
        // An invalid update must reject the update and leave the resting order intact.
        int validity = engine.validateLimitPrice(newPrice);
        // match#91: an UPDATE to a non-positive quantity is a REJECT, never an implicit cancel.
        // Checked before the overflow test (INVALID_QUANTITY wins) and before the cancel below,
        // so the OLD order survives a rejected amend — the existing price-validation pattern.
        if (validity == OrderRejectReason.NONE && invalidQuantity(newQuantity)) {
            validity = OrderRejectReason.INVALID_QUANTITY;
        }
        if (validity == OrderRejectReason.NONE && notionalOverflows(newPrice, newQuantity)) {
            validity = OrderRejectReason.OVERFLOW;
        }
        if (validity != OrderRejectReason.NONE) {
            if (logger.isWarn()) logger.warn("Update rejected: market={} orderId={} userId={} newPrice={} reason={}",
                marketId, oldOrderId, userId, newPrice, OrderRejectReason.describe(validity));
            publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                newPrice, isBuy, omsOrderId, validity);
            return;
        }

        // match#92: honor post-only on amends. processUpdate is cancel-and-replace and used to route
        // EVERY replacement through the MATCHING processLimitOrder path — so a LIMIT_MAKER amended to a
        // now-crossing price would silently execute as a taker, stripping the post-only guarantee.
        // Decide crossing BEFORE cancelling: the old order rests on the SAME side as the replacement,
        // so cancelling it cannot move the opposite best this reads — the pre-cancel test is exact. If
        // it would cross, REJECT the amend and leave the old order resting and tradable (same status
        // semantics as processCreate's post-only reject; OLD orderId+omsOrderId like the rejects above).
        if (cmd.getOrderType() == OrderType.LIMIT_MAKER && wouldCrossOpposite(engine, isBuy, newPrice)) {
            if (logger.isWarn()) logger.warn("LIMIT_MAKER amend rejected (would cross): market={} orderId={} userId={} newPrice={}",
                marketId, oldOrderId, userId, newPrice);
            publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                newPrice, isBuy, omsOrderId, OrderRejectReason.WOULD_CROSS);
            return;
        }

        // The amend correction, after the pre-cancel validations. The core mints
        // quantity = newQty - F0 and expected = Q - F0; the leg carries Q - F, so the replacement
        // gets newQty - F whatever fills landed since the mint.
        long placeQuantity = newQuantity;
        {
            final long actual = engine.restingRemaining(oldOrderId, isBuy);
            final long expected = applyExpectedOldRemaining;
            if (actual > 0) {
                if (actual > expected) {
                    // A wrong reference (the core can only lag the ME); keep the leg as it is.
                    amendRemainingMismatchCount = amendRemainingMismatchCount + 1;
                    publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                        newPrice, isBuy, omsOrderId, OrderRejectReason.AMEND_REMAINING_MISMATCH);
                    return;
                }
                // 0 <= expected - actual < 2^63 and newQuantity > 0: no overflow.
                final long inWindowFills = expected - actual;
                final long reduced = newQuantity - inWindowFills;
                if (reduced <= 0) {
                    // The in-window fills reached the new target: cancel the leg, place nothing.
                    if (engine.cancelOrder(oldOrderId, isBuy)) {
                        legIndex.remove(oldOrderId);
                        publishReplaceCancelStatus(marketId, timestamp, oldOrderId, userId, isBuy, omsOrderId);
                        amendNoRemainderCount = amendNoRemainderCount + 1;
                        publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                            newPrice, isBuy, omsOrderId, OrderRejectReason.AMEND_NO_REMAINDER);
                    } else {
                        publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                            newPrice, isBuy, omsOrderId, OrderRejectReason.ORDER_NOT_FOUND);
                    }
                    return;
                }
                if (inWindowFills > 0) {
                    amendReducedCount = amendReducedCount + 1;
                }
                placeQuantity = reduced;
            }
        }

        // Check the corrected resting quantity before forfeiting the old leg. A crossing sell may still
        // execute at a better bid, so crossing pairs are checked at the actual price during the sweep.
        if (!QuoteFloor.hasQuote(newPrice, placeQuantity) && !wouldCrossOpposite(engine, isBuy, newPrice)) {
            publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                    newPrice, isBuy, omsOrderId, OrderRejectReason.ZERO_QUOTE);
            return;
        }

        // 1. Cancel existing order
        boolean cancelled = engine.cancelOrder(oldOrderId, isBuy);
        if (!cancelled) {
            // Order not found on expected side — reject the update
            publishAmendRejection(marketId, timestamp, oldOrderId, userId,
                newPrice, isBuy, omsOrderId, OrderRejectReason.ORDER_NOT_FOUND);
            return;
        }

        // Clean up old mapping
        legIndex.remove(oldOrderId);

        // Publish cancel for old order (the successful half of an accepted amend, not a reject).
        // Journal-exempt: this CANCELLED shares the live replacement's omsOrderId — see
        // publishReplaceCancelStatus.
        publishReplaceCancelStatus(marketId, timestamp, oldOrderId, userId, isBuy, omsOrderId);

        // 2. Place new order with updated price/quantity
        long newOrderId = orderIdGenerator.getAndIncrement();
        legIndex.put(newOrderId, omsOrderId);

        // match#92: a LIMIT_MAKER replacement rests post-only. We already proved it does not cross
        // (pre-cancel check above), so add it via the NO-MATCH path — never processLimitOrder, which
        // would match. The engine is single-threaded, so nothing can cross between that check and here.
        if (cmd.getOrderType() == OrderType.LIMIT_MAKER) {
            int addResult = engine.addOrderNoMatch(newOrderId, userId, isBuy, newPrice, placeQuantity);
            if (addResult != OrderRejectReason.NONE) {
                // Replacement could not rest (e.g. LEVEL_FULL/BOOK_FULL). The old order is already
                // cancelled — FIFO position is forfeit on any amend — so this is terminal: a loud
                // REJECTED, mirroring processCreate's could-not-rest path (never a phantom NEW).
                if (logger.isWarn()) logger.warn("LIMIT_MAKER amend could not rest: market={} orderId={} userId={} price={} reason={}",
                    marketId, newOrderId, userId, newPrice, OrderRejectReason.describe(addResult));
                publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.REJECTED,
                    placeQuantity, 0, newPrice, isBuy, omsOrderId, addResult);
                legIndex.remove(newOrderId);
                return;
            }
            // Rested post-only — NEW for the full new quantity (nothing filled).
            publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.NEW,
                placeQuantity, 0, newPrice, isBuy, omsOrderId, OrderRejectReason.NONE);
            return;
        }

        int matchCount = engine.processLimitOrder(newOrderId, userId, isBuy, newPrice, placeQuantity);
        countMatchLimit(engine, timestamp);
        publishTradeExecutions(engine, marketId, timestamp, newOrderId, userId, isBuy, matchCount, omsOrderId);

        long remainingQty = engine.getTakerRemainingQuantity();
        long filledQty = placeQuantity - remainingQty;
        int restReason = engine.getLastRestRejectReason();

        if (remainingQty == 0 && matchCount > 0) {
            publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.FILLED,
                0, filledQty, newPrice, isBuy, omsOrderId, OrderRejectReason.NONE);
            legIndex.remove(newOrderId);
        } else if (restReason != OrderRejectReason.NONE) {
            // Remainder could not rest — loud terminal status (see processCreate)
            if (logger.isWarn()) logger.warn("Updated order could not rest: market={} orderId={} userId={} price={} reason={}",
                marketId, newOrderId, userId, newPrice, OrderRejectReason.describe(restReason));
            if (matchCount == 0) {
                publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.REJECTED,
                    remainingQty, 0, newPrice, isBuy, omsOrderId, restReason);
            } else {
                publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.CANCELLED,
                    0, filledQty, newPrice, isBuy, omsOrderId, restReason);
            }
            legIndex.remove(newOrderId);
        } else if (matchCount > 0 && remainingQty > 0) {
            publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.PARTIALLY_FILLED,
                remainingQty, filledQty, newPrice, isBuy, omsOrderId, OrderRejectReason.NONE);
        } else {
            publishOrderStatus(marketId, timestamp, newOrderId, userId, OrderStatusType.NEW,
                remainingQty, 0, newPrice, isBuy, omsOrderId, OrderRejectReason.NONE);
        }
    }

    /**
     * Publish order status update.
     *
     * @param rejectReason raw {@link OrderRejectReason} code explaining a REJECTED (or a
     *                     reason-carrying CANCELLED) status; {@link OrderRejectReason#NONE} on
     *                     accepted statuses (NEW / PARTIALLY_FILLED / FILLED / plain CANCELLED).
     *                     Carried on the order-status egress from SBE v6 (match#75).
     */
    private void publishOrderStatus(int marketId, long timestamp, long orderId, long userId,
            int orderStatus, long remainingQty, long filledQty, long orderPrice, boolean isBuy, long omsOrderId,
            int rejectReason) {
        captureCommandStatus(orderId, orderStatus, rejectReason);
        // The terminal journal decision lives here. Every FILLED / CANCELLED / REJECTED of
        // this path is journaled and consumes one journalSeq; NEW and PARTIALLY_FILLED consume none.
        final boolean journalTerminal = orderStatus >= OrderStatusType.FILLED;
        long seq = 0L;
        if (journalTerminal) {
            // Guarantee what SettlementJournal.appendTerminal checks BEFORE the
            // allocation, on every member, so a journal-side throw can never halt only the
            // journaling nodes (a dark or sink-less member would continue on another value).
            if (rejectReason < 0 || rejectReason > 254) {
                throw new IllegalStateException("Terminal rejectReason " + rejectReason
                        + " is not a uint8 journal code (0..254)");
            }
            seq = journalSeqFor();
        }
        if (eventPublisher == null) {
            return;
        }
        eventPublisher.publishOrderStatusUpdate(
            marketId, timestamp, orderId, userId,
            orderStatus, remainingQty, filledQty, orderPrice, isBuy, omsOrderId, rejectReason,
            currentLogPosition, journalTerminal, seq
        );
    }

    /**
     * A rejected update is a command outcome, not proof that the referenced order closed.
     * Validation/post-only rejection leaves the old order live. ORDER_NOT_FOUND can also mean
     * the command named the wrong side; even when the order is gone, this command did not close
     * it. Preserve the OMS rejection wire response but never manufacture a settlement terminal.
     * Failures after a successful cancel use publishOrderStatus for the new leg instead.
     */
    private void publishAmendRejection(int marketId, long timestamp, long orderId, long userId,
            long price, boolean isBuy, long omsOrderId, int rejectReason) {
        captureCommandStatus(orderId, OrderStatusType.REJECTED, rejectReason);
        if (eventPublisher == null) {
            return;
        }
        // Not journaled, no journalSeq.
        eventPublisher.publishOrderStatusUpdate(
            marketId, timestamp, orderId, userId,
            OrderStatusType.REJECTED, 0, 0, price, isBuy, omsOrderId, rejectReason,
            currentLogPosition, false, 0L
        );
    }

    /**
     * Replace-cancel variant: publishes the old leg's CANCELLED on the wire (the OMS's replace
     * leg-routing depends on it) but keeps it OUT of the settlement journal — it shares the live
     * replacement's omsOrderId, and a journaled terminal would feed the core a TerminalRelease that
     * strips the still-open order's hold.
     */
    private void publishReplaceCancelStatus(int marketId, long timestamp, long orderId, long userId,
            boolean isBuy, long omsOrderId) {
        if (orderId == applyingOldOrderId) outcomeOldCancelled = true;
        if (eventPublisher == null) {
            return;
        }
        // Not journaled, no journalSeq.
        eventPublisher.publishOrderStatusUpdate(
            marketId, timestamp, orderId, userId,
            OrderStatusType.CANCELLED, 0, 0, 0, isBuy, omsOrderId, OrderRejectReason.NONE,
            currentLogPosition, false, 0L
        );
    }

    /**
     * Get matching engine for a market
     */
    public MatchingEngine getEngine(int marketId) {
        return engines.get(marketId);
    }

    public void close() {
        // No resources to close
    }

    /**
     * Set the event publisher for broadcasting matches and order updates.
     * Call this during startup before processing orders.
     */
    public void setEventPublisher(MatchEventSink publisher) {
        this.eventPublisher = publisher;
    }

    /**
     * Get the event sink (for testing/monitoring).
     */
    public MatchEventSink getEventPublisher() {
        return eventPublisher;
    }

    // ==================== Snapshot Support ====================

    /**
     * Get current order ID for snapshot
     */
    public long getOrderIdGenerator() {
        return orderIdGenerator.get();
    }

    /**
     * Set order ID generator (for snapshot restore)
     */
    public void setOrderIdGenerator(long value) {
        orderIdGenerator.set(value);
    }

    /** The engine-owned trade-id generator (the next tradeId; snapshot payload offset 8). */
    public long getTradeIdGenerator() {
        return tradeIdGenerator.get();
    }

    /** Snapshot restore only (applied in place by {@code SnapshotCodec.deserialize}). */
    public void setTradeIdGenerator(long value) {
        tradeIdGenerator.set(value);
    }

    /** Equal-intent duplicates suppressed by the ledger (node-local counter). */
    public long suppressedDuplicateCount() {
        return suppressedDuplicateCount;
    }

    /**
     * Get all engines for snapshot
     */
    public Int2ObjectHashMap<MatchingEngine> getEngines() {
        return engines;
    }

    /**
     * Get the orderId-to-omsOrderId mapping for snapshot.
     */
    public SteadyLongMap getOrderIdToOmsOrderId() {
        return legIndex.view();
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

/**
 * A per-market matching engine: holds a bid book and an ask book, matches incoming
 * orders against the opposing book, and exposes match results, top-of-book market
 * data, and snapshot serialization.
 *
 * <p>This interface is the seam that lets two implementations coexist behind a flag
 * (see {@code Engine}): the preallocated direct-index {@link DirectMatchingEngine}
 * and the array-backed {@code ArrayMatchingEngine}. Output is captured at the
 * {@code Engine.acceptOrder -> MatchEventSink} boundary, so the determinism corpus
 * can assert the two implementations are behaviorally identical.
 *
 * <p><b>Threading:</b> all order-processing and snapshot methods run on the single
 * cluster/matching thread. The {@code getTop*} / {@code getCollected*Version}
 * accessors are read by the market-data flush thread; implementations must make that
 * read safe (the array-backed engine publishes a seqlock-protected snapshot rather
 * than letting the reader walk a mutating structure).
 */
public interface MatchingEngine {

    // ==================== Order processing (hot path) ====================

    /** Process a limit order against the opposing book, resting any remainder. Returns match count. */
    int processLimitOrder(long orderId, long userId, boolean isBuy, long price, long quantity);

    /**
     * The sweep of {@link #processLimitOrder}, unchanged (same level loop,
     * same per-level match, same cap), and then NO rest: the taker side is never touched. Afterwards
     * {@link #getLastRestRejectReason()} is MATCH_LIMIT when the cap fired with a remainder,
     * ZERO_QUOTE for a blocked execution or maker remainder, IOC_REMAINDER for any other remainder,
     * NONE when the taker filled. Returns match count.
     */
    int processLimitOrderNoRest(long orderId, long userId, boolean isBuy, long price, long quantity);

    /**
     * True iff {@link #processLimitOrderNoRest} with these arguments
     * would fill {@code quantity} completely with the cap flag clear. Read-only and allocation-free:
     * walks the crossing makers order by order in sweep order, at most {@code maxMatchesPerOrder} of
     * them, and mutates nothing (no head advance, no slot freed, no version bump).
     */
    boolean canFillCompletely(boolean isBuy, long price, long quantity);

    /**
     * Process a market order. Sell: sized by {@code quantity}. Buy: spends {@code budget}, bounded
     * by {@code quantity}; a buy with {@code quantity <= 0} matches nothing (the engine admits a
     * market buy only with its bound). No level beyond {@code worstPrice} trades: a buy takes no ask
     * above it, a sell no bid below it. When quantity is left and every level still on the opposite book
     * is beyond it, {@link #getLastRestRejectReason()} is PROTECTION_PRICE. Returns match count.
     */
    int processMarketOrder(long orderId, long userId, boolean isBuy, long worstPrice, long quantity, long budget);

    /** Add an order directly without matching (LIMIT_MAKER). Returns an OrderRejectReason code. */
    int addOrderNoMatch(long orderId, long userId, boolean isBuy, long price, long quantity);

    /** Cancel a resting order on the given side. Returns true if it was present and removed. */
    boolean cancelOrder(long orderId, boolean isBuy);

    /**
     * The owning userId of {@code orderId} if it rests on the given side, else
     * -1. Uses the book's own collision guards (the location must still name this order), so a
     * cancelled, filled or never-seen id and a reused slot all read -1. Read-only, allocation-free.
     */
    long restingUserId(long orderId, boolean isBuy);

    /**
     * The remaining quantity of {@code orderId} if it rests on the given
     * side, else -1. The guards of {@link #restingUserId}. Read-only, allocation-free.
     */
    long restingRemaining(long orderId, boolean isBuy);

    // ==================== Validation ====================

    /** Validate a limit price against this market's rules. Returns an OrderRejectReason code. */
    int validateLimitPrice(long price);

    /**
     * Reason a limit remainder did not rest; after a market sweep ZERO_QUOTE if it hit the quote floor, or
     * PROTECTION_PRICE if it stopped at the order's worst price with quantity left.
     */
    int getLastRestRejectReason();

    /**
     * True if the most recent {@code processLimitOrder}/{@code processMarketOrder} hit the per-order
     * match cap while crossing liquidity still remained, i.e. it was terminated at the cap rather
     * than exhausting the taker or the book (match#93). Cleared at the start of each order. An order
     * that fully fills in exactly the cap's matches does NOT set this (nothing was left to do), so it
     * stays FILLED. Used by {@code Engine} to publish a terminal CANCELLED (with the TRUE filled
     * quantity) instead of resting a crossed remainder / mis-reporting a market order as FILLED.
     */
    boolean wasMatchLimitReached();

    // ==================== Match results ====================

    int getMatchCount();
    long getMatchMakerOrderId(int matchIndex);
    long getMatchMakerUserId(int matchIndex);
    long getMatchPrice(int matchIndex);
    long getMatchQuantity(int matchIndex);

    /**
     * True if this match fully consumed the maker order (it was removed from the book by it).
     * Recorded at match time so the caller can emit the maker's terminal FILLED status — the
     * settlement journal derives TerminalRelease from terminals, so a maker completion without
     * this signal leaks the maker's core hold forever.
     */
    boolean isMatchMakerFilled(int matchIndex);

    long getTakerRemainingQuantity();
    long getTakerRemainingBudget();

    // ==================== Top of book ====================

    long getBestAsk();
    long getBestBid();
    boolean isAskEmpty();
    boolean isBidEmpty();

    /** Monotonic version of the bid book, bumped on every modification (cross-thread change detection). */
    long getBidVersion();

    /** Monotonic version of the ask book, bumped on every modification (cross-thread change detection). */
    long getAskVersion();

    // ==================== Top-N market data ====================

    /**
     * Refresh this engine's published top-of-book snapshot. Called on the cluster/writer thread
     * after each command. Implementations whose {@link #collectTopLevels} reader walks a structure
     * that mutates concurrently (e.g. the array-backed tree) publish a stable snapshot here for the
     * market-data flush thread to read; implementations with a positionally-stable book (the
     * preallocated direct-index book) may leave this a no-op.
     */
    void publishTopOfBook();

    /**
     * Force one publish of the top of book past any dirty gate. Called once on the
     * cluster thread right after a snapshot restore, after the book version was raised to the snapshot
     * position, so the market-data flush thread sees the restored levels with a positive version
     * before the market's first command. Egress only: neither the version nor the published top is in
     * the snapshot or the log. The default is empty, which is right for an implementation whose flush
     * thread reads the live book (the direct-index book).
     */
    default void republishTopOfBook() {
        // intentionally empty
    }

    /** Collect the top N levels of both books into the pre-allocated top-* buffers. */
    void collectTopLevels(int maxLevels);

    int getTopBidCount();
    int getTopAskCount();
    long[] getTopBidPrices();
    long[] getTopBidQuantities();
    int[] getTopBidOrderCounts();
    long[] getTopAskPrices();
    long[] getTopAskQuantities();
    int[] getTopAskOrderCounts();
    long getCollectedBidVersion();
    long getCollectedAskVersion();
    long getCollectedVersion();

    // ==================== Book version (market-data chain) ====================

    /**
     * Set the single monotonic per-book version. Written on the cluster/writer thread before each
     * mutating command, derived from the Aeron log position ({@code max(current+1, logPosition)}),
     * so it is deterministic across replicas and never regresses across restarts or failovers.
     * Published together with the top-of-book snapshot; chains market-data snapshots and deltas
     * for client-side stitching (a client can buffer deltas, fetch a snapshot, and replay the
     * deltas whose {@code fromVersion} continues the snapshot's version).
     *
     * <p>The version is in the snapshot (the time trailer's book clocks), so a restored node and a node that
     * ran through the log hold the same version for every market: the log position of the market's last
     * command (0 for a market never touched).</p>
     */
    void setBookVersion(long version);

    /** Current book version (writer thread). */
    long getBookVersion();

    /** Book version captured by the last {@link #collectTopLevels} (flush thread). */
    long getCollectedBookVersion();

    /**
     * Writer thread: the cluster time of the book, stamped with its version. It is the engine's clamped log time
     * of the command that set the version, deterministic across replicas exactly as the version is, and
     * published with the top of book (BookSnapshot and BookDelta {@code clusterTimeUs}). In the snapshot with the
     * version (the time trailer's book clocks).
     */
    void setBookTime(long clusterTime);

    /** Current book cluster time (writer thread). */
    long getBookTime();

    /** Book cluster time captured by the last {@link #collectTopLevels} together with the version (flush thread). */
    long getCollectedBookTime();

    // ==================== Snapshot ====================

    /** All resting bid orders as flat [orderId, userId, price, qty] 4-tuples. */
    long[] getBidOrders();

    /** All resting ask orders as flat [orderId, userId, price, qty] 4-tuples. */
    long[] getAskOrders();

    /**
     * Clear both books and restore from snapshot 4-tuples.
     *
     * @return number of orders that could not be restored (loud state loss; callers must report).
     */
    int restoreFromSnapshot(long[] bidOrders, long[] askOrders);

    /** Clear all state in both books. */
    void clear();
}

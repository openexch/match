// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

/**
 * A per-market matching engine: holds a bid book and an ask book, matches incoming
 * orders against the opposing book, and exposes match results, top-of-book market
 * data, and snapshot serialization.
 *
 * <p>{@link ArrayMatchingEngine} is the one implementation of the engine. The interface is the
 * seam the tests use: a second, independent book (test code only) runs the same logs, and the
 * journal and the book state must be the same.
 *
 * <p><b>Threading:</b> all order-processing and snapshot methods run on the single
 * cluster/matching thread, {@link #top} included. Only the side versions are read by another
 * one: the market data publisher sees by them that a book changed.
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

    // ==================== Fill of the book (metrics) ====================

    /** Publish the resting orders of the fuller side for {@link #fullerSideOrders}. The writer (cluster) thread only. */
    void publishFullerSide();

    /** Resting orders of the fuller side at the last {@link #publishFullerSide}. Any thread. */
    int fullerSideOrders();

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

    /**
     * Monotonic version of the bid book, bumped on every modification (cross-thread change detection). It counts from the
     * start of this process, so it differs between members and goes into no frame; {@link #getBookVersion} does.
     */
    long getBidVersion();

    /** As {@link #getBidVersion}, of the ask book. */
    long getAskVersion();

    // ==================== Top-N market data ====================

    /**
     * Copy the best levels of both sides, with their versions and time. The writer (cluster) thread only, between two
     * commands.
     */
    void top(TopOfBook into);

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

    /**
     * Writer thread: the cluster time of the book, stamped with its version. It is the engine's clamped log time
     * of the command that set the version, deterministic across replicas exactly as the version is, and
     * published with the top of book (BookSnapshot and BookDelta {@code clusterTimeUs}). In the snapshot with the
     * version (the time trailer's book clocks).
     */
    void setBookTime(long clusterTime);

    /** Current book cluster time (writer thread). */
    long getBookTime();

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

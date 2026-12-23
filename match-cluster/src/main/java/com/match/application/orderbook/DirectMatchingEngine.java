// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import com.match.domain.FixedPoint;

/**
 * Ultra-low latency matching engine using direct array access.
 * ZERO allocations in hot path - all results written to pre-allocated arrays.
 *
 * Achieves sub-microsecond matching for typical orders.
 */
public class DirectMatchingEngine implements MatchingEngine {

    // Match result storage - pre-allocated.
    // Prod cap on matches generated per command: bounds per-command work on the single consensus
    // thread. A hardcoded deterministic constant, NEVER an env var — a divergent cap between replicas
    // would fork the state machine. Tests inject a small cap via the package-private constructor.
    public static final int MAX_MATCHES_PER_ORDER = 10_000; // public since EngineConfig: the adopt cross-check compares it as the node-effective cap
    private static final int MATCH_FIELDS = 5; // makerOrderId, makerUserId, price, quantity, makerFilled

    // Effective per-order match cap (defaults to MAX_MATCHES_PER_ORDER; test-injectable).
    private final int maxMatchesPerOrder;

    // Match data: [makerOrderId, makerUserId, price, quantity] per match
    private final long[] matchResults;
    private int matchCount;

    // Taker state
    private long takerRemainingQty;
    private long takerRemainingBudget; // For market buy orders

    // Loud-limits: reason the taker remainder failed to rest on the book
    // (OrderRejectReason.NONE when rested successfully or fully filled)
    private int lastRestRejectReason = OrderRejectReason.NONE;

    // match#93: set when the per-order match cap fired mid-sweep with crossing liquidity still
    // remaining (i.e. the taker was terminated at the cap). Reset at the start of each order.
    private boolean matchLimitReached;

    // Order books (bid and ask sides)
    private final DirectIndexOrderBook askBook;
    private final DirectIndexOrderBook bidBook;

    /**
     * Create matching engine for a price range.
     *
     * @param basePrice Minimum price (fixed-point)
     * @param maxPrice  Maximum price (fixed-point)
     * @param tickSize  Price increment (fixed-point)
     */
    public DirectMatchingEngine(long basePrice, long maxPrice, long tickSize) {
        this(basePrice, maxPrice, tickSize, MAX_MATCHES_PER_ORDER);
    }

    /**
     * Test seam: construct with an explicit per-order match cap so the cap-termination path
     * (match#93) can be exercised with a handful of orders instead of 10k+. Production always
     * uses the public constructor (prod cap).
     */
    DirectMatchingEngine(long basePrice, long maxPrice, long tickSize, int maxMatchesPerOrder) {
        this.askBook = new DirectIndexOrderBook(basePrice, maxPrice, tickSize, true);  // ascending
        this.bidBook = new DirectIndexOrderBook(basePrice, maxPrice, tickSize, false); // descending
        this.maxMatchesPerOrder = maxMatchesPerOrder;
        this.matchResults = new long[maxMatchesPerOrder * MATCH_FIELDS]; // 4 fields per match
    }

    /**
     * Slice C (EngineConfig): construct with BOTH caps explicit. Only config-mode engines use
     * this, passing the LOG-REPLICATED {@code maxMatchesPerOrder} / {@code maxOrdersPerLevel}
     * from EngineConfig — replicated via the cluster log, so identical on every replica (the
     * determinism argument that forbids env-derived caps does not apply to logged ones). Every
     * legacy caller goes through the public 3-arg constructor, which pins the compiled-in
     * {@link #MAX_MATCHES_PER_ORDER} and {@link DirectIndexOrderBook#DEFAULT_MAX_ORDERS_PER_LEVEL}
     * — bit-for-bit today's engine.
     */
    public DirectMatchingEngine(long basePrice, long maxPrice, long tickSize,
                                int maxMatchesPerOrder, int maxOrdersPerLevel) {
        this.askBook = new DirectIndexOrderBook(basePrice, maxPrice, tickSize, true, maxOrdersPerLevel);
        this.bidBook = new DirectIndexOrderBook(basePrice, maxPrice, tickSize, false, maxOrdersPerLevel);
        this.maxMatchesPerOrder = maxMatchesPerOrder;
        this.matchResults = new long[maxMatchesPerOrder * MATCH_FIELDS];
    }

    /**
     * Process a limit order. Returns number of matches.
     * ZERO allocations.
     *
     * @param orderId    Order ID
     * @param userId     User ID
     * @param isBuy      true for buy, false for sell
     * @param price      Limit price (fixed-point)
     * @param quantity   Order quantity (fixed-point)
     * @return Number of matches (access via getMatch* methods)
     */
    /**
     * Validate a limit price against this engine's book geometry.
     * Both books share geometry, so one check covers both sides.
     *
     * @return OrderRejectReason.NONE if valid, otherwise the reject reason
     */
    public int validateLimitPrice(long price) {
        return askBook.validatePrice(price);
    }

    /**
     * Reason the most recent processLimitOrder failed to rest its remainder
     * on the book. OrderRejectReason.NONE means rested or fully filled.
     */
    public int getLastRestRejectReason() {
        return lastRestRejectReason;
    }

    public boolean wasMatchLimitReached() {
        return matchLimitReached;
    }

    public int processLimitOrder(long orderId, long userId, boolean isBuy, long price, long quantity) {
        sweepLimit(isBuy, price, quantity);

        if (takerRemainingQty > 0) {
            if (matchLimitReached) {
                // match#93: the cap truncated the sweep with crossing liquidity still on the book.
                // Resting the remainder would cross the book (a bid above unreached asks). Surface it
                // through the existing rest-reject path so Engine publishes a terminal CANCELLED with
                // the true filled quantity — never a resting, crossed remainder.
                lastRestRejectReason = OrderRejectReason.MATCH_LIMIT;
            } else if (lastRestRejectReason == OrderRejectReason.NONE) {
                lastRestRejectReason = addOrderNoMatch(orderId, userId, isBuy, price, takerRemainingQty);
            }
        }

        return matchCount;
    }

    /** The sweep of {@link #processLimitOrder}, then no rest. */
    public int processLimitOrderNoRest(long orderId, long userId, boolean isBuy, long price, long quantity) {
        sweepLimit(isBuy, price, quantity);
        if (takerRemainingQty > 0 && lastRestRejectReason == OrderRejectReason.NONE) {
            lastRestRejectReason = matchLimitReached ? OrderRejectReason.MATCH_LIMIT : OrderRejectReason.IOC_REMAINDER;
        }
        return matchCount;
    }

    /** The limit sweep shared by {@link #processLimitOrder} and {@link #processLimitOrderNoRest}. */
    private void sweepLimit(boolean isBuy, long price, long quantity) {
        matchCount = 0;
        takerRemainingQty = quantity;
        lastRestRejectReason = OrderRejectReason.NONE;
        matchLimitReached = false;

        DirectIndexOrderBook makerBook = isBuy ? askBook : bidBook;

        // Match against opposing book
        if (!makerBook.isEmpty()) {
            int priceIdx = makerBook.getBestPriceIndex();

            while (priceIdx >= 0 && takerRemainingQty > 0) {
                long levelPrice = makerBook.getBasePrice() +
                    (long) priceIdx * makerBook.getTickSize();

                // Check price compatibility
                if (isBuy && levelPrice > price) break;
                if (!isBuy && levelPrice < price) break;

                // Match at this level
                matchAtLevel(makerBook, priceIdx, levelPrice);
                if (matchLimitReached || lastRestRejectReason != OrderRejectReason.NONE) break;

                // Move to next level
                priceIdx = makerBook.nextPriceIndex(priceIdx);
            }
        }
    }

    /**
     * The FOK pre-walk. Navigation through the pure
     * getBestPriceIndex / nextPriceIndex; within a level the chain is read through the pure slot
     * accessors, NEVER getHeadOrder* (they advance the head and free tombstone slots). The per-level
     * walk is the exact acc3fe3 bound of compactLevel / getActiveOrders: at most maxOrdersPerLevel
     * nodes ({@code guard = maxOrdersPerLevel + 1; --guard > 0}), so a full level is walked to its
     * last order; tombstones (quantity 0) are skipped and the level stops after its live count.
     */
    public boolean canFillCompletely(boolean isBuy, long price, long quantity) {
        long need = quantity;
        if (need <= 0) return true;
        final DirectIndexOrderBook makerBook = isBuy ? askBook : bidBook;
        if (makerBook.isEmpty()) return false;
        final int maxOrdersPerLevel = makerBook.getMaxOrdersPerLevel();
        int makers = 0;
        int priceIdx = makerBook.getBestPriceIndex();
        while (priceIdx >= 0) {
            final long levelPrice = makerBook.getBasePrice() + (long) priceIdx * makerBook.getTickSize();
            if (isBuy ? levelPrice > price : levelPrice < price) return false;
            final int live = makerBook.getOrderCount(priceIdx);
            int seen = 0;
            int slot = makerBook.levelHeadSlot(priceIdx);
            int guard = maxOrdersPerLevel + 1;
            while (seen < live && slot >= 0 && slot < maxOrdersPerLevel && --guard > 0) {
                final long qty = makerBook.slotQuantity(priceIdx, slot);
                if (qty > 0) {
                    if (makers == maxMatchesPerOrder) return false;
                    makers++;
                    seen++;
                    if (!QuoteFloor.canExecute(levelPrice, qty, Math.min(need, qty))) return false;
                    need -= qty;
                    if (need <= 0) return true;
                }
                slot = makerBook.slotNext(priceIdx, slot);
            }
            priceIdx = makerBook.nextPriceIndex(priceIdx);
        }
        return false;
    }

    /**
     * Process a market order. Returns number of matches.
     * ZERO allocations.
     *
     * @param orderId    Order ID
     * @param userId     User ID
     * @param isBuy      true for buy (uses budget and quantity), false for sell (uses quantity)
     * @param worstPrice The worst level the order may take (a buy none above it, a sell none below it)
     * @param quantity   Quantity (bounds a buy too)
     * @param budget     Budget for buy (fixed-point), ignored for sell
     * @return Number of matches
     */
    public int processMarketOrder(long orderId, long userId, boolean isBuy, long worstPrice, long quantity, long budget) {
        matchCount = 0;
        matchLimitReached = false;
        lastRestRejectReason = OrderRejectReason.NONE;
        takerRemainingQty = quantity;
        takerRemainingBudget = isBuy ? budget : 0;

        DirectIndexOrderBook makerBook = isBuy ? askBook : bidBook;

        if (makerBook.isEmpty()) {
            return 0;
        }

        if (isBuy) {
            // Market buy - spend budget
            // The quantity bounds the buy; the engine admits a market buy only with quantity > 0,
            // so a buy without one matches nothing.
            if (quantity <= 0) {
                return 0;
            }
            int priceIdx = makerBook.getBestPriceIndex();

            while (priceIdx >= 0 && takerRemainingBudget > 0 && takerRemainingQty > 0) {
                long levelPrice = makerBook.getBasePrice() +
                    (long) priceIdx * makerBook.getTickSize();
                if (beyond(true, levelPrice, worstPrice)) break;

                matchMarketBuyAtLevel(makerBook, priceIdx, levelPrice);
                if (matchLimitReached || lastRestRejectReason != OrderRejectReason.NONE) break;
                priceIdx = makerBook.nextPriceIndex(priceIdx);
            }
        } else {
            // Market sell - sell quantity
            int priceIdx = makerBook.getBestPriceIndex();

            while (priceIdx >= 0 && takerRemainingQty > 0) {
                long levelPrice = makerBook.getBasePrice() +
                    (long) priceIdx * makerBook.getTickSize();
                if (beyond(false, levelPrice, worstPrice)) break;

                matchAtLevel(makerBook, priceIdx, levelPrice);
                if (matchLimitReached || lastRestRejectReason != OrderRejectReason.NONE) break;
                priceIdx = makerBook.nextPriceIndex(priceIdx);
            }
        }

        // Nothing left on this side is inside the worst price: the bound ended the sweep, not the budget.
        if (takerRemainingQty > 0 && !matchLimitReached && lastRestRejectReason == OrderRejectReason.NONE
                && !makerBook.isEmpty() && beyond(isBuy, makerBook.getBestPrice(), worstPrice)) {
            lastRestRejectReason = OrderRejectReason.PROTECTION_PRICE;
        }
        return matchCount;
    }

    /** Is {@code levelPrice} worse for the taker than {@code worstPrice}? */
    private static boolean beyond(boolean isBuy, long levelPrice, long worstPrice) {
        return isBuy ? levelPrice > worstPrice : levelPrice < worstPrice;
    }

    /**
     * Match taker against all orders at a price level
     */
    private void matchAtLevel(DirectIndexOrderBook book, int priceIdx, long price) {
        while (takerRemainingQty > 0 && book.getOrderCount(priceIdx) > 0) {
            // Stop matching if limit reached to prevent unbounded execution
            if (matchCount >= maxMatchesPerOrder) {
                // match#93: cap fired with crossing liquidity still here (loop guard proved
                // takerRemainingQty>0 and an order at this level). Flag it so the caller terminates
                // the taker at the cap instead of resting a crossed remainder.
                matchLimitReached = true;
                System.err.println("WARNING: Match limit reached (" + maxMatchesPerOrder
                    + ") for order. Remaining qty: " + takerRemainingQty);
                return;
            }

            long makerOrderId = book.getHeadOrderId(priceIdx);
            if (makerOrderId < 0) break;

            long makerUserId = book.getHeadOrderUserId(priceIdx);
            long makerQty = book.getHeadOrderQuantity(priceIdx);
            long matchQty = Math.min(takerRemainingQty, makerQty);

            if (matchQty <= 0) break;
            if (!QuoteFloor.canExecute(price, makerQty, matchQty)) {
                lastRestRejectReason = OrderRejectReason.ZERO_QUOTE;
                return;
            }

            // Record match
            int idx = matchCount * MATCH_FIELDS;
            matchResults[idx] = makerOrderId;
            matchResults[idx + 1] = makerUserId;
            matchResults[idx + 2] = price;
            matchResults[idx + 3] = matchQty;
            matchResults[idx + 4] = (matchQty == makerQty) ? 1 : 0;
            matchCount++;

            // Update quantities
            takerRemainingQty -= matchQty;
            book.reduceOrderQuantity(makerOrderId, matchQty);
        }
    }

    /**
     * Match market buy at a price level (budget-based)
     */
    private void matchMarketBuyAtLevel(DirectIndexOrderBook book, int priceIdx, long price) {
        // The cap check below is reached only while quantity remains.
        while (takerRemainingBudget > 0 && takerRemainingQty > 0 && book.getOrderCount(priceIdx) > 0) {
            // Stop matching if limit reached to prevent unbounded execution
            if (matchCount >= maxMatchesPerOrder) {
                // match#93: cap fired mid-sweep with crossing liquidity still here — terminate at cap.
                matchLimitReached = true;
                System.err.println("WARNING: Match limit reached (" + maxMatchesPerOrder
                    + ") for market buy order. Remaining budget: " + takerRemainingBudget);
                return;
            }

            long makerOrderId = book.getHeadOrderId(priceIdx);
            if (makerOrderId < 0) break;

            long makerUserId = book.getHeadOrderUserId(priceIdx);
            long makerQty = book.getHeadOrderQuantity(priceIdx);

            // Calculate max we can buy with remaining budget. The quotient can
            // exceed a representable quantity for pathological budget-to-price
            // ratios; stop matching deterministically rather than throw mid-match.
            long maxBuyQty;
            try {
                maxBuyQty = FixedPoint.divide(takerRemainingBudget, price);
            } catch (ArithmeticException e) {
                takerRemainingBudget = 0;
                break;
            }
            long matchQty = Math.min(maxBuyQty, makerQty);
            matchQty = Math.min(matchQty, takerRemainingQty);

            if (matchQty <= 0) break;
            if (!QuoteFloor.canExecute(price, makerQty, matchQty)) {
                lastRestRejectReason = OrderRejectReason.ZERO_QUOTE;
                return;
            }

            // Cannot overflow: matchQty <= trunc(budget/price) so cost <= budget.
            long cost = FixedPoint.multiply(matchQty, price);

            // Record match
            int idx = matchCount * MATCH_FIELDS;
            matchResults[idx] = makerOrderId;
            matchResults[idx + 1] = makerUserId;
            matchResults[idx + 2] = price;
            matchResults[idx + 3] = matchQty;
            matchResults[idx + 4] = (matchQty == makerQty) ? 1 : 0;
            matchCount++;

            // Update
            takerRemainingBudget -= cost;
            takerRemainingQty -= matchQty;
            book.reduceOrderQuantity(makerOrderId, matchQty);
        }
    }

    /**
     * Cancel an order. O(1)
     */
    public boolean cancelOrder(long orderId, boolean isBuy) {
        DirectIndexOrderBook book = isBuy ? bidBook : askBook;
        return book.cancelOrder(orderId);
    }

    @Override
    public long restingUserId(long orderId, boolean isBuy) {
        return (isBuy ? bidBook : askBook).restingUserId(orderId);
    }

    @Override
    public long restingRemaining(long orderId, boolean isBuy) {
        return (isBuy ? bidBook : askBook).restingRemaining(orderId);
    }

    /**
     * Add order directly (no matching). O(1)
     *
     * @return OrderRejectReason.NONE on success, otherwise the reject reason
     */
    public int addOrderNoMatch(long orderId, long userId, boolean isBuy, long price, long quantity) {
        if (!QuoteFloor.hasQuote(price, quantity)) return OrderRejectReason.ZERO_QUOTE;
        DirectIndexOrderBook book = isBuy ? bidBook : askBook;
        return book.addOrder(orderId, userId, price, quantity);
    }

    // ==================== Match Result Access ====================

    public int getMatchCount() {
        return matchCount;
    }

    public long getMatchMakerOrderId(int matchIndex) {
        return matchResults[matchIndex * MATCH_FIELDS];
    }

    public long getMatchMakerUserId(int matchIndex) {
        return matchResults[matchIndex * MATCH_FIELDS + 1];
    }

    public long getMatchPrice(int matchIndex) {
        return matchResults[matchIndex * MATCH_FIELDS + 2];
    }

    public long getMatchQuantity(int matchIndex) {
        return matchResults[matchIndex * MATCH_FIELDS + 3];
    }

    public boolean isMatchMakerFilled(int matchIndex) {
        return matchResults[matchIndex * MATCH_FIELDS + 4] == 1;
    }

    public long getTakerRemainingQuantity() {
        return takerRemainingQty;
    }

    public long getTakerRemainingBudget() {
        return takerRemainingBudget;
    }

    // ==================== Book Access ====================

    public DirectIndexOrderBook getAskBook() {
        return askBook;
    }

    public DirectIndexOrderBook getBidBook() {
        return bidBook;
    }

    public long getBestAsk() {
        return askBook.getBestPrice();
    }

    public long getBestBid() {
        return bidBook.getBestPrice();
    }

    /** Monotonic version of the bid book (memory barrier for cross-thread readers). */
    public long getBidVersion() {
        return bidBook.getVersion();
    }

    /** Monotonic version of the ask book (memory barrier for cross-thread readers). */
    public long getAskVersion() {
        return askBook.getVersion();
    }

    public boolean isAskEmpty() {
        return askBook.isEmpty();
    }

    public boolean isBidEmpty() {
        return bidBook.isEmpty();
    }

    // ==================== Top N Levels for Publishing ====================

    // Pre-allocated arrays for top N levels (avoid allocations)
    private static final int MAX_PUBLISH_LEVELS = 20;
    private final long[] topBidPrices = new long[MAX_PUBLISH_LEVELS];
    private final long[] topBidQuantities = new long[MAX_PUBLISH_LEVELS];
    private final int[] topBidOrderCounts = new int[MAX_PUBLISH_LEVELS];
    private final long[] topAskPrices = new long[MAX_PUBLISH_LEVELS];
    private final long[] topAskQuantities = new long[MAX_PUBLISH_LEVELS];
    private final int[] topAskOrderCounts = new int[MAX_PUBLISH_LEVELS];
    private volatile int topBidCount;
    private volatile int topAskCount;

    // Version tracking for collected data - stores version at collection time
    private volatile long collectedBidVersion;
    private volatile long collectedAskVersion;
    private volatile long collectedBookVersion;
    private volatile long collectedBookTime;

    // Single monotonic per-book version (writer thread; see MatchingEngine.setBookVersion).
    // volatile: the direct engine has no writer-published snapshot, so the flush thread
    // reads it directly under snapshotLock.
    private volatile long bookVersion;
    // The cluster time stamped with the version (writer thread; read under snapshotLock like the version).
    private volatile long bookTime;

    // Lock for atomic snapshot collection and reading
    // Ensures collectTopLevels and subsequent getters see consistent state
    private final Object snapshotLock = new Object();

    /**
     * Collect top N price levels from both books.
     * ZERO allocations - uses pre-allocated arrays.
     * Synchronized to ensure atomic collection for cross-thread readers.
     *
     * @param maxLevels Maximum levels to collect (up to 20)
     */
    /**
     * No-op: the preallocated direct-index book is positionally stable, so the flush thread reads
     * it safely in {@link #collectTopLevels} without a writer-published snapshot.
     */
    public void publishTopOfBook() {
        // intentionally empty
    }

    /**
     * Empty. The flush thread reads the live book and the live book version here, so the codec's
     * restore of the book version and time is all a restored direct book needs.
     */
    @Override
    public void republishTopOfBook() {
        // intentionally empty
    }

    public void collectTopLevels(int maxLevels) {
        synchronized (snapshotLock) {
            int levels = Math.min(maxLevels, MAX_PUBLISH_LEVELS);

            // Read version FIRST to establish memory barrier (acquires latest values)
            // Store versions for later use - this prevents compiler from optimizing away the reads
            collectedBidVersion = bidBook.getVersion();
            collectedAskVersion = askBook.getVersion();
            collectedBookVersion = bookVersion;
            collectedBookTime = bookTime;

            // Collect top bids (descending price order)
            topBidCount = 0;
            if (!bidBook.isEmpty()) {
                int priceIdx = bidBook.getBestPriceIndex();
                while (priceIdx >= 0 && topBidCount < levels) {
                    long price = bidBook.getBasePrice() + (long) priceIdx * bidBook.getTickSize();
                    long qty = bidBook.getTotalQuantity(priceIdx);
                    int orderCount = bidBook.getOrderCount(priceIdx);

                    if (qty > 0) {
                        topBidPrices[topBidCount] = price;
                        topBidQuantities[topBidCount] = qty;
                        topBidOrderCounts[topBidCount] = orderCount;
                        topBidCount++;
                    }

                    priceIdx = bidBook.nextPriceIndex(priceIdx);
                }
            }

            // Collect top asks (ascending price order)
            topAskCount = 0;
            if (!askBook.isEmpty()) {
                int priceIdx = askBook.getBestPriceIndex();
                while (priceIdx >= 0 && topAskCount < levels) {
                    long price = askBook.getBasePrice() + (long) priceIdx * askBook.getTickSize();
                    long qty = askBook.getTotalQuantity(priceIdx);
                    int orderCount = askBook.getOrderCount(priceIdx);

                    if (qty > 0) {
                        topAskPrices[topAskCount] = price;
                        topAskQuantities[topAskCount] = qty;
                        topAskOrderCounts[topAskCount] = orderCount;
                        topAskCount++;
                    }

                    priceIdx = askBook.nextPriceIndex(priceIdx);
                }
            }
        }
    }

    // Accessors for collected top levels
    public int getTopBidCount() { return topBidCount; }
    public int getTopAskCount() { return topAskCount; }
    public long[] getTopBidPrices() { return topBidPrices; }
    public long[] getTopBidQuantities() { return topBidQuantities; }
    public int[] getTopBidOrderCounts() { return topBidOrderCounts; }
    public long[] getTopAskPrices() { return topAskPrices; }
    public long[] getTopAskQuantities() { return topAskQuantities; }
    public int[] getTopAskOrderCounts() { return topAskOrderCounts; }
    public long getCollectedBidVersion() { return collectedBidVersion; }
    public long getCollectedAskVersion() { return collectedAskVersion; }
    public long getCollectedVersion() { return Math.max(collectedBidVersion, collectedAskVersion); }
    public void setBookVersion(long version) { this.bookVersion = version; }
    public long getBookVersion() { return bookVersion; }
    public long getCollectedBookVersion() { return collectedBookVersion; }
    public void setBookTime(long clusterTime) { this.bookTime = clusterTime; }
    public long getBookTime() { return bookTime; }
    public long getCollectedBookTime() { return collectedBookTime; }

    // ==================== Snapshot Support ====================

    /**
     * Get all bid orders for snapshot
     */
    public long[] getBidOrders() {
        return bidBook.getActiveOrders();
    }

    /**
     * Get all ask orders for snapshot
     */
    public long[] getAskOrders() {
        return askBook.getActiveOrders();
    }

    /**
     * Clear and restore state from snapshot.
     *
     * @return number of orders that could not be restored (e.g. geometry
     *         changed between snapshot and restore). Loud-limits principle:
     *         callers must check and report this — dropped orders are state loss.
     */
    public int restoreFromSnapshot(long[] bidOrders, long[] askOrders) {
        bidBook.clear();
        askBook.clear();

        int rejected = 0;

        // Restore bid orders (4 fields each: orderId, userId, price, qty)
        for (int i = 0; i < bidOrders.length; i += 4) {
            int result = addOrderNoMatch(bidOrders[i], bidOrders[i + 1], true, bidOrders[i + 2], bidOrders[i + 3]);
            if (result != OrderRejectReason.NONE) {
                rejected++;
                System.err.println("ERROR: Snapshot restore dropped bid order " + bidOrders[i]
                    + " price=" + bidOrders[i + 2] + " reason=" + OrderRejectReason.describe(result));
            }
        }

        // Restore ask orders
        for (int i = 0; i < askOrders.length; i += 4) {
            int result = addOrderNoMatch(askOrders[i], askOrders[i + 1], false, askOrders[i + 2], askOrders[i + 3]);
            if (result != OrderRejectReason.NONE) {
                rejected++;
                System.err.println("ERROR: Snapshot restore dropped ask order " + askOrders[i]
                    + " price=" + askOrders[i + 2] + " reason=" + OrderRejectReason.describe(result));
            }
        }

        return rejected;
    }

    /**
     * Clear all state
     */
    public void clear() {
        bidBook.clear();
        askBook.clear();
        matchCount = 0;
    }
}

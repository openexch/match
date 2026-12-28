// SPDX-License-Identifier: Apache-2.0
package com.match.application.orderbook;

import com.match.domain.FixedPoint;


/**
 * Array-backed matching engine: holds a bid and an ask {@link ArrayOrderBook} and matches against
 * the opposing side.
 *
 * <p>A level is a node id, and its price comes from the node ({@link ArrayOrderBook#getLevelPrice}).
 * The sweep navigates by price value ({@link ArrayOrderBook#nextLevel}),
 * so it is robust even when a fully-consumed level is deleted from the tree mid-match.
 *
 * <p><b>Zero hot-path allocation.</b> Match results are written into a preallocated array.
 *
 * <p><b>One thread.</b> The book is a tree that changes its shape, so nothing but the writer (cluster) thread may walk
 * it, {@link #top} included. Price validity is enforced by {@link PriceRules} (re-homed from the book).
 */
public final class ArrayMatchingEngine implements MatchingEngine {

    private static final int NIL = 0;

    // Prod cap on matches generated per command: bounds per-command work on the single consensus
    // thread. A hardcoded deterministic constant, NEVER an env var — a divergent cap between replicas
    // would fork the state machine. Tests inject a small cap via the package-private constructor.
    public static final int MAX_MATCHES_PER_ORDER = 10_000; // public since EngineConfig: the adopt cross-check compares it as the node-effective cap
    private static final int MATCH_FIELDS = 5; // makerOrderId, makerUserId, price, quantity, makerFilled

    private final ArrayOrderBook askBook;
    private final ArrayOrderBook bidBook;
    private final PriceRules priceRules;

    // Effective per-order match cap (defaults to MAX_MATCHES_PER_ORDER; test-injectable).
    private final int maxMatchesPerOrder;

    // Match output (preallocated; written on the matching thread)
    private final long[] matchResults;
    private int matchCount;

    // Taker progress
    private long takerRemainingQty;
    private long takerRemainingBudget;
    private int lastRestRejectReason = OrderRejectReason.NONE;

    // match#93: set when the per-order match cap fired mid-sweep with crossing liquidity still
    // remaining (i.e. the taker was terminated at the cap). Reset at the start of each order.
    private boolean matchLimitReached;

    public ArrayMatchingEngine(long basePrice, long maxPrice, long tickSize, int capacity) {
        this(basePrice, maxPrice, tickSize, capacity, MAX_MATCHES_PER_ORDER);
    }

    /**
     * Construct with an explicit per-order match cap. Two callers: tests exercising the
     * cap-termination path (match#93) with a handful of orders instead of 10k+, and — since
     * EngineConfig — config-mode engines passing the LOG-REPLICATED cap from EngineConfig (replicated
     * via the cluster log, so identical on every replica; the determinism argument that forbids
     * env-derived caps does not apply to logged ones). Legacy (env-mode) engines always go
     * through the 4-arg constructor above, which pins the compiled-in prod cap.
     */
    public ArrayMatchingEngine(long basePrice, long maxPrice, long tickSize, int capacity, int maxMatchesPerOrder) {
        this.askBook = new ArrayOrderBook(true, capacity);   // ascending: lowest ask is best
        this.bidBook = new ArrayOrderBook(false, capacity);  // descending: highest bid is best
        this.priceRules = new PriceRules(basePrice, maxPrice, tickSize);
        this.maxMatchesPerOrder = maxMatchesPerOrder;
        this.matchResults = new long[maxMatchesPerOrder * MATCH_FIELDS];
    }

    public PriceRules getPriceRules() {
        return priceRules;
    }

    // ==================== Validation ====================

    public int validateLimitPrice(long price) {
        return priceRules.validate(price);
    }

    public int getLastRestRejectReason() {
        return lastRestRejectReason;
    }

    public boolean wasMatchLimitReached() {
        return matchLimitReached;
    }

    // ==================== Order processing ====================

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

        ArrayOrderBook makerBook = isBuy ? askBook : bidBook;

        if (!makerBook.isEmpty()) {
            int node = makerBook.getBestLevel();
            while (node != NIL && takerRemainingQty > 0) {
                long levelPrice = makerBook.getLevelPrice(node);
                // Price compatibility: buy crosses asks <= price; sell crosses bids >= price.
                if (isBuy ? levelPrice > price : levelPrice < price) break;
                matchAtLevel(makerBook, node, levelPrice);
                if (matchLimitReached || lastRestRejectReason != OrderRejectReason.NONE) break;
                node = makerBook.nextLevel(levelPrice);
            }
        }
    }

    /**
     * The FOK pre-walk. The crossing makers in sweep order (levels
     * best-first with the sweep's break rule, FIFO within a level, every chained slot is live on the
     * array book), at most {@code maxMatchesPerOrder} of them: true at the first maker whose
     * cumulative quantity reaches {@code quantity}, false when it would take maker cap + 1 or the
     * crossing makers run out. Pure reads only.
     */
    public boolean canFillCompletely(boolean isBuy, long price, long quantity) {
        long need = quantity;
        if (need <= 0) return true;
        final ArrayOrderBook makerBook = isBuy ? askBook : bidBook;
        int makers = 0;
        int node = makerBook.getBestLevel();
        while (node != NIL) {
            final long levelPrice = makerBook.getLevelPrice(node);
            if (isBuy ? levelPrice > price : levelPrice < price) return false;
            int slot = makerBook.levelHeadSlot(node);
            while (slot != -1) {
                if (makers == maxMatchesPerOrder) return false;
                makers++;
                final long qty = makerBook.slotQuantity(slot);
                if (!QuoteFloor.canExecute(levelPrice, qty, Math.min(need, qty))) return false;
                need -= qty;
                if (need <= 0) return true;
                slot = makerBook.slotNext(slot);
            }
            node = makerBook.nextLevel(levelPrice);
        }
        return false;
    }

    public int processMarketOrder(long orderId, long userId, boolean isBuy, long worstPrice, long quantity, long budget) {
        matchCount = 0;
        matchLimitReached = false;
        lastRestRejectReason = OrderRejectReason.NONE;
        takerRemainingQty = quantity;
        takerRemainingBudget = isBuy ? budget : 0;

        ArrayOrderBook makerBook = isBuy ? askBook : bidBook;
        if (makerBook.isEmpty()) {
            return 0;
        }

        if (isBuy) {
            // The quantity bounds the buy; the engine admits a market buy only with quantity > 0,
            // so a buy without one matches nothing.
            if (quantity <= 0) {
                return 0;
            }
            int node = makerBook.getBestLevel();
            while (node != NIL && takerRemainingBudget > 0 && takerRemainingQty > 0) {
                long levelPrice = makerBook.getLevelPrice(node);
                if (beyond(true, levelPrice, worstPrice)) break;
                matchMarketBuyAtLevel(makerBook, node, levelPrice);
                if (matchLimitReached || lastRestRejectReason != OrderRejectReason.NONE) break;
                node = makerBook.nextLevel(levelPrice);
            }
        } else {
            int node = makerBook.getBestLevel();
            while (node != NIL && takerRemainingQty > 0) {
                long levelPrice = makerBook.getLevelPrice(node);
                if (beyond(false, levelPrice, worstPrice)) break;
                matchAtLevel(makerBook, node, levelPrice);
                if (matchLimitReached || lastRestRejectReason != OrderRejectReason.NONE) break;
                node = makerBook.nextLevel(levelPrice);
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

    /** Match the taker (quantity-based) against orders at one level, FIFO. */
    private void matchAtLevel(ArrayOrderBook book, int node, long price) {
        while (takerRemainingQty > 0 && book.getOrderCount(node) > 0) {
            if (matchCount >= maxMatchesPerOrder) {
                // match#93: cap fired with crossing liquidity still here (loop guard proved
                // takerRemainingQty>0 and an order at this level). Flag it so the caller terminates
                // the taker at the cap instead of resting a crossed remainder. No log line: a client can
                // cause this with every order. The Engine counts it.
                matchLimitReached = true;
                return;
            }

            long makerOrderId = book.headOrderId(node);
            if (makerOrderId < 0) break;
            long makerUserId = book.headOrderUserId(node);
            long makerQty = book.headOrderQuantity(node);
            long matchQty = Math.min(takerRemainingQty, makerQty);
            if (matchQty <= 0) break;
            if (!QuoteFloor.canExecute(price, makerQty, matchQty)) {
                lastRestRejectReason = OrderRejectReason.ZERO_QUOTE;
                return;
            }

            int idx = matchCount * MATCH_FIELDS;
            matchResults[idx] = makerOrderId;
            matchResults[idx + 1] = makerUserId;
            matchResults[idx + 2] = price;
            matchResults[idx + 3] = matchQty;
            matchResults[idx + 4] = (matchQty == makerQty) ? 1 : 0;
            matchCount++;

            takerRemainingQty -= matchQty;
            // reduceHead may delete the level (poisoning `node`); stop touching it if so.
            if (book.reduceHead(node, matchQty)) break;
        }
    }

    /** Match a market buy (budget-based) against orders at one level. */
    private void matchMarketBuyAtLevel(ArrayOrderBook book, int node, long price) {
        // The cap check below is reached only while quantity remains.
        while (takerRemainingBudget > 0 && takerRemainingQty > 0 && book.getOrderCount(node) > 0) {
            if (matchCount >= maxMatchesPerOrder) {
                // match#93: cap fired mid-sweep with crossing liquidity still here — terminate at cap.
                matchLimitReached = true;
                return;
            }

            long makerOrderId = book.headOrderId(node);
            if (makerOrderId < 0) break;
            long makerUserId = book.headOrderUserId(node);
            long makerQty = book.headOrderQuantity(node);

            // budget/price can exceed a representable quantity for pathological
            // budget-to-price ratios (> ~92 billion units); stop matching
            // deterministically rather than let the throw escape mid-match.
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

            // Cannot overflow: matchQty <= maxBuyQty = trunc(budget/price), so
            // cost = matchQty * price <= budget <= Long.MAX (multiply is exact
            // since match#30 — the old first-operand guard wrapped here).
            long cost = FixedPoint.multiply(matchQty, price);

            int idx = matchCount * MATCH_FIELDS;
            matchResults[idx] = makerOrderId;
            matchResults[idx + 1] = makerUserId;
            matchResults[idx + 2] = price;
            matchResults[idx + 3] = matchQty;
            matchResults[idx + 4] = (matchQty == makerQty) ? 1 : 0;
            matchCount++;

            takerRemainingBudget -= cost;
            takerRemainingQty -= matchQty;
            if (book.reduceHead(node, matchQty)) break;
        }
    }

    public boolean cancelOrder(long orderId, boolean isBuy) {
        return (isBuy ? bidBook : askBook).cancelOrder(orderId);
    }

    @Override
    public long restingUserId(long orderId, boolean isBuy) {
        return (isBuy ? bidBook : askBook).restingUserId(orderId);
    }

    @Override
    public long restingRemaining(long orderId, boolean isBuy) {
        return (isBuy ? bidBook : askBook).restingRemaining(orderId);
    }

    public int addOrderNoMatch(long orderId, long userId, boolean isBuy, long price, long quantity) {
        if (!QuoteFloor.hasQuote(price, quantity)) return OrderRejectReason.ZERO_QUOTE;
        return (isBuy ? bidBook : askBook).addOrder(orderId, userId, price, quantity);
    }

    // ==================== Match result access ====================

    public int getMatchCount() { return matchCount; }
    public long getMatchMakerOrderId(int i) { return matchResults[i * MATCH_FIELDS]; }
    public long getMatchMakerUserId(int i) { return matchResults[i * MATCH_FIELDS + 1]; }
    public long getMatchPrice(int i) { return matchResults[i * MATCH_FIELDS + 2]; }
    public long getMatchQuantity(int i) { return matchResults[i * MATCH_FIELDS + 3]; }
    public boolean isMatchMakerFilled(int i) { return matchResults[i * MATCH_FIELDS + 4] == 1; }
    public long getTakerRemainingQuantity() { return takerRemainingQty; }
    public long getTakerRemainingBudget() { return takerRemainingBudget; }

    // ==================== Top of book ====================

    public long getBestAsk() { return askBook.getBestPrice(); }
    public long getBestBid() { return bidBook.getBestPrice(); }
    public boolean isAskEmpty() { return askBook.isEmpty(); }
    public boolean isBidEmpty() { return bidBook.isEmpty(); }
    public long getBidVersion() { return bidBook.getVersion(); }
    public long getAskVersion() { return askBook.getVersion(); }

    /** The writer (cluster) thread only: it walks the live book. */
    @Override
    public void top(final TopOfBook into) {
        collectSide(bidBook, into.bids);
        collectSide(askBook, into.asks);
        into.bookVersion = bookVersion;
        into.bookTime = bookTime;
    }

    private static void collectSide(final ArrayOrderBook book, final TopOfBook.Side side) {
        side.clear(book.getVersion());
        int node = book.isEmpty() ? NIL : book.getBestLevel();
        while (node != NIL && !side.isFull()) {
            final long price = book.getLevelPrice(node);
            final long quantity = book.getTotalQuantity(node);
            if (quantity > 0) {
                side.add(price, quantity, book.getOrderCount(node));
            }
            node = book.nextLevel(price);
        }
    }

    // Single monotonic per-book version (see MatchingEngine.setBookVersion) and the cluster time stamped with it.
    private long bookVersion;
    private long bookTime;

    public void setBookVersion(long version) { this.bookVersion = version; }
    public long getBookVersion() { return bookVersion; }
    public void setBookTime(long clusterTime) { this.bookTime = clusterTime; }
    public long getBookTime() { return bookTime; }

    // Node-local, read by no decision: written by the matching thread after a command, read by the scraper.
    private volatile int fullerSideOrders;

    public void publishFullerSide() {
        final int orders = Math.max(bidBook.getOrderCount(), askBook.getOrderCount());
        if (orders != fullerSideOrders) {
            fullerSideOrders = orders;
        }
    }

    public int fullerSideOrders() { return fullerSideOrders; }

    // ==================== Snapshot ====================

    public long[] getBidOrders() { return bidBook.getActiveOrders(); }
    public long[] getAskOrders() { return askBook.getActiveOrders(); }

    /**
     * Clear and restore from snapshot 4-tuples. Each order is re-validated against {@link PriceRules}
     * so a tightened rule set (or a foreign/corrupt price) is loudly dropped and counted.
     */
    public int restoreFromSnapshot(long[] bidOrders, long[] askOrders) {
        bidBook.clear();
        askBook.clear();
        int rejected = 0;
        rejected += restoreSide(bidBook, bidOrders, "bid");
        rejected += restoreSide(askBook, askOrders, "ask");
        return rejected;
    }

    private int restoreSide(ArrayOrderBook book, long[] orders, String side) {
        int rejected = 0;
        for (int i = 0; i < orders.length; i += 4) {
            long price = orders[i + 2];
            int result = priceRules.validate(price);
            if (result == OrderRejectReason.NONE) {
                result = addOrderNoMatch(orders[i], orders[i + 1], book == bidBook, price, orders[i + 3]);
            }
            if (result != OrderRejectReason.NONE) {
                rejected++;
                System.err.println("ERROR: Snapshot restore dropped " + side + " order " + orders[i]
                    + " price=" + price + " reason=" + OrderRejectReason.describe(result));
            }
        }
        return rejected;
    }

    public void clear() {
        bidBook.clear();
        askBook.clear();
        matchCount = 0;
    }

    // ==================== Book access (diagnostics / tests) ====================

    public ArrayOrderBook getAskBook() { return askBook; }
    public ArrayOrderBook getBidBook() { return bidBook; }
}

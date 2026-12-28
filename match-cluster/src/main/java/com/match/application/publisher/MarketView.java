// SPDX-License-Identifier: Apache-2.0
package com.match.application.publisher;

import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.TopOfBook;

/**
 * What the market data publisher sees of one market: the top of its book and its newest trade, as they were together
 * at one moment between two commands.
 *
 * <p>The publisher asks for it and the service thread fills it in, so the order path does no work for market data
 * beyond remembering the newest trade. The fields belong to one thread at a time, and {@code asked} hands them over:
 * the publisher's while it is false, the service thread's while it is true. A half-written view can therefore not be
 * read, and neither thread waits for the other.</p>
 */
public final class MarketView {

    private final int marketId;
    private final MatchingEngine book;

    // Service thread only: the newest trade, 0 before this member applied one. A restart forgets it.
    private long newestTradeId;
    private long newestTradePrice;
    private long newestTradeTimeUs;

    private volatile boolean asked;

    // Handed over by asked.
    private final TopOfBook top = new TopOfBook();
    private long tradeId;
    private long tradePrice;
    private long tradeTimeUs;
    private Throwable failure;

    public MarketView(final int marketId, final MatchingEngine book) {
        this.marketId = marketId;
        this.book = java.util.Objects.requireNonNull(book, "book");
    }

    public int marketId() {
        return marketId;
    }

    // ---- service thread

    /** The market traded. Its book changed with it, which is what the publisher notices. */
    public void traded(final long id, final long price, final long clusterTimeUs) {
        newestTradeId = id;
        newestTradePrice = price;
        newestTradeTimeUs = clusterTimeUs;
    }

    /**
     * Between two commands: fill the view in when it was asked for. Whatever goes wrong here is the publisher's to
     * report ({@link #failure}); it must not reach the thread that matches orders.
     */
    public boolean fill() {
        if (!asked) {
            return false;
        }
        try {
            book.top(top);
            tradeId = newestTradeId;
            tradePrice = newestTradePrice;
            tradeTimeUs = newestTradeTimeUs;
            failure = null;
        } catch (final Throwable t) {
            failure = t;
        }
        asked = false;
        return true;
    }

    // ---- publisher thread

    /** Whether a side of the book changed since the versions given. Any thread. */
    public boolean changedSince(final long bidVersion, final long askVersion) {
        return book.getBidVersion() != bidVersion || book.getAskVersion() != askVersion;
    }

    /** Give the view to the service thread. */
    public void ask() {
        asked = true;
    }

    /** Whether the service thread still has it: nothing below may be read then. */
    public boolean isAsked() {
        return asked;
    }

    /** Why the view could not be filled in, or null: only then the rest is of one moment. */
    public Throwable failure() {
        return failure;
    }

    public TopOfBook top() {
        return top;
    }

    public long tradeId() {
        return tradeId;
    }

    public long tradePrice() {
        return tradePrice;
    }

    public long tradeTimeUs() {
        return tradeTimeUs;
    }
}

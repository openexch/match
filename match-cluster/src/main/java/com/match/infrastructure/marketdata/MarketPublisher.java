// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.engine.RecordedVersions;
import com.match.application.orderbook.MatchingEngine;
import com.match.application.orderbook.TopOfBook;
import com.match.application.publisher.MarketDataAudience;
import com.match.application.publisher.MarketDataAudience.Lead;
import com.match.application.publisher.MarketDataAudience.Reader;
import com.match.application.publisher.MarketDataCounters;
import com.match.application.publisher.MarketView;
import com.match.infrastructure.Logger;
import com.match.infrastructure.generated.BookDeltaEncoder;
import com.match.infrastructure.generated.BookSnapshotEncoder;
import com.match.infrastructure.generated.BookUpdateType;
import com.match.infrastructure.generated.LastTradeEncoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.OrderSide;
import org.agrona.concurrent.HighResolutionClock;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.Arrays;

/**
 * The market data of one market: the top of its book and its newest trade, sent to every reader's own stream. The
 * {@link MarketDataPublisher}'s thread calls it.
 *
 * <p>The leader compares the book with the state it sent last. A reader in step gets a new last trade and the
 * difference (BookDelta). A reader that is not in step gets the whole state (LastTrade, then BookSnapshot): one that is
 * new, one that missed any frame, all of them at the start of a leadership, and all of them every
 * {@link #FULL_INTERVAL_MS}, a market without any order included. So a delta never names a state its reader was not
 * sent, and one reader's trouble changes nothing for another.</p>
 *
 * <p>The trade always goes before the book it changed. A reader can stop between two frames and act on what it has: a
 * trade without its book is news it can wait with, a new book with the former trade is a price that is not true, and no
 * later frame would correct it before the book changes again. A reader that did not take the trade is not offered the
 * book.</p>
 *
 * <p>An offer is one attempt. A frame a stream does not take is not kept: the reader's next frame is a snapshot. A
 * member that does not lead sends nothing.</p>
 */
public final class MarketPublisher {

    private static final Logger logger = Logger.getLogger(MarketPublisher.class);
    static final long FULL_INTERVAL_MS = 10_000;
    private static final long LOG_INTERVAL_NS = 10_000_000_000L;
    private static final int LEVELS = TopOfBook.LEVELS;

    // What a reader holds of this market.
    private static final byte IN_STEP = 0;
    private static final byte NEEDS_SNAPSHOT = 1;
    private static final byte MISSED_FRAME = 2; // needs one too, because an offer to it failed

    private static final int HEADER = MessageHeaderEncoder.ENCODED_LENGTH;
    private static final int SNAPSHOT_BYTES = HEADER + BookSnapshotEncoder.BLOCK_LENGTH
            + BookSnapshotEncoder.BidsEncoder.HEADER_SIZE + LEVELS * BookSnapshotEncoder.BidsEncoder.sbeBlockLength()
            + BookSnapshotEncoder.AsksEncoder.HEADER_SIZE + LEVELS * BookSnapshotEncoder.AsksEncoder.sbeBlockLength();
    // At most every old level goes and every new one comes, on both sides.
    private static final int MAX_CHANGES = 4 * LEVELS;
    private static final int DELTA_BYTES = HEADER + BookDeltaEncoder.BLOCK_LENGTH
            + BookDeltaEncoder.ChangesEncoder.HEADER_SIZE + MAX_CHANGES * BookDeltaEncoder.ChangesEncoder.sbeBlockLength();

    private final int marketId;
    private final MarketView view;
    private final RecordedVersions versions;
    private final MarketDataAudience audience;
    private final MarketDataCounters counters;

    // Everything below belongs to the publisher's thread.

    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final BookSnapshotEncoder snapshot = new BookSnapshotEncoder();
    private final BookDeltaEncoder delta = new BookDeltaEncoder();
    private final LastTradeEncoder lastTrade = new LastTradeEncoder();
    private final UnsafeBuffer snapshotBuffer = new UnsafeBuffer(new byte[SNAPSHOT_BYTES]);
    private final UnsafeBuffer deltaBuffer = new UnsafeBuffer(new byte[DELTA_BYTES]);
    private final UnsafeBuffer tradeBuffer = new UnsafeBuffer(new byte[HEADER + LastTradeEncoder.BLOCK_LENGTH]);

    // The view was asked for and its result is not sent yet.
    private boolean waiting;
    // When a view was asked for last, or that failed.
    private long triedAtNs = System.nanoTime() - 1_000_000_000L;
    // Failures in a row, and when one was logged last.
    private volatile long failures;
    private long loggedAtNs;
    // Since when a connected reader is owed a frame, 0 when none is. Read by the metrics endpoint too.
    private volatile long owedSinceNs;
    private long sentTradeId;

    private Lead lead;
    private long lastFullNs;
    private Reader[] readers = {};
    private byte[] states = {};

    // The state the readers in step hold: what was sent last, versions and levels together.
    private final TopOfBook sent = new TopOfBook();
    // The side versions compared last. They can be ahead of the state above: a change below the visible levels sends
    // nothing.
    private long seenBidVersion;
    private long seenAskVersion;

    // Changes of the delta being built: parallel arrays, no object per change.
    private final long[] changePrice = new long[MAX_CHANGES];
    private final long[] changeQuantity = new long[MAX_CHANGES];
    private final int[] changeOrders = new int[MAX_CHANGES];
    private final OrderSide[] changeSide = new OrderSide[MAX_CHANGES];
    private final BookUpdateType[] changeType = new BookUpdateType[MAX_CHANGES];
    private int changes;

    // Test seam FULL_BOOK_AFTER_VERSION_ZERO: package-private, never written by main code. Off = the first change of
    // a market goes out as a delta from version 0.
    boolean fullBookAfterVersionZero = true;
    // Test seam BOOK_CLUSTER_TIME: package-private, never written by main code. Off = the book frames' clusterTimeUs
    // takes the publisher's wall clock (one frame with two clocks of one kind, the defect v13 removes).
    boolean bookClusterTime = true;
    // Test seam WALL_CLOCK_MICROS: package-private, never written by main code. Off = the sentAtUs fields take the
    // wall clock in epoch milliseconds (the unit defect v13 removes).
    boolean wallClockMicros = true;
    // Test seam SNAPSHOT_AFTER_MISSED_FRAME: package-private, never written by main code. Off = a reader whose offer
    // failed stays in step, so its next delta names a state it was not sent.
    boolean snapshotAfterMissedFrame = true;

    /** @param versions the versions of the frames this member writes, by the recorded behaviour */
    public MarketPublisher(final int marketId, final MatchingEngine book, final RecordedVersions versions,
                           final MarketDataAudience audience) {
        this.marketId = marketId;
        this.view = new MarketView(marketId, book);
        this.versions = java.util.Objects.requireNonNull(versions, "versions");
        this.audience = java.util.Objects.requireNonNull(audience, "audience");
        this.counters = audience.counters();
    }

    int marketId() {
        return marketId;
    }

    /** What the service thread fills in for this market. */
    public MarketView view() {
        return view;
    }

    /** Whether {@link #send} is due. */
    boolean isWaiting() {
        return waiting;
    }

    /** Whether the last attempt threw. Any thread. */
    boolean isFailing() {
        return failures > 0;
    }

    /** Since when a connected reader waits for a frame of this market, 0 when none does. Any thread. */
    long owedSinceNs() {
        return owedSinceNs;
    }

    /** Every reader gets a full book next. */
    void oweSnapshots() {
        Arrays.fill(states, MISSED_FRAME);
    }

    /** Whether the last view is at least {@code spacingNs} ago. */
    boolean isDue(final long nowNs, final long spacingNs) {
        return nowNs - triedAtNs >= spacingNs;
    }

    /**
     * See who listens and what they hold, and ask for the view when somebody needs a frame. Never throws.
     *
     * @return true when the view was asked for: {@link #send} follows
     */
    boolean ask() {
        try {
            if (waiting) {
                return false;
            }
            if (needsView()) {
                triedAtNs = System.nanoTime();
                if (owedSinceNs == 0) {
                    owedSinceNs = triedAtNs;
                }
                waiting = true;
                view.ask();
                return true;
            }
            owedSinceNs = 0;
        } catch (final Throwable failure) {
            triedAtNs = System.nanoTime();
            failed(failure);
        }
        return false;
    }

    /**
     * Send what follows from the view. Never throws.
     *
     * @return false while the service thread has not filled it in
     */
    boolean send() {
        if (view.isAsked()) {
            return false;
        }
        waiting = false;
        if (view.failure() != null) {
            failed(view.failure());
            return true;
        }
        try {
            if (!follow() || sendView()) {
                owedSinceNs = 0;
            }
            failures = 0;
        } catch (final Throwable failure) {
            failed(failure);
        }
        return true;
    }

    private void failed(final Throwable failure) {
        counters.flushErrors.incrementAndGet();
        oweSnapshots();
        final long now = System.nanoTime();
        if (owedSinceNs == 0) {
            owedSinceNs = now;
        }
        failures = failures + 1; // one writer
        if (failures == 1 || now - loggedAtNs > LOG_INTERVAL_NS) {
            loggedAtNs = now;
            logger.error("CRITICAL: sending the market data of market " + marketId + " failed (" + failures
                    + " in a row): " + failure + "; orders and the other markets go on, this one is tried again every "
                    + MarketDataPublisher.SPACING_MS + " ms and its readers get full snapshots");
        }
    }

    private void needSnapshots() {
        for (int i = 0; i < states.length; i++) {
            states[i] = states[i] == IN_STEP ? NEEDS_SNAPSHOT : states[i];
        }
    }

    private boolean needsView() {
        if (!follow()) {
            return false;
        }
        final long nowNs = System.nanoTime();
        if (nowNs - lastFullNs >= FULL_INTERVAL_MS * 1_000_000L) {
            needSnapshots();
            lastFullNs = nowNs;
        }
        boolean needed = false;
        final boolean changed = view.changedSince(seenBidVersion, seenAskVersion);
        for (int i = 0; i < readers.length; i++) {
            final boolean connected = readers[i].isConnected();
            if (states[i] == IN_STEP && !connected) {
                missed(i);
            }
            needed |= connected && (changed || states[i] != IN_STEP);
        }
        return needed;
    }

    /** Take over the leadership and the open streams. False when this member may not send. */
    private boolean follow() {
        final Lead now = audience.lead(); // before the readers: they are this leadership's or a later one's
        if (now == null || now.meEpoch() == 0) {
            lead = null;
            return false;
        }
        follow(audience.readers());
        if (now != lead) {
            lead = now;
            Arrays.fill(states, NEEDS_SNAPSHOT);
            lastFullNs = System.nanoTime();
        }
        return true;
    }

    /** @return whether every connected reader took what it was due */
    private boolean sendView() {
        boolean all = true;
        final int deltaLength = compareWithBook();
        final boolean newTrade = view.tradeId() != sentTradeId;
        sentTradeId = view.tradeId();
        final int tradeLength = sentTradeId == 0 ? 0 : encodeLastTrade();
        int snapshotLength = 0;

        for (int i = 0; i < readers.length; i++) {
            final Reader reader = readers[i];
            if (states[i] == IN_STEP) {
                if (newTrade && !send(reader, tradeBuffer, tradeLength)
                        || deltaLength > 0 && !send(reader, deltaBuffer, deltaLength)) {
                    missed(i);
                    all = false;
                }
                continue;
            }
            if (!reader.isConnected()) {
                continue;
            }
            if (snapshotLength == 0) {
                snapshotLength = encodeSnapshot();
            }
            if (tradeLength > 0 && !send(reader, tradeBuffer, tradeLength)
                    || !send(reader, snapshotBuffer, snapshotLength)) {
                missed(i);
                all = false;
                continue;
            }
            if (states[i] == MISSED_FRAME) {
                counters.forcedSnapshots.incrementAndGet();
            }
            states[i] = IN_STEP;
        }
        return all;
    }

    private boolean send(final Reader reader, final UnsafeBuffer frame, final int length) {
        if (!reader.offer(frame, 0, length)) {
            return false;
        }
        counters.framesSent.incrementAndGet();
        counters.bytesSent.addAndGet(length);
        return true;
    }

    private void missed(final int i) {
        counters.failedOffers.incrementAndGet();
        if (snapshotAfterMissedFrame) {
            states[i] = MISSED_FRAME;
        }
    }

    /** Take over the open streams; a stream seen before keeps its state, a new one needs a snapshot. */
    private void follow(final Reader[] current) {
        if (current == readers) {
            return;
        }
        final byte[] next = new byte[current.length];
        for (int i = 0; i < current.length; i++) {
            next[i] = NEEDS_SNAPSHOT;
            for (int j = 0; j < readers.length; j++) {
                if (readers[j] == current[i]) {
                    next[i] = states[j];
                }
            }
        }
        readers = current;
        states = next;
    }

    /**
     * Make the view the sent state when it differs visibly. A snapshot is always encoded from the sent state, so it
     * has the version the next delta starts from, whichever readers get it.
     *
     * @return the length of the delta from the former sent state, 0 when no reader needs one
     */
    private int compareWithBook() {
        final TopOfBook top = view.top();
        seenBidVersion = top.bids.version;
        seenAskVersion = top.asks.version;
        boolean anyInStep = false;
        for (final byte state : states) {
            anyInStep |= state == IN_STEP;
        }
        if (!anyInStep) { // nobody holds the sent state: start from the present one
            take(top);
            return 0;
        }
        changes = 0;
        compare(sent.bids, top.bids, OrderSide.BID);
        compare(sent.asks, top.asks, OrderSide.ASK);
        if (changes == 0) {
            return 0;
        }
        final long fromVersion = sent.bookVersion;
        take(top);
        if (fromVersion == 0 && fullBookAfterVersionZero) {
            // Version 0 is a market no command has touched. A reader has no versioned book to put a delta on.
            needSnapshots();
            return 0;
        }
        return encodeDelta(fromVersion);
    }

    private void take(final TopOfBook top) {
        sent.copyOf(top);
        if (!bookClusterTime) {
            sent.bookTime = wallClockUs();
        }
    }

    private void compare(final TopOfBook.Side from, final TopOfBook.Side to, final OrderSide side) {
        for (int i = 0; i < to.count; i++) {
            final int old = indexOf(from.prices, from.count, to.prices[i]);
            if (old < 0) {
                change(to.prices[i], to.quantities[i], to.orders[i], side, BookUpdateType.NEW_LEVEL);
            } else if (from.quantities[old] != to.quantities[i] || from.orders[old] != to.orders[i]) {
                change(to.prices[i], to.quantities[i], to.orders[i], side, BookUpdateType.UPDATE_LEVEL);
            }
        }
        for (int i = 0; i < from.count; i++) {
            if (indexOf(to.prices, to.count, from.prices[i]) < 0) {
                change(from.prices[i], 0, 0, side, BookUpdateType.DELETE_LEVEL);
            }
        }
    }

    private static int indexOf(final long[] prices, final int count, final long price) {
        for (int i = 0; i < count; i++) {
            if (prices[i] == price) {
                return i;
            }
        }
        return -1;
    }

    private void change(final long price, final long quantity, final int orders, final OrderSide side,
                        final BookUpdateType type) {
        changePrice[changes] = price;
        changeQuantity[changes] = quantity;
        changeOrders[changes] = orders;
        changeSide[changes] = side;
        changeType[changes] = type;
        changes++;
    }

    private int encodeSnapshot() {
        header.wrap(snapshotBuffer, 0)
                .blockLength(BookSnapshotEncoder.BLOCK_LENGTH)
                .templateId(BookSnapshotEncoder.TEMPLATE_ID)
                .schemaId(BookSnapshotEncoder.SCHEMA_ID)
                .version(versions.orderWire());
        snapshot.wrap(snapshotBuffer, HEADER)
                .leadershipTermId(lead.leadershipTermId())
                .meEpoch(lead.meEpoch())
                .marketId(marketId)
                .sentAtUs(wallClockUs())
                .bookVersion(sent.bookVersion)
                .clusterTimeUs(sent.bookTime);
        final BookSnapshotEncoder.BidsEncoder bids = snapshot.bidsCount(sent.bids.count);
        for (int i = 0; i < sent.bids.count; i++) {
            bids.next().price(sent.bids.prices[i]).quantity(sent.bids.quantities[i]).orderCount(sent.bids.orders[i]);
        }
        final BookSnapshotEncoder.AsksEncoder asks = snapshot.asksCount(sent.asks.count);
        for (int i = 0; i < sent.asks.count; i++) {
            asks.next().price(sent.asks.prices[i]).quantity(sent.asks.quantities[i]).orderCount(sent.asks.orders[i]);
        }
        return HEADER + snapshot.encodedLength();
    }

    private int encodeDelta(final long fromVersion) {
        header.wrap(deltaBuffer, 0)
                .blockLength(BookDeltaEncoder.BLOCK_LENGTH)
                .templateId(BookDeltaEncoder.TEMPLATE_ID)
                .schemaId(BookDeltaEncoder.SCHEMA_ID)
                .version(versions.orderWire());
        delta.wrap(deltaBuffer, HEADER)
                .leadershipTermId(lead.leadershipTermId())
                .meEpoch(lead.meEpoch())
                .marketId(marketId)
                .sentAtUs(wallClockUs())
                .bookVersion(sent.bookVersion)
                .fromVersion(fromVersion)
                .clusterTimeUs(sent.bookTime);
        final BookDeltaEncoder.ChangesEncoder group = delta.changesCount(changes);
        for (int i = 0; i < changes; i++) {
            group.next()
                    .price(changePrice[i])
                    .quantity(changeQuantity[i])
                    .orderCount(changeOrders[i])
                    .side(changeSide[i])
                    .updateType(changeType[i]);
        }
        return HEADER + delta.encodedLength();
    }

    private int encodeLastTrade() {
        header.wrap(tradeBuffer, 0)
                .blockLength(LastTradeEncoder.BLOCK_LENGTH)
                .templateId(LastTradeEncoder.TEMPLATE_ID)
                .schemaId(LastTradeEncoder.SCHEMA_ID)
                .version(versions.orderWire());
        lastTrade.wrap(tradeBuffer, HEADER)
                .leadershipTermId(lead.leadershipTermId())
                .meEpoch(lead.meEpoch())
                .marketId(marketId)
                .tradeId(view.tradeId())
                .price(view.tradePrice())
                .clusterTimeUs(view.tradeTimeUs());
        return HEADER + lastTrade.encodedLength();
    }

    /**
     * The publisher's wall clock for the {@code sentAtUs} fields: epoch microseconds, the unit of every time in the
     * frame (one frame carries one unit). Leader-local, never deterministic; cluster times come from the engine.
     */
    long wallClockUs() {
        return wallClockMicros ? HighResolutionClock.epochMicros() : System.currentTimeMillis();
    }
}

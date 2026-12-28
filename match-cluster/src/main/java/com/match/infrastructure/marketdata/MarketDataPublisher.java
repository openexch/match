// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.publisher.MarketDataAudience;
import com.match.application.publisher.MarketDataAudience.Lead;
import com.match.application.publisher.MarketDataAudience.Reader;
import com.match.application.publisher.MarketView;
import com.match.infrastructure.Logger;
import com.match.infrastructure.TransportConfig;

import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

/**
 * Sends the market data of every market, on one thread. A round looks at every market once. The first change
 * after a quiet time goes out with it, later ones at most every {@link #SPACING_MS} per market. Each round with work
 * starts one market further, so when the streams have room for some of them only, no market is always the one left out.
 *
 * <p><b>The service thread never waits for it.</b> A round asks for the views of the markets that need one; the service
 * thread fills in one of them between two duty cycles ({@link #fillOne}). What happens in a market between two
 * views is seen as its result only, so there is no queue that could fill up.</p>
 *
 * <p><b>A fault here never stops matching.</b> A market that throws is left for the next round and the others go on; a
 * failure of the round itself is followed by a pause and full books for everybody. Both are counted and logged, and
 * {@link #oldestUnsentMs} grows until the frames flow again. The readers see it for themselves: a market they get no
 * full book of every {@link MarketPublisher#FULL_INTERVAL_MS} is stale.</p>
 */
public final class MarketDataPublisher implements AutoCloseable {

    private static final Logger logger = Logger.getLogger(MarketDataPublisher.class);
    /** Between two views of one market. */
    static final long SPACING_MS = 20;
    /** How often to look for changes: with cores to spend, and without. This thread never spins. */
    private static final long LOOK_NS_BUSY_SPIN = 100_000;
    private static final long LOOK_NS = 1_000_000;
    /** After a failed round: this long, twice as long each time in a row, and at most the second. */
    private static final long FIRST_PAUSE_MS = 100;
    private static final long LONGEST_PAUSE_MS = 5_000;
    /** While a view is outstanding. The service thread fills one per duty cycle, so it is there within its idle sleep. */
    private static final long VIEW_WAIT_NS = 50_000;
    /** The service thread waits for this thread no longer than that when the member stops. */
    private static final long CLOSE_WAIT_MS = 250;
    /** A round that takes longer shows in {@link #oldestUnsentMs}. */
    private static final long OVERDUE_NS = 5 * SPACING_MS * 1_000_000L;

    private final MarketDataAudience audience;
    private final Thread thread = new Thread(this::run, "market-data-publisher");
    private volatile boolean closed;

    // Written by the service thread, never changed in place.
    private volatile MarketPublisher[] markets = {};
    // Views asked for so far: written by this thread, after the view itself was given away.
    private volatile int asked;
    private volatile long lastRoundNs = System.nanoTime();

    // Service thread: the count up to which every view asked for is filled in.
    private int filled;
    private int nextToFill;

    // This thread.
    private int first;

    // Test seam: package-private, never written by main code. Off = every round starts with the same market.
    boolean rotate = true;
    // Test seam: package-private, never written by main code. 0 = every change goes out as soon as it is seen.
    long spacingNs = SPACING_MS * 1_000_000L;
    // Test seam: package-private, never written by main code.
    long lookNs;
    // Test seam: package-private, never written by main code. What it throws ends the rounds.
    volatile Runnable beforeRound = () -> { };

    public MarketDataPublisher(final MarketDataAudience audience, final TransportConfig.IdleMode idle) {
        this.lookNs = idle == TransportConfig.IdleMode.BUSY_SPIN ? LOOK_NS_BUSY_SPIN : LOOK_NS;
        this.audience = java.util.Objects.requireNonNull(audience, "audience");
        thread.setDaemon(true);
    }

    public void start() {
        thread.start();
    }

    /** Service thread (or the bootstrap before it runs): one more market, from the next round on. */
    public void add(final MarketPublisher market) {
        final MarketPublisher[] grown = Arrays.copyOf(markets, markets.length + 1);
        grown[grown.length - 1] = market;
        markets = grown;
    }

    /**
     * Service thread, between two commands: fill in one view that was asked for. One at a time, so that an order waits
     * for one view at most.
     *
     * @return 1 when there may be another one to fill in, else 0
     */
    public int fillOne() {
        final int wanted = asked;
        if (wanted == filled) {
            return 0;
        }
        final MarketPublisher[] all = markets;
        for (int i = 0; i < all.length; i++) {
            final MarketView view = all[nextToFill].view();
            nextToFill = nextToFill + 1 == all.length ? 0 : nextToFill + 1;
            if (view.fill()) {
                return 1;
            }
        }
        filled = wanted; // all of them: a view is given away before it is counted
        return 0;
    }

    /** Markets whose last attempt threw. Any thread. */
    public int failingMarkets() {
        int n = 0;
        for (final MarketPublisher market : markets) {
            n += market.isFailing() ? 1 : 0;
        }
        return n;
    }

    /**
     * For how long the longest waiting market owes a connected reader a frame, 0 when none does. Any thread. A round
     * that does not end counts as well: nobody notices a change then.
     */
    public long oldestUnsentMs() {
        final MarketPublisher[] all = markets;
        if (all.length == 0 || !isHeard()) {
            return 0;
        }
        final long now = System.nanoTime();
        long oldest = now - lastRoundNs > OVERDUE_NS ? now - lastRoundNs : 0;
        for (final MarketPublisher market : all) {
            final long since = market.owedSinceNs();
            oldest = Math.max(oldest, since == 0 ? 0 : now - since);
        }
        return oldest / 1_000_000L;
    }

    /** Whether this member leads and somebody receives. */
    private boolean isHeard() {
        final Lead lead = audience.lead();
        if (lead == null || lead.meEpoch() == 0) {
            return false;
        }
        for (final Reader reader : audience.readers()) {
            if (reader.isConnected()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() {
        closed = true;
        LockSupport.unpark(thread);
        if (thread.isAlive() && Thread.currentThread() != thread) {
            try {
                thread.join(CLOSE_WAIT_MS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void run() {
        long pauseMs = FIRST_PAUSE_MS;
        while (!closed) {
            final long startedNs = System.nanoTime();
            try {
                rounds();
            } catch (final Throwable failure) {
                if (System.nanoTime() - startedNs > 2 * LONGEST_PAUSE_MS * 1_000_000L) {
                    pauseMs = FIRST_PAUSE_MS; // it had recovered
                }
                failed(failure, pauseMs);
                sleepUntil(System.nanoTime() + pauseMs * 1_000_000L);
                pauseMs = Math.min(2 * pauseMs, LONGEST_PAUSE_MS);
            }
        }
    }

    private void failed(final Throwable failure, final long pauseMs) {
        try {
            for (final MarketPublisher market : markets) {
                market.oweSnapshots();
            }
            final long n = audience.counters().publisherRestarts.incrementAndGet();
            logger.error("CRITICAL: the market data publisher failed (" + n + " times): " + failure + "; matching goes"
                    + " on, market data starts again in " + pauseMs + " ms with full snapshots");
        } catch (final Throwable noMemoryToSaySo) {
            // the pause and the next round follow all the same
        }
    }

    private void rounds() {
        asked++; // the round that failed may have given a view away without counting it
        while (!closed) {
            beforeRound.run();
            round();
            lastRoundNs = System.nanoTime();
            sleepUntil(lastRoundNs + (isHeard() ? lookNs : SPACING_MS * 1_000_000L));
        }
    }

    private void sleepUntil(final long atNs) {
        for (long left = atNs - System.nanoTime(); left > 0 && !closed; left = atNs - System.nanoTime()) {
            LockSupport.parkNanos(this, left);
            Thread.interrupted(); // nobody ends this thread that way, and a set flag would make it spin
        }
    }

    /** Ask for what is needed, then send each market as soon as its view is there. */
    void round() {
        final MarketPublisher[] all = markets;
        if (all.length == 0) {
            return;
        }
        final int start = first;
        final long nowNs = System.nanoTime();
        for (int i = 0; i < all.length; i++) {
            final MarketPublisher market = all[(start + i) % all.length];
            if (market.isDue(nowNs, spacingNs) && market.ask()) {
                asked++; // the only writer
                // not in a round without work: some of them could bring the same start back each time
                first = rotate ? (start + 1) % all.length : 0;
            }
        }
        while (!closed) {
            boolean outstanding = false;
            for (int i = 0; i < all.length; i++) {
                final MarketPublisher market = all[(start + i) % all.length];
                if (market.isWaiting()) {
                    outstanding |= !market.send();
                }
            }
            if (!outstanding) {
                return;
            }
            LockSupport.parkNanos(this, VIEW_WAIT_NS);
            Thread.interrupted();
        }
    }
}

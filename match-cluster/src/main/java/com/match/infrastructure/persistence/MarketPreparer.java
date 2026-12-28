// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.application.engine.PreparedMarket;
import com.match.application.orderbook.MatchingEngine;
import com.match.infrastructure.PreparedMarketHash;
import com.match.infrastructure.metrics.ListingPreparation;
import com.match.infrastructure.metrics.ListingRoom;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;

/**
 * Builds the book of one market on a thread of its own, so that AddMarket does not hold the service thread while it is
 * allocated and touched. Node-local and never replicated: the engine asks it one question, "the
 * parts for exactly this row?", and builds them itself when the answer is no.
 *
 * <p><b>Threads.</b> The service thread starts a build ({@link #prepare}), takes its result ({@link #take}) and drops
 * it. The builder thread fills {@link Build#parts} and then opens {@link Build#done}, once, after the last write to the
 * parts; the service thread reads them only behind that latch and the builder keeps no reference. The order path reads
 * nothing of this class.</p>
 *
 * <p><b>Heap.</b> A build starts only when the room without any prepared market covers its cost
 * ({@link ListingRoom}). An OutOfMemoryError here is caught and drops the parts. It does not protect the other threads:
 * while this one allocates, an allocation of the service thread can be the one that fails, and that stops the node. The
 * room's reserve is what keeps that away.</p>
 */
final class MarketPreparer implements EngineConfigStateMachine.Preparer, AutoCloseable {

    /** One build: what it is for, and its result once {@code done} is open. */
    private static final class Build {
        private final EngineConfigState config;
        private final EngineConfigState.MarketDef market;
        private final CountDownLatch done = new CountDownLatch(1);
        private PreparedMarket parts; // written before done opens; null when the build failed

        Build(final EngineConfigState config, final EngineConfigState.MarketDef market) {
            this.config = config;
            this.market = market;
        }

        /** Everything a book is made from. */
        boolean isFor(final EngineConfigState recorded, final EngineConfigState.MarketDef row) {
            return config.genesisId == recorded.genesisId && config.configVersion == recorded.configVersion
                    && config.impl.equals(recorded.impl) && config.bookCapacity == recorded.bookCapacity
                    && config.maxMatchesPerOrder == recorded.maxMatchesPerOrder
                    && config.maxOrdersPerLevel == recorded.maxOrdersPerLevel && market.sameAs(row);
        }
    }

    /** The present build (null: none) and what a scrape shows of it. */
    private record State(Build build, ListingPreparation shown) { }

    private final AtomicReference<State> state = new AtomicReference<>(new State(null, ListingPreparation.NONE));
    private final LinkedBlockingQueue<Build> queue = new LinkedBlockingQueue<>();
    private final BiFunction<EngineConfigState, EngineConfigState.MarketDef, MatchingEngine> bookOf;
    private final LongSupplier roomBytes;
    // Service thread: opens when the builder has nothing left to do. Builds run in the order they were asked for.
    private CountDownLatch idle = new CountDownLatch(0);
    private final Thread thread = new Thread(this::run, "market-preparer");

    /**
     * @param roomBytes the heap room for one more market without any prepared one, negative when unknown
     */
    MarketPreparer(final LongSupplier roomBytes) {
        this(Engine::buildBook, roomBytes);
    }

    /** @param bookOf allocates the book of a row; called on the builder thread. A test can hold or break it. */
    MarketPreparer(final BiFunction<EngineConfigState, EngineConfigState.MarketDef, MatchingEngine> bookOf,
                   final LongSupplier roomBytes) {
        this.bookOf = bookOf;
        this.roomBytes = roomBytes;
        thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    /** What a scrape shows; any thread. */
    ListingPreparation state() {
        return state.get().shown();
    }

    /** Service thread. The row that is prepared or being built already is left alone; one that failed is built again. */
    @Override
    public void prepare(final EngineConfigState recorded, final EngineConfigState.MarketDef market) {
        final State now = state.get();
        if (now.build() != null && now.build().isFor(recorded, market)
                && now.shown().marketId() != ListingPreparation.FAILED) {
            return;
        }
        final Build build = new Build(recorded, market);
        replace(build, 1);
        idle = build.done;
        System.out.println("[PREPARE-MARKET] building " + market);
        queue.add(build);
    }

    /**
     * Service thread. It waits for whatever the builder is still doing: for exactly this row to take it, for anything
     * else because the caller allocates next and the room was judged for one market, not for two at once.
     */
    @Override
    public PreparedMarket take(final EngineConfigState recorded, final EngineConfigState.MarketDef market) {
        try {
            idle.await();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt(); // the node is stopping: this listing builds its own
            replace(null, 0);
            return null;
        }
        final Build build = state.get().build();
        if (build == null) {
            return null;
        }
        final PreparedMarket parts = build.isFor(recorded, market) ? build.parts : null;
        if (parts == null) {
            replace(null, 0);
        } else {
            // The market's now, no longer something a next listing may count on.
            state.updateAndGet(s -> new State(null, new ListingPreparation(0, 0, s.shown().attempts(),
                    s.shown().parts().stream().filter(p -> p.droppedAtMs() != ListingPreparation.Parts.HELD).toList())));
        }
        return parts;
    }

    /** Service thread, after a config was recorded: a build for another version can never be taken. */
    void configChanged(final EngineConfigState recorded) {
        final Build build = state.get().build();
        if (build != null && !build.isFor(recorded, build.market)) {
            replace(null, 0);
        }
    }

    /** Service thread: {@code build} becomes the present one and the parts of the one before it are dropped. */
    private void replace(final Build build, final int attempts) {
        final long at = ListingRoom.uptimeMs();
        state.updateAndGet(s -> new State(build, new ListingPreparation(0, 0, s.shown().attempts() + attempts,
                ListingRoom.stillCounted(s.shown().parts()).stream()
                        .map(p -> p.droppedAtMs() == ListingPreparation.Parts.HELD ? p.dropped(at) : p).toList())));
    }

    private void run() {
        while (true) {
            try {
                build(queue.take());
            } catch (final InterruptedException closed) {
                return;
            } catch (final Throwable noMemoryToShowIt) {
                // The latch is open, so nothing waits for this thread, and the next build may find memory again.
            }
        }
    }

    private void build(final Build build) {
        try {
            build.parts = allocate(build);
        } catch (final Throwable failure) { // OutOfMemoryError above all; the node goes on without prepared parts
            report(build, failure);
        } finally {
            try {
                show(build);
            } finally {
                build.done.countDown(); // the service thread may be waiting: this happens whatever else failed
            }
        }
    }

    private boolean replaced(final Build build) {
        return state.get().build() != build;
    }

    private PreparedMarket allocate(final Build build) {
        if (replaced(build)) {
            return null;
        }
        final long room = roomBytes.getAsLong();
        final long cost = ListingRoom.costBytes(build.config);
        if (room < cost) {
            report(build, "no heap room: " + room + " bytes, it takes " + cost + (room < 0 ? " (room unknown)" : ""));
            return null;
        }
        final MatchingEngine book = bookOf.apply(build.config, build.market);
        return new PreparedMarket(book, ListingRoom.uptimeMs());
    }

    private static void report(final Build build, final Object why) {
        try {
            System.err.println("[PREPARE-MARKET] FAILED, the member goes on: " + why + ": " + build.market);
        } catch (final Throwable noMemoryToSaySo) {
            // the gauge says it
        }
    }

    /** Builder thread: the outcome of {@code build}, unless another one took its place. */
    private void show(final Build build) {
        final PreparedMarket parts = build.parts;
        state.updateAndGet(s -> {
            if (s.build() != build) {
                return s; // the parts go with the build, which nothing refers to any more
            }
            if (parts == null) {
                return new State(build, new ListingPreparation(ListingPreparation.FAILED, 0, s.shown().attempts(),
                        s.shown().parts()));
            }
            final List<ListingPreparation.Parts> held = new ArrayList<>(s.shown().parts());
            held.add(new ListingPreparation.Parts(ListingRoom.costBytes(build.config),
                    parts.builtAtMs(), ListingPreparation.Parts.HELD));
            return new State(build, new ListingPreparation(build.market.marketId,
                    PreparedMarketHash.of(build.config.genesisId, build.config.configVersion, build.market.marketId,
                            build.market.symbol, build.market.minPrice, build.market.maxPrice, build.market.tickSize),
                    s.shown().attempts(), List.copyOf(held)));
        });
    }

    @Override
    public void close() {
        thread.interrupt();
        replace(null, 0);
    }
}

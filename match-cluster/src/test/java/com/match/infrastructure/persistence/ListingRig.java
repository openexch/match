// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine;
import com.match.application.engine.PreparedMarket;
import com.match.application.publisher.MatchEventPublisher;
import com.match.infrastructure.generated.DurableOrderCommandEncoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.journal.SettlementJournal;
import com.match.infrastructure.metrics.NodeMetrics;
import com.match.infrastructure.metrics.NodeMetricsServer;
import com.match.infrastructure.marketdata.MarketDataPublisher;
import com.match.infrastructure.marketdata.MarketPublisher;
import org.agrona.concurrent.UnsafeBuffer;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.addMarket;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfigWith;

/**
 * One member's service thread without a cluster, for programs that measure listings in a JVM of their own: the real
 * demuxer, engine, market data publisher with its thread, journal ring and metrics page. The caller is the service
 * thread and also empties the journal ring.
 */
final class ListingRig implements AutoCloseable {

    static final int GENESIS_MARKETS = 5;
    static final int LEDGER = 1_000_000;
    /** The idHigh of the first order. */
    static final long FIRST_ID = 1_000;

    /** In a term whose leader runs this build, so the genesis may be at the behaviour that lists the most markets. */
    final Engine engine = com.match.application.engine.NextBuild.inTermOf(Engine.deferredUntilConfig(), 32L, 1);
    final MatchEventPublisher publisher = new MatchEventPublisher();
    final SettlementJournal journal = new SettlementJournal(1 << 24);
    final NodeMetrics metrics = new NodeMetrics();
    final EngineConfigStateMachine configs;
    private final NodeMetricsServer page = new NodeMetricsServer(metrics);
    private final SbeDemuxer demuxer;
    private final MarketPreparer preparer = new MarketPreparer(metrics::listingRoomBytes);
    private final com.match.infrastructure.marketdata.RecordingAudience audience =
            new com.match.infrastructure.marketdata.RecordingAudience();
    private final MarketDataPublisher marketData = new MarketDataPublisher(audience, com.match.infrastructure.TransportConfig.IdleMode.SLEEP);
    private long builtAtMs = -1;
    private long orders;
    private static final int ORDER_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + DurableOrderCommandEncoder.BLOCK_LENGTH;
    private static final org.agrona.concurrent.MessageHandler NO_READER = (type, buffer, index, length) -> { };
    private final UnsafeBuffer orderFrame = new UnsafeBuffer(new byte[ORDER_LENGTH]);
    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final DurableOrderCommandEncoder orderEncoder = new DurableOrderCommandEncoder();
    private EngineConfigState shown;

    /** Nanoseconds the last listing spent on the market's publisher and the journal record. */
    long startNs;
    long journalNs;

    /** @param size bookCapacity */
    ListingRig(final long size) {
        this(size, LEDGER);
    }

    ListingRig(final long size, final int ledger) {
        this(size, ledger, 1_000);
    }

    ListingRig(final long size, final int ledger, final int maxMatchesPerOrder) {
        journal.bindIdentity(engine.versions());
        publisher.setSettlementJournal(journal);
        configs = new EngineConfigStateMachine(engine, () -> System.exit(1), config -> {
            for (final EngineConfigState.MarketDef m : config.markets) {
                add(m);
            }
            engine.setEventPublisher(publisher);
            marketData.start();
        }, publisher::publishEngineConfig, new EngineConfigStateMachine.MarketAddedOutput() {
            @Override
            public void startPublisher(final EngineConfigState.MarketDef m, final PreparedMarket prepared) {
                final long t0 = System.nanoTime();
                add(m);
                if (prepared != null) {
                    builtAtMs = prepared.builtAtMs();
                }
                startNs = System.nanoTime() - t0;
            }

            @Override
            public void journalMarketAdded(final long egressSeq, final long journalSeq, final long configVersion,
                                           final EngineConfigState.MarketDef m) {
                final long t0 = System.nanoTime();
                publisher.publishMarketAdded(egressSeq, journalSeq, configVersion, m);
                journalNs = System.nanoTime() - t0;
            }
        });
        demuxer = new SbeDemuxer(engine);
        demuxer.setEngineConfigHandler(configs::onEngineConfig);
        demuxer.setAddMarketHandler(configs::onAddMarket);
        demuxer.setPrepareMarketHandler(configs::onPrepareMarket);
        configs.setPreparer(preparer);
        metrics.preparation(preparer::state);
        preparer.start();
        final int[] ids = java.util.stream.IntStream.rangeClosed(1, GENESIS_MARKETS).toArray();
        apply(engineConfigWith(1, 3, G, 15, ledger, false, size, maxMatchesPerOrder, 0, ids));
    }

    private void add(final EngineConfigState.MarketDef m) {
        final MarketPublisher market = new MarketPublisher(m.marketId, engine.getEngine(m.marketId), engine.versions(),
                audience);
        publisher.add(market.view());
        marketData.add(market);
    }

    int markets() {
        return engine.getEngineConfig().markets.length;
    }

    /** Ask for the next market to be built ahead; returns at once. */
    void prepare() {
        prepare("NEW" + (markets() + 1));
    }

    /** {@link #prepare} under another symbol replaces what is prepared. */
    void prepare(final String symbol) {
        apply(BehaviourTwoLog.prepareMarket(G, engine.getEngineConfig().configVersion, markets() + 1, symbol));
    }

    boolean building() {
        return preparer.state().marketId() == 0;
    }

    /** The outcome of the build under way: the market's id, or -1 when it failed. */
    long awaitPrepared() {
        long market;
        while ((market = preparer.state().marketId()) == 0) {
            Thread.onSpinWait();
        }
        return market;
    }

    /** The next market; the metrics page shows it afterwards. Nanoseconds the service thread was held. */
    long list() {
        final int id = markets() + 1;
        final byte[] command = addMarket(G, engine.getEngineConfig().configVersion, id, "NEW" + id);
        final long t0 = System.nanoTime();
        apply(command);
        final long held = System.nanoTime() - t0;
        if (markets() != id) {
            throw new IllegalStateException("market " + id + " was not accepted");
        }
        return held;
    }

    /** One order that rests: the bids stay below the asks. */
    void rest(final int marketId, final int side) {
        order(marketId, side, side == 0 ? 59_000 : 61_000);
    }

    /** One LIMIT order of quantity 1, without garbage. Nanoseconds the service thread took for it. */
    long order(final int marketId, final int side, final long price) {
        return order(marketId, side, price, Engine.TIF_GTC);
    }

    /** One IOC that meets nothing: an entry in the ledger, nothing on a book. */
    void miss(final int marketId) {
        order(marketId, 0, 50_000, Engine.TIF_IOC);
    }

    private long order(final int marketId, final int side, final long price, final int timeInForce) {
        final long n = orders++;
        orderEncoder.wrapAndApplyHeader(orderFrame, 0, headerEncoder)
                .commandIdHigh(FIRST_ID + n).commandIdLow(Engine.CMD_CREATE).userId(100 + n % 7)
                .omsOrderId(FIRST_ID + n).oldOrderId(0).price(price * 100_000_000L).quantity(100_000_000L).budget(0)
                .marketId(marketId).commandKind((short) Engine.CMD_CREATE).orderType((short) 0)
                .orderSide((short) side).timeInForce((short) timeInForce).expectedOldRemaining(0).executeBeforeUs(0);
        final long t0 = System.nanoTime();
        demuxer.dispatchTrusted(orderFrame, 0, ORDER_LENGTH, 1_000);
        final long took = System.nanoTime() - t0;
        if ((n & 255) == 0) {
            journal.ringBuffer().read(NO_READER, Integer.MAX_VALUE);
        }
        return took;
    }

    private void apply(final byte[] frame) {
        demuxer.dispatchTrusted(new UnsafeBuffer(frame), 0, frame.length, 1_000);
        if (engine.getEngineConfig() != shown) {
            shown = engine.getEngineConfig();
            preparer.configChanged(shown);
            metrics.engineConfig(shown, engine.ledgerV2(), builtAtMs >= 0 ? builtAtMs
                    : com.match.infrastructure.metrics.ListingRoom.uptimeMs());
            builtAtMs = -1;
        }
    }

    /** A gauge of the member's own /metrics page, as a sender of AddMarket reads it. */
    long gauge(final String name) {
        for (final String line : page.render().split("\n")) {
            if (line.startsWith(name + " ")) {
                return Long.parseLong(line.substring(name.length() + 1));
            }
        }
        throw new IllegalStateException("no series " + name);
    }

    @Override
    public void close() {
        preparer.close();
        marketData.close();
        engine.close();
    }
}

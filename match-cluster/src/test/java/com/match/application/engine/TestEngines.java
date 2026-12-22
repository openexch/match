// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.domain.commands.CancelOrderCommand;
import com.match.domain.commands.CreateOrderCommand;
import com.match.domain.commands.DurableOrderIntent;
import com.match.domain.commands.UpdateOrderCommand;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Test-only factory for an {@link Engine} past its genesis: the engine is built the only way production builds
 * one ({@link Engine#deferredUntilConfig()}) and a behaviour-2 genesis EngineConfig over the compiled market table
 * ({@code MarketConfig.ALL_MARKETS}) is applied through the {@link EngineConfigStateMachine} (FRESH: engines
 * created, identity bound, journalSeq 1 consumed).
 *
 * <p>{@link #accept} drives an engine with the order command objects the tests build: each one becomes a
 * core-shaped durable command ({@code idHigh = omsOrderId}, {@code idLow = attempt << 2 | kind}) applied through
 * {@link Engine#acceptDurableV2}, the one order entry an engine has.</p>
 */
public final class TestEngines {

    /** The genesis id (ME epoch) of every test engine. */
    public static final long GENESIS_ID = 0x1234_5678_9ABC_DEF1L;
    /** The recorded commandLedgerCapacity of every test engine. */
    public static final long LEDGER_CAPACITY = 100_000L;

    private TestEngines() {
    }

    /** Engines for every compiled market, implementation from {@code match.engine.impl} (default array). */
    public static Engine withCompiledMarkets() {
        return withCompiledMarkets(resolvedImpl());
    }

    /** Engines for every compiled market with an explicit implementation ("array" | "direct"). */
    public static Engine withCompiledMarkets(final String impl) {
        return withGenesis(compiledConfig(impl));
    }

    /** A fresh engine past the genesis {@code config} (FRESH through the state machine). */
    public static Engine withGenesis(final EngineConfigState config) {
        final Engine engine = Engine.deferredUntilConfig();
        final EngineConfigStateMachine.Decision d = new EngineConfigStateMachine(engine, () -> {
            throw new IllegalStateException("test genesis: fail-fast");
        }, null).onEngineConfig(config);
        if (d != EngineConfigStateMachine.Decision.FRESH) {
            throw new IllegalStateException("test genesis: expected FRESH, got " + d);
        }
        return engine;
    }

    /**
     * Replace the recorded config without the state machine: what a restored image recording {@code config}
     * leaves for the node-local check (exit seams only).
     */
    public static void recordConfig(final Engine engine, final EngineConfigState config) {
        engine.setEngineConfig(config);
    }

    /**
     * The behaviour-2 genesis config over the compiled market table with the values an engine had when it was
     * built from that table: array = capacity {@code match.engine.book.capacity} (default 131072) and the
     * compiled match cap; direct = the compiled match cap and 64 orders per level.
     */
    public static EngineConfigState compiledConfig(final String impl) {
        final boolean direct = EngineConfigState.IMPL_DIRECT.equals(impl);
        final MarketConfig[] all = MarketConfig.ALL_MARKETS;
        final EngineConfigState.MarketDef[] defs = new EngineConfigState.MarketDef[all.length];
        for (int i = 0; i < all.length; i++) {
            defs[i] = new EngineConfigState.MarketDef(all[i].marketId, all[i].symbol, all[i].basePrice,
                    all[i].maxPrice, all[i].tickSize);
        }
        return EngineConfigState.of(1, direct ? EngineConfigState.IMPL_DIRECT : EngineConfigState.IMPL_ARRAY,
                direct ? 0 : resolveBookCapacity(),
                direct ? com.match.application.orderbook.DirectMatchingEngine.MAX_MATCHES_PER_ORDER
                        : com.match.application.orderbook.ArrayMatchingEngine.MAX_MATCHES_PER_ORDER,
                direct ? com.match.application.orderbook.DirectIndexOrderBook.DEFAULT_MAX_ORDERS_PER_LEVEL : 0,
                defs, 2, LEDGER_CAPACITY, GENESIS_ID, EngineConfigStateMachine.SUPPORTED_MAX_WIRE_VERSION);
    }

    /**
     * A config with the six engine-creation values given and the behaviour-2 genesis values of every test engine
     * (behaviour 2, ledger capacity {@link #LEDGER_CAPACITY}, {@link #GENESIS_ID}, the jar's wire top).
     */
    public static EngineConfigState config(final long configVersion, final String impl, final long bookCapacity,
                                           final long maxMatchesPerOrder, final long maxOrdersPerLevel,
                                           final EngineConfigState.MarketDef[] markets) {
        return EngineConfigState.of(configVersion, impl, bookCapacity, maxMatchesPerOrder, maxOrdersPerLevel,
                markets, 2, LEDGER_CAPACITY, GENESIS_ID, EngineConfigStateMachine.SUPPORTED_MAX_WIRE_VERSION);
    }

    /** The implementation flag: {@code -Dmatch.engine.impl}, then {@code MATCH_ENGINE_IMPL}, default "array". */
    public static String resolvedImpl() {
        String p = System.getProperty("match.engine.impl");
        if (p == null || p.isEmpty()) {
            p = System.getenv("MATCH_ENGINE_IMPL");
        }
        return (p == null || p.isEmpty()) ? "array" : p.toLowerCase();
    }

    private static int resolveBookCapacity() {
        String p = System.getProperty("match.engine.book.capacity");
        if (p == null || p.isEmpty()) {
            p = System.getenv("MATCH_ENGINE_BOOK_CAPACITY");
        }
        if (p != null && !p.isEmpty()) {
            try {
                final int v = Integer.parseInt(p.trim());
                if (v > 0) {
                    return v;
                }
            } catch (NumberFormatException ignore) {
                // the default below
            }
        }
        return 1 << 17;
    }

    // Per engine: the next omsOrderId a create without one gets, and the next attempt per omsOrderId.
    private static final Map<Engine, long[]> NEXT_OMS = new WeakHashMap<>();
    private static final Map<Engine, Map<Long, Long>> ATTEMPTS = new WeakHashMap<>();

    /**
     * Apply one order command to {@code engine} as a durable command. A CREATE without an omsOrderId gets the
     * next one of a per-engine counter (from 1000001); a CANCEL or UPDATE names the omsOrderId its leg is mapped to
     * (a fresh one when the leg is unknown). An UPDATE's expectedOldRemaining is the leg's current remaining (at
     * least 1), so the amend correction places the quantity given. A market buy needs its quantity bound; a market
     * order without a price here gets {@link #anyLevel}.
     *
     * @return the outcome's result code ({@link Engine#acceptDurableV2})
     */
    public static int accept(final Engine engine, final int marketId, final int commandType, final Object command,
                             final long timestamp) {
        return engine.acceptDurableV2(intent(engine, marketId, commandType, command), timestamp);
    }

    /** A worst price no level is beyond: a market order with it is bounded by its quantity and budget only. */
    public static long anyLevel(final boolean isBuy) {
        return isBuy ? Long.MAX_VALUE : 1L;
    }

    /** The durable command {@link #accept} applies. */
    public static synchronized DurableOrderIntent intent(final Engine engine, final int marketId,
                                                         final int commandType, final Object command) {
        final long oms;
        final long oldOrderId;
        long price = 0;
        long quantity = 0;
        long budget = 0;
        int type = 0;
        int side = 0;
        long expected = 0;
        if (commandType == Engine.CMD_CREATE) {
            final CreateOrderCommand c = (CreateOrderCommand) command;
            oms = c.getOmsOrderId() != 0 ? c.getOmsOrderId() : nextOms(engine);
            oldOrderId = 0;
            price = c.getPrice();
            quantity = c.getQuantity();
            budget = c.getTotalPrice();
            type = wireType(c.getOrderType());
            side = c.getOrderSide() == OrderSide.BID ? 0 : 1;
            if (type == 1 && price == 0) {
                price = anyLevel(side == 0);
            }
        } else if (commandType == Engine.CMD_CANCEL) {
            final CancelOrderCommand c = (CancelOrderCommand) command;
            oldOrderId = c.getOrderId();
            oms = mappedOms(engine, oldOrderId);
            final com.match.domain.commands.DurableOrderIntent i = new DurableOrderIntent(oms,
                    (nextAttempt(engine, oms) << 2) | Engine.CMD_CANCEL, c.getUserId(), oms, oldOrderId, 0, 0, 0,
                    marketId, Engine.CMD_CANCEL, 0, 0, 0, 0);
            return i;
        } else {
            final UpdateOrderCommand c = (UpdateOrderCommand) command;
            oldOrderId = c.getOrderId();
            oms = mappedOms(engine, oldOrderId);
            price = c.getPrice();
            quantity = c.getQuantity();
            type = wireType(c.getOrderType() == null ? OrderType.LIMIT : c.getOrderType());
            side = c.getOrderSide() == OrderSide.BID ? 0 : 1;
            final com.match.application.orderbook.MatchingEngine me = engine.getEngine(marketId);
            final long actual = me == null ? 0 : me.restingRemaining(oldOrderId, side == 0);
            expected = Math.max(1L, actual);
        }
        final long userId = commandType == Engine.CMD_CREATE ? ((CreateOrderCommand) command).getUserId()
                : ((UpdateOrderCommand) command).getUserId();
        return new DurableOrderIntent(oms, (nextAttempt(engine, oms) << 2) | commandType, userId, oms, oldOrderId,
                price, quantity, budget, marketId, commandType, type, side, 0, expected);
    }

    private static int wireType(final OrderType t) {
        return t == OrderType.LIMIT ? 0 : t == OrderType.MARKET ? 1 : 2;
    }

    /** The next omsOrderId no command on this engine (a restored one included) has used yet. */
    private static long nextOms(final Engine engine) {
        final long[] next = NEXT_OMS.computeIfAbsent(engine, e -> new long[] {1_000_001L});
        final DurableCommandLedgerV2 ledger = engine.ledgerV2();
        while (engine.legIndex().count(next[0]) > 0 || (ledger != null
                && (ledger.find(next[0], Engine.CMD_CREATE) >= 0 || ledger.covered(next[0], Engine.CMD_CREATE)))) {
            next[0]++;
        }
        return next[0]++;
    }

    private static long mappedOms(final Engine engine, final long orderId) {
        final long oms = engine.legIndex().get(orderId);
        return oms == LegIndex.MISSING ? nextOms(engine) : oms;
    }

    private static long nextAttempt(final Engine engine, final long oms) {
        final Map<Long, Long> attempts = ATTEMPTS.computeIfAbsent(engine, e -> new java.util.HashMap<>());
        final long a = attempts.getOrDefault(oms, 0L);
        attempts.put(oms, a + 1);
        return a;
    }
}

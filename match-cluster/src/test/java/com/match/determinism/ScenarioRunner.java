// SPDX-License-Identifier: Apache-2.0
package com.match.determinism;

import com.match.application.engine.Engine;
import com.match.domain.FixedPoint;
import com.match.domain.enums.OrderSide;
import com.match.domain.enums.OrderType;
import com.match.infrastructure.persistence.SnapshotCodec;
import org.agrona.ExpandableArrayBuffer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses and executes a {@code .scenario} file against a real {@link Engine}, capturing the
 * deterministic output stream via {@link RecordingEventSink} and rendering it to canonical text.
 *
 * <p>Order IDs are engine-assigned sequentially from 1, so {@code DCANCEL}/{@code DUPDATE} refer to
 * orders by that sequence number. Timestamps come from {@link LogicalClock} (never wall-clock).
 * The {@code SNAPSHOT} verb performs a real {@link SnapshotCodec} round-trip into a fresh engine —
 * an in-scenario "restart" — proving snapshot/restore is invisible to subsequent matching.</p>
 *
 * <h3>DSL</h3>
 * <pre>
 *   # comment                              (also: trailing  # ... is stripped)
 *   GENESIS behaviour=2 [cap=n]            first line, mandatory: FRESH through the EngineConfigStateMachine with
 *                                          the runner's impl and the five compiled markets (cap default 10000)
 *   MARKET BTC_USD                         set current market (default BTC_USD)
 *   CLOCK 1000                             set absolute logical timestamp
 *   SNAPSHOT                               serialize → restore into a fresh engine
 *   DCREATE u= side= type= px= qty= [budget=] oms= attempt= [tif=GTC|IOC|FOK] [before=]
 *                                          before: executeBeforeUs, on the CLOCK's scale (default 0, no limit)
 *   DCANCEL u= order= oms= attempt=
 *   DUPDATE u= order= side= px= qty= [type=] oms= attempt= exp=   (exp: expectedOldRemaining, quantity units)
 *                                          core-shaped ids: idHigh = oms, idLow = attempt << 2 | kind;
 *                                          applied through Engine.acceptDurableV2 (record 3 is rendered OUTCOME)
 * </pre>
 */
public final class ScenarioRunner {

    private Engine engine;
    private final RecordingEventSink sink = new RecordingEventSink();
    private final LogicalClock clock;
    private int market = Engine.MARKET_BTC_USD;
    // Matching implementation to use; null = the flag-resolved default (production behavior).
    private final String impl;
    // True after GENESIS (the engine is past its genesis at behaviour 2).
    private boolean genesis;
    private int lines;

    private ScenarioRunner(String impl, long clockStart) {
        this.impl = impl;
        this.clock = new LogicalClock(clockStart);
        this.engine = Engine.deferredUntilConfig();
        engine.setEventPublisher(sink);
    }

    /** The impl the runner builds: explicit, else the flag-resolved one. */
    private String resolvedImpl() {
        return impl != null ? impl : com.match.application.engine.TestEngines.resolvedImpl();
    }

    /** FRESH at behaviour 2 with the five compiled markets' geometry. */
    private void genesis(Map<String, String> kv) {
        if (lines != 1) {
            throw new IllegalArgumentException("GENESIS must be the first line");
        }
        final long behaviour = reqLong(kv, "behaviour");
        final long cap = Long.parseLong(kv.getOrDefault("cap", "10000"));
        final boolean direct = "direct".equals(resolvedImpl());
        final com.match.application.engine.MarketConfig[] all = com.match.application.engine.MarketConfig.ALL_MARKETS;
        final com.match.application.engine.EngineConfigState.MarketDef[] defs =
                new com.match.application.engine.EngineConfigState.MarketDef[all.length];
        for (int i = 0; i < all.length; i++) {
            defs[i] = new com.match.application.engine.EngineConfigState.MarketDef(all[i].marketId, all[i].symbol,
                    all[i].basePrice, all[i].maxPrice, all[i].tickSize);
        }
        final com.match.application.engine.EngineConfigState config = com.match.application.engine.EngineConfigState.of(
                1, direct ? com.match.application.engine.EngineConfigState.IMPL_DIRECT
                        : com.match.application.engine.EngineConfigState.IMPL_ARRAY,
                direct ? 0 : 4096, cap, direct ? 64 : 0, defs, behaviour, 100_000,
                0x1234_5678_9ABC_DEF1L, 14);
        genesis = true;
        sink.recordOutcomes();
        engine = Engine.deferredUntilConfig();
        engine.setEventPublisher(sink);
        final var sm = new com.match.application.engine.EngineConfigStateMachine(engine, () -> {
            throw new IllegalStateException("GENESIS: fail-fast");
        }, null);
        final var d = sm.onEngineConfig(config);
        if (d != com.match.application.engine.EngineConfigStateMachine.Decision.FRESH) {
            throw new IllegalArgumentException("GENESIS: expected FRESH, got " + d);
        }
    }

    /** A core-shaped durable command through the behaviour-2 entry. */
    private void durable(int kind, Map<String, String> kv) {
        if (!genesis) {
            throw new IllegalArgumentException("D* verbs need GENESIS behaviour=2");
        }
        final long oms = reqLong(kv, "oms");
        final long attempt = reqLong(kv, "attempt");
        final OrderType t = kind == Engine.CMD_CANCEL ? OrderType.LIMIT : type(kv.getOrDefault("type", "LIMIT"));
        final int typeWire = t == OrderType.LIMIT ? 0 : t == OrderType.MARKET ? 1 : 2;
        final int sideWire = kind == Engine.CMD_CANCEL ? 0 : side(req(kv, "side")) == OrderSide.BID ? 0 : 1;
        final int tif;
        switch (kv.getOrDefault("tif", "GTC").toUpperCase()) {
            case "GTC": tif = 0; break;
            case "IOC": tif = 1; break;
            case "FOK": tif = 2; break;
            default: throw new IllegalArgumentException("bad tif '" + kv.get("tif") + "'");
        }
        // px of a MARKET create is its worst price; without one it takes any level.
        final long price = kind == Engine.CMD_CANCEL ? 0
                : kind == Engine.CMD_CREATE && t == OrderType.MARKET && !kv.containsKey("px")
                ? com.match.application.engine.TestEngines.anyLevel(sideWire == 0)
                : FixedPoint.fromDouble(reqDouble(kv, "px"));
        final long qty = kind == Engine.CMD_CANCEL ? 0 : FixedPoint.fromDouble(reqDouble(kv, "qty"));
        final long budget = kv.containsKey("budget") ? FixedPoint.fromDouble(reqDouble(kv, "budget")) : 0;
        final long old = kind == Engine.CMD_CREATE ? 0 : reqLong(kv, "order");
        final long exp = kind == Engine.CMD_UPDATE ? FixedPoint.fromDouble(reqDouble(kv, "exp")) : 0;
        final com.match.domain.commands.DurableOrderIntent intent = new com.match.domain.commands.DurableOrderIntent(
                oms, (attempt << 2) | kind, reqLong(kv, "u"), oms, old, price, qty, budget, market, kind, typeWire,
                sideWire, tif, exp);
        final long before = Long.parseLong(kv.getOrDefault("before", "0"));
        engine.acceptDurableV2(intent, before, logTime());
    }

    /** Run a scenario file and return its canonical rendered output (flag-resolved impl). */
    public static String run(Path scenarioFile) throws IOException {
        return run(scenarioFile, null);
    }

    /** Run a scenario file through an explicit matching implementation ("array" | "direct"). */
    public static String run(Path scenarioFile, String impl) throws IOException {
        return runLines(Files.readAllLines(scenarioFile, StandardCharsets.UTF_8), impl);
    }

    /** Run a scenario given as raw lines and return its canonical rendered output (flag-resolved impl). */
    public static String runLines(List<String> lines) {
        return runLines(lines, null);
    }

    /** Run a scenario given as raw lines through an explicit matching implementation. */
    public static String runLines(List<String> lines, String impl) {
        return runLines(lines, impl, LogicalClock.DEFAULT_START);
    }

    /** {@link #runLines(List, String)} with the logical clock starting at {@code clockStart} (before any CLOCK). */
    public static String runLines(List<String> lines, String impl, long clockStart) {
        ScenarioRunner runner = new ScenarioRunner(impl, clockStart);
        int lineNo = 0;
        for (String raw : lines) {
            lineNo++;
            String line = stripComment(raw).trim();
            if (line.isEmpty()) {
                continue;
            }
            try {
                runner.exec(line);
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException(
                        "scenario error at line " + lineNo + ": '" + raw + "' — " + ex.getMessage(), ex);
            }
        }
        return runner.sink.render();
    }

    private void exec(String line) {
        String[] tokens = line.split("\\s+");
        String verb = tokens[0].toUpperCase();
        Map<String, String> kv = parseKv(tokens);

        lines++;
        if (lines == 1 && !"GENESIS".equals(verb)) {
            throw new IllegalArgumentException("the first line must be GENESIS behaviour=2 (every scenario starts"
                    + " at its genesis)");
        }
        switch (verb) {
            case "GENESIS":
                genesis(kv);
                break;
            case "DCREATE":
                durable(Engine.CMD_CREATE, kv);
                break;
            case "DCANCEL":
                durable(Engine.CMD_CANCEL, kv);
                break;
            case "DUPDATE":
                durable(Engine.CMD_UPDATE, kv);
                break;
            case "MARKET":
                market = marketId(tokens[1]);
                break;
            case "CLOCK":
                clock.set(Long.parseLong(tokens[1]));
                break;
            case "SNAPSHOT":
                snapshotRoundTrip();
                break;
            default:
                throw new IllegalArgumentException("unknown verb '" + verb + "'");
        }
    }

    /** The command's time as the service hands it: the engine's monotone log time after this entry's timestamp. */
    private long logTime() {
        return engine.advanceLogTime(clock.now());
    }

    /**
     * Real snapshot round-trip: serialize current engine state, restore into a FRESH engine, and
     * swap it in — simulating a node restart mid-scenario. The sink persists, exactly as
     * production's event publisher persists while engine state is rebuilt; the trade-id counter
     * is engine-owned and travels in the snapshot.
     */
    private void snapshotRoundTrip() {
        ExpandableArrayBuffer buffer = new ExpandableArrayBuffer();
        int length = SnapshotCodec.serialize(engine, java.util.concurrent.TimeUnit.MICROSECONDS, buffer);

        Engine fresh = Engine.deferredUntilConfig();
        SnapshotCodec.deserialize(buffer, 0, length, fresh);
        fresh.setEventPublisher(sink);
        engine = fresh;
    }

    // ---- parsing helpers ----

    private static String stripComment(String line) {
        int hash = line.indexOf('#');
        return hash >= 0 ? line.substring(0, hash) : line;
    }

    private static Map<String, String> parseKv(String[] tokens) {
        Map<String, String> kv = new LinkedHashMap<>();
        for (int i = 1; i < tokens.length; i++) {
            int eq = tokens[i].indexOf('=');
            if (eq > 0) {
                kv.put(tokens[i].substring(0, eq), tokens[i].substring(eq + 1));
            }
        }
        return kv;
    }

    private static String req(Map<String, String> kv, String key) {
        String v = kv.get(key);
        if (v == null) {
            throw new IllegalArgumentException("missing required field '" + key + "'");
        }
        return v;
    }

    private static long reqLong(Map<String, String> kv, String key) {
        return Long.parseLong(req(kv, key));
    }

    private static double reqDouble(Map<String, String> kv, String key) {
        return Double.parseDouble(req(kv, key));
    }

    private static OrderSide side(String s) {
        switch (s.toUpperCase()) {
            case "BID": case "BUY":  return OrderSide.BID;
            case "ASK": case "SELL": return OrderSide.ASK;
            default: throw new IllegalArgumentException("bad side '" + s + "'");
        }
    }

    private static OrderType type(String s) {
        switch (s.toUpperCase()) {
            case "LIMIT":        return OrderType.LIMIT;
            case "MARKET":       return OrderType.MARKET;
            case "LIMIT_MAKER":  return OrderType.LIMIT_MAKER;
            default: throw new IllegalArgumentException("bad type '" + s + "'");
        }
    }

    private static int marketId(String symbol) {
        switch (symbol.toUpperCase()) {
            case "BTC_USD":  return Engine.MARKET_BTC_USD;
            case "ETH_USD":  return Engine.MARKET_ETH_USD;
            case "SOL_USD":  return Engine.MARKET_SOL_USD;
            case "XRP_USD":  return Engine.MARKET_XRP_USD;
            case "DOGE_USD": return Engine.MARKET_DOGE_USD;
            default: throw new IllegalArgumentException("unknown market '" + symbol + "'");
        }
    }
}

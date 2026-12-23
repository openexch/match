// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.infrastructure.Logger;

/**
 * The {@code EngineConfig} state-machine handler: the decision table applied to every logged
 * EngineConfig command (extended with behaviour versioning and the genesis
 * identity). Runs on the cluster service (agent) thread only, live and during replay alike, and
 * every DECISION is the same on all replicas that go on. It reads the command's fields and replicated state; the one
 * thing it takes from the jar is what the build knows, and a member that cannot know what the others decide stops
 * (exit 78: a restart cannot fix a jar) instead of deciding. Engines are created only here, from the replicated
 * config: there is no launch mode.
 *
 * <p><b>A genesis, a switch or a higher ceiling</b> may be new to a part of the members. The log says which member
 * level the leader of the current term runs ({@link Engine#termLevel()}, replicated state), and {@link
 * BehaviorVersions} says which level brought which behaviour and wire. Before the first term event the level counts
 * as 0. A build that knows the change accepts it only in a term whose leader has at least that level; a build that
 * does not know it refuses while the leader's level is not above its own, and stops when it is, before it writes a
 * record. So a command under an old leader changes nothing and stops nobody. Under a new leader it stops every member
 * still on the old build, and the engine cannot prevent that: the log carries the leader's level only. A tool that
 * sends a genesis, a switch or a higher ceiling therefore first asks every member for its build, and sends only when
 * all of them have the change. A stopped member meets the entry again at every start and comes back only on a build
 * that has it. What every build refuses alike (row 0, an engine that is not virgin, a jump, a step down) is refused
 * first, so no member stops for it.</p>
 *
 * <p><b>A behaviour is recorded only under a ceiling that covers its order wire</b>, else the engine would write a
 * version that it refuses to receive. A build that knows the behaviour refuses such a genesis or switch; one that does
 * not know it judges as above. The ceiling may rise before the switch or in the same command.</p>
 *
 * <p><b>Decision table</b> (first match wins after row 0). This build runs behaviour 2 only, so it
 * refuses every switch; behaviour 1 is retired (a clean genesis starts at 2), and the numbering of the rows is kept:</p>
 * <ol start="0">
 *   <li>structurally invalid ({@link EngineConfigState#invalidReason()}, behaviour 1 included), every
 *       state: REJECTED_INVALID.</li>
 *   <li>(row 1, FRESH at behaviour 1, is retired.)</li>
 *   <li>none recorded, the engine not virgin: REJECTED_INVALID. None recorded, the behaviour or the ceiling not
 *       carried by the build or the term's leader: REJECTED_INVALID, or STOPPED (exit 78) where the leader's level is
 *       above this build's. The ceiling below the behaviour's order wire: REJECTED_INVALID. Nothing is bound in any
 *       of these cases. Otherwise FRESH (engines from config, four recorded,
 *       identity bound, journalSeq 1 consumed, record 5 FRESH).</li>
 *   <li>(rows 3 to 7, the removed launch mode and a recorded behaviour 1, are retired.)</li>
 *   <li>R, {@code sameBehaviourTwoConfig}: DUPLICATE.</li>
 *   <li>R, cv &lt;= R.cv: STALE.</li>
 *   <li>R, cv &gt; R.cv, t &lt; R.t: REJECTED_DOWNGRADE.</li>
 *   <li>same, t &gt; R.t + 1: REJECTED_SWITCH (one step at a time).</li>
 *   <li>same, genesisId differs: REJECTED_GENESIS.</li>
 *   <li>same, creation values or commandLedgerCapacity differ: REJECTED_CHANGE.</li>
 *   <li>same, maxWireVersion &lt; R.maxWireVersion: REJECTED_CEILING_LOWERED.</li>
 *   <li>same, maxWireVersion &gt; R.maxWireVersion + 1: REJECTED_CEILING_RAISED (one step at a time).</li>
 *   <li>same, t = R.t + 1 or the ceiling one step up, and the build or the term's leader does not carry it:
 *       REJECTED_SWITCH or REJECTED_CEILING_RAISED, or STOPPED (exit 78) where the leader's level is above this
 *       build's.</li>
 *   <li>same, t = R.t + 1 under a ceiling below its order wire: REJECTED_SWITCH.</li>
 *   <li>same, t = R.t + 1: SWITCH (R.cv, R.t and R.maxWireVersion raised, the identity's behaviour with them, next
 *       journalSeq, record 5 SWITCH in the new behaviour's journal version).</li>
 *   <li>otherwise: BUMP (R.cv and R.maxWireVersion raised, next journalSeq, record 5 BUMP).</li>
 * </ol>
 *
 * <p>Record 5 is appended through the injected {@link DecisionJournal}. A member that stops writes none. At the
 * genesis and after a restore the node-local check runs first (a recorded behaviour or ceiling the jar does not
 * carry, or a ceiling below the behaviour's order wire), so no core can bind an epoch whose producer could not run
 * it.</p>
 *
 * <p>Counters are plain longs written on the service thread and read by the /metrics scraper —
 * the same discipline as {@code SbeDemuxer}'s ingress counters. The fail-fast hook is injected
 * (production: the service's {@code failFastIncompatible}, a hookless {@code Runtime.halt(78)} —
 * {@code System.exit} from the service thread deadlocks in shutdown hooks awaiting that very thread,
 * see #223) so the exit path is unit-testable.</p>
 */
public final class EngineConfigStateMachine {
    private static final Logger logger = Logger.getLogger(EngineConfigStateMachine.class);

    /** Service hook: engines were just created from a fresh-accepted config (bring up egress). */
    public interface EnginesCreatedListener {
        void onEnginesCreatedFromConfig(EngineConfigState config);
    }

    /**
     * The side output of a FRESH, BUMP or SWITCH decision, ME journal record 5. {@code recorded}
     * is the config as recorded after the decision; meEpoch is stamped by the journal from the
     * bound {@link MeIdentity}. Node-local output, never replicated state.
     */
    public interface DecisionJournal {
        void journalEngineConfig(long egressSeq, long journalSeq, EngineConfigState recorded, int decision);
    }

    /** The returned decision: closed, NOT replicated. */
    public enum Decision {
        FRESH, DUPLICATE, STALE, BUMP, SWITCH,
        REJECTED_INVALID, REJECTED_SWITCH, REJECTED_CHANGE,
        REJECTED_DOWNGRADE, REJECTED_GENESIS, REJECTED_CEILING_LOWERED, REJECTED_CEILING_RAISED,
        /** This build cannot know what the others decide: nothing changed, exit 78. */
        STOPPED
    }

    /** Record 5 {@code ConfigDecision} values this ME writes (ADOPT 1 is unused). */
    public static final int JOURNAL_DECISION_FRESH = 0;
    public static final int JOURNAL_DECISION_SWITCH = 2;
    public static final int JOURNAL_DECISION_BUMP = 3;

    private static final DecisionJournal NO_JOURNAL = (egressSeq, journalSeq, recorded, decision) -> { };

    private final Engine engine;
    private final Runnable failFast;
    private final EnginesCreatedListener enginesCreatedListener;
    private final DecisionJournal decisionJournal;

    // Plain longs: written on the cluster service thread only, scraped via NodeMetrics.acquire().
    private long acceptedCount;
    private long duplicateCount;
    private long staleCount;
    private long rejectCount;
    private long bumpCount;
    private long switchCount;
    private long nonVirginGenesisCount;

    public EngineConfigStateMachine(Engine engine, Runnable failFast,
                                    EnginesCreatedListener enginesCreatedListener) {
        this(engine, failFast, enginesCreatedListener, NO_JOURNAL);
    }

    public EngineConfigStateMachine(Engine engine, Runnable failFast,
                                    EnginesCreatedListener enginesCreatedListener,
                                    DecisionJournal decisionJournal) {
        this.engine = engine;
        this.failFast = failFast;
        this.enginesCreatedListener = enginesCreatedListener;
        this.decisionJournal = decisionJournal == null ? NO_JOURNAL : decisionJournal;
    }

    /**
     * Apply one logged EngineConfig command: the decision table of the class doc.
     */
    public Decision onEngineConfig(EngineConfigState incoming) {
        // Row 0: structural validity first, in every state.
        final String invalid = incoming.invalidReason();
        if (invalid != null) {
            return reject(Decision.REJECTED_INVALID, invalid, null, incoming);
        }

        final long t = incoming.behaviorVersion;

        if (!engine.configured()) {
            // Row 2: the genesis creates the engines, on every member at this position. What every build refuses
            // goes first, then what a build may not know.
            if (!engine.isVirgin()) {
                nonVirginGenesisCount++;
                return reject(Decision.REJECTED_INVALID, "genesis on a non-virgin engine (" + engine.meIdentity()
                        + " orderIdGenerator=" + engine.getOrderIdGenerator() + " tradeIdGenerator="
                        + engine.getTradeIdGenerator() + " omsMap=" + engine.legIndex().size()
                        + "): a genesis needs an engine that holds nothing; nonVirginGenesis=" + nonVirginGenesisCount,
                        null, incoming);
            }
            final BehaviorVersions.Verdict behavior = engine.behaviors().judgeBehavior(t, termLevel());
            final BehaviorVersions.Verdict ceiling =
                    engine.behaviors().judgeOrderWire(incoming.maxWireVersion, termLevel());
            if (behavior == BehaviorVersions.Verdict.REFUSE) {
                return reject(Decision.REJECTED_INVALID, "genesis at behaviour " + t + notCarried(), null, incoming);
            }
            if (!engine.behaviors().ceilingCovers(t, incoming.maxWireVersion)) {
                return reject(Decision.REJECTED_INVALID, "genesis at " + notCovered(incoming), null, incoming);
            }
            if (ceiling == BehaviorVersions.Verdict.REFUSE) {
                return reject(Decision.REJECTED_INVALID, "genesis at maxWireVersion " + incoming.maxWireVersion
                        + notCarried(), null, incoming);
            }
            if (behavior == BehaviorVersions.Verdict.STOP || ceiling == BehaviorVersions.Verdict.STOP) {
                return stop(null, incoming);
            }
            return fresh(incoming);
        }

        final EngineConfigState recorded = engine.getEngineConfig();
        if (recorded.sameBehaviourTwoConfig(incoming)) {
            return duplicate(recorded);
        }
        if (incoming.configVersion <= recorded.configVersion) {
            staleCount++;
            final String msg = "[ENGINE-CONFIG] STALE: configVersion=" + incoming.configVersion
                    + " <= recorded " + recorded.configVersion + "; stale=" + staleCount
                    + "\n  recorded: " + recorded.describe()
                    + "\n  incoming: " + incoming.describe();
            logger.warn(msg);
            System.out.println(msg);
            return Decision.STALE;
        }
        if (t < recorded.behaviorVersion) {
            return reject(Decision.REJECTED_DOWNGRADE, "behaviour " + recorded.behaviorVersion + " -> " + t
                    + " downgrade refused", recorded, incoming);
        }
        if (t > recorded.behaviorVersion + 1) {
            return reject(Decision.REJECTED_SWITCH, "behaviour " + recorded.behaviorVersion + " -> " + t
                    + " refused: a switch goes up by one",
                    recorded, incoming);
        }
        if (incoming.genesisId != recorded.genesisId) {
            return reject(Decision.REJECTED_GENESIS, "genesisId " + incoming.genesisId
                    + " differs from the recorded " + recorded.genesisId
                    + " (a new nonce is a re-genesis attempt)", recorded, incoming);
        }
        if (!recorded.equalsIgnoringVersion(incoming)
                || incoming.commandLedgerCapacity != recorded.commandLedgerCapacity) {
            return reject(Decision.REJECTED_CHANGE, "engine-creation values or commandLedgerCapacity"
                    + " differ (runtime reconfig is not in this slice)", recorded, incoming);
        }
        if (com.openexchange.cluster.WireCeiling.lowers(incoming.maxWireVersion, recorded.maxWireVersion)) {
            return reject(Decision.REJECTED_CEILING_LOWERED, "maxWireVersion " + incoming.maxWireVersion
                    + " below the recorded " + recorded.maxWireVersion + " (the ceiling only rises)",
                    recorded, incoming);
        }
        if (incoming.maxWireVersion > recorded.maxWireVersion + 1) {
            return reject(Decision.REJECTED_CEILING_RAISED, "maxWireVersion " + recorded.maxWireVersion + " -> "
                    + incoming.maxWireVersion + " refused: the ceiling goes up by one", recorded, incoming);
        }
        final boolean switches = t > recorded.behaviorVersion;
        final BehaviorVersions.Verdict behavior = switches
                ? engine.behaviors().judgeBehavior(t, termLevel()) : BehaviorVersions.Verdict.ACCEPT;
        final BehaviorVersions.Verdict ceiling = incoming.maxWireVersion > recorded.maxWireVersion
                ? engine.behaviors().judgeOrderWire(incoming.maxWireVersion, termLevel())
                : BehaviorVersions.Verdict.ACCEPT;
        // A refusal is what every build that knows the change answers too, so it goes before a stop.
        if (behavior == BehaviorVersions.Verdict.REFUSE) {
            return reject(Decision.REJECTED_SWITCH, "behaviour " + recorded.behaviorVersion + " -> " + t
                    + notCarried(), recorded, incoming);
        }
        if (switches && !engine.behaviors().ceilingCovers(t, incoming.maxWireVersion)) {
            return reject(Decision.REJECTED_SWITCH, "switch to " + notCovered(incoming), recorded, incoming);
        }
        if (ceiling == BehaviorVersions.Verdict.REFUSE) {
            return reject(Decision.REJECTED_CEILING_RAISED, "maxWireVersion " + recorded.maxWireVersion + " -> "
                    + incoming.maxWireVersion + notCarried(), recorded, incoming);
        }
        if (behavior == BehaviorVersions.Verdict.STOP || ceiling == BehaviorVersions.Verdict.STOP) {
            return stop(recorded, incoming);
        }
        return raise(recorded, incoming, switches);
    }

    // Before the first term event the level counts as 0.
    private int termLevel() {
        return Math.max(0, engine.termLevel());
    }

    // Only for a behaviour this build knows.
    private String notCovered(EngineConfigState config) {
        return "behaviour " + config.behaviorVersion + " writes order wire "
                + engine.behaviors().row(config.behaviorVersion).orderWire() + ", above maxWireVersion "
                + config.maxWireVersion;
    }

    private String notCarried() {
        return " refused: no member level up to the one of this term's leader (" + termLevel()
                + ") carries it (this build: " + engine.behaviors() + ")";
    }

    // The leader of the term runs a later build, so the others may accept what this build has never heard of.
    // Nothing is changed and nothing is journaled.
    private Decision stop(EngineConfigState recorded, EngineConfigState incoming) {
        final String msg = "[ENGINE-CONFIG] CRITICAL: behaviour " + incoming.behaviorVersion + " under maxWireVersion "
                + incoming.maxWireVersion + " is not in this build (" + engine.behaviors() + "), and the leader of this"
                + " term runs member level " + termLevel() + ", which may carry it. This node stops before it"
                + " records anything; install the leader's build"
                + (recorded == null ? "" : "\n  recorded: " + recorded.describe())
                + "\n  incoming: " + incoming.describe();
        logger.error(msg);
        System.err.println(msg);
        failFast.run();
        return Decision.STOPPED;
    }

    // Row 2: validate (done), create engines, bind identity (journalSeq 1 consumed), listener,
    // node-local check, record 5 only if the check passed.
    private Decision fresh(EngineConfigState incoming) {
        engine.createEnginesFromConfig(incoming);
        final MeIdentity identity = engine.meIdentity();
        // Bound through the engine so dense allocation (records 1-4) starts here too.
        // And the empty ledger v2 with the recorded capacity C is installed.
        engine.bindFreshIdentity(incoming.genesisId, incoming.behaviorVersion, incoming.commandLedgerCapacity);
        final long journalSeq = identity.allocateJournalSeq();
        acceptedCount++;
        final String msg = "[ENGINE-CONFIG] ACCEPTED (fresh, behaviour " + incoming.behaviorVersion
                + "): engines created and genesis identity bound meEpoch=" + identity.meEpoch()
                + " journalSeq=" + journalSeq + " accepted=" + acceptedCount
                + "\n  recorded: " + incoming.describe();
        logger.info(msg);
        System.out.println(msg);
        if (enginesCreatedListener != null) {
            enginesCreatedListener.onEnginesCreatedFromConfig(incoming);
        }
        if (nodeLocalCheck("fresh", incoming)) {
            decisionJournal.journalEngineConfig(engine.getCurrentLogPosition(), journalSeq, incoming,
                    JOURNAL_DECISION_FRESH);
        }
        return Decision.FRESH;
    }

    // BUMP and SWITCH: update the record (and the identity's behaviour), consume the next journalSeq, append record 5.
    private Decision raise(EngineConfigState recorded, EngineConfigState incoming, boolean switches) {
        final EngineConfigState raised = recorded.withVersions(incoming.configVersion, incoming.behaviorVersion,
                incoming.maxWireVersion);
        engine.setEngineConfig(raised);
        if (switches) {
            engine.meIdentity().switchBehavior(raised.behaviorVersion);
            switchCount++;
        } else {
            bumpCount++;
        }
        final long journalSeq = engine.meIdentity().allocateJournalSeq();
        acceptedCount++;
        final Decision decision = switches ? Decision.SWITCH : Decision.BUMP;
        final String msg = "[ENGINE-CONFIG] " + decision + ": configVersion " + recorded.configVersion + " -> "
                + raised.configVersion + ", behaviour " + recorded.behaviorVersion + " -> " + raised.behaviorVersion
                + ", maxWireVersion " + recorded.maxWireVersion + " -> " + raised.maxWireVersion + " journalSeq="
                + journalSeq + " bumps=" + bumpCount + " switches=" + switchCount;
        logger.info(msg);
        System.out.println(msg);
        decisionJournal.journalEngineConfig(engine.getCurrentLogPosition(), journalSeq, raised,
                switches ? JOURNAL_DECISION_SWITCH : JOURNAL_DECISION_BUMP);
        return decision;
    }

    private Decision duplicate(EngineConfigState recorded) {
        // Idempotent duplicate (e.g. an operator retry) — no-op ACK, counted, no seq consumed.
        duplicateCount++;
        System.out.println("[ENGINE-CONFIG] duplicate ignored (identical to recorded"
                + " configVersion=" + recorded.configVersion + "); duplicates=" + duplicateCount);
        return Decision.DUPLICATE;
    }

    // Deterministic loud reject: replicated state is untouched on every replica, nothing journaled.
    private Decision reject(Decision decision, String reason, EngineConfigState recorded,
                            EngineConfigState incoming) {
        rejectCount++;
        final String msg = "[ENGINE-CONFIG] " + decision + ": " + reason + "; rejects=" + rejectCount
                + (recorded == null ? "" : "\n  recorded: " + recorded.describe())
                + "\n  incoming: " + incoming.describe();
        logger.error(msg);
        System.err.println(msg);
        return decision;
    }

    /**
     * Node-local check after a snapshot restore that brought a recorded config. Never touches
     * replicated state.
     *
     * @return true when every applicable check passed; false after fail-fast was invoked
     */
    public boolean checkAfterRestore() {
        final EngineConfigState recorded = engine.getEngineConfig();
        if (recorded == null) {
            return true;
        }
        return nodeLocalCheck("snapshot-restore", recorded);
    }

    /**
     * The node-local checks (fail-fast: never a reject from node-local truth): (a) the recorded
     * behaviour is one this jar runs, (b) the jar is not below the recorded wire ceiling, (c) that ceiling
     * covers the order wire of the recorded behaviour. Every failing one is logged CRITICAL naming the recorded value and this node's value, then the
     * fail-fast (exit 78) runs AT MOST ONCE.
     *
     * @return true when every check passed
     */
    private boolean nodeLocalCheck(String context, EngineConfigState recorded) {
        final java.util.List<String> failures = new java.util.ArrayList<>(3);
        // (a) the recorded behaviour is one this jar runs.
        if (!engine.behaviors().supports(recorded.behaviorVersion)) {
            failures.add("(a) recorded behaviorVersion=" + recorded.behaviorVersion
                    + " is not supported by this jar (" + engine.behaviors() + ")");
        }
        // (b) a jar below the recorded wire ceiling cannot follow the log.
        final String jarBelow = com.openexchange.cluster.WireCeiling.jarBelow(
                recorded.maxWireVersion, engine.behaviors().maxOrderWire(), "order-schema");
        if (jarBelow != null) {
            failures.add("(b) " + jarBelow);
        }
        // (c) no decision records a behaviour under a ceiling below its order wire.
        if (!engine.behaviors().ceilingCovers(recorded.behaviorVersion, recorded.maxWireVersion)) {
            failures.add("(c) recorded " + notCovered(recorded));
        }
        if (failures.isEmpty()) {
            System.out.println("[ENGINE-CONFIG] node-local check OK (" + context + ")");
            return true;
        }
        for (final String failure : failures) {
            final String msg = "[ENGINE-CONFIG] CRITICAL (" + context + "): " + failure
                    + "\n  A node-local reject would fork the cluster, so this node exits instead"
                    + " (fail-fast); the other nodes keep quorum.";
            logger.error(msg);
            System.err.println(msg);
        }
        failFast.run();
        return false;
    }

    // ---- #224: effective engine-creation gauges (match_engine_effective_*) ----
    //
    // The recorded replicated config, the only source of engine-creation values. Null before the
    // first EngineConfig (no engines): the numeric gauges publish the -1 sentinel and the hash
    // publishes 0 until then.
    private EngineConfigState effectiveConfig() {
        return engine.getEngineConfig();
    }

    /** Scrapeable (match_engine_effective_book_capacity): effective per-book capacity; -1 pre-config. */
    public long effectiveBookCapacity() {
        final EngineConfigState c = effectiveConfig();
        return c == null ? -1L : c.bookCapacity;
    }

    /** Scrapeable (match_engine_effective_max_matches_per_order): effective per-order match cap; -1 pre-config. */
    public long effectiveMaxMatchesPerOrder() {
        final EngineConfigState c = effectiveConfig();
        return c == null ? -1L : c.maxMatchesPerOrder;
    }

    /** Scrapeable (match_engine_effective_max_orders_per_level): effective per-level cap (0 for array); -1 pre-config. */
    public long effectiveMaxOrdersPerLevel() {
        final EngineConfigState c = effectiveConfig();
        return c == null ? -1L : c.maxOrdersPerLevel;
    }

    /** Scrapeable (match_engine_effective_impl): EngineImpl wire value, 0=array 1=direct; -1 pre-config. */
    public long effectiveImplWire() {
        final EngineConfigState c = effectiveConfig();
        return c == null ? -1L : c.implWireValue();
    }

    /** Scrapeable (match_engine_effective_config_hash, rendered unsigned): canonical hash; 0 pre-config. */
    public long effectiveConfigHash() {
        final EngineConfigState c = effectiveConfig();
        return c == null ? 0L : c.canonicalHash();
    }

    /** Configs accepted: FRESH, BUMP, SWITCH. */
    public long acceptedCount() {
        return acceptedCount;
    }

    /** Scrapeable (match_engine_config_stale_total): frames at cv <= recorded. */
    public long staleCount() {
        return staleCount;
    }

    /** Scrapeable (match_engine_config_bumps_total): BUMP decisions. */
    public long bumpCount() {
        return bumpCount;
    }

    /** Scrapeable (match_engine_config_switches_total): SWITCH decisions. */
    public long switchCount() {
        return switchCount;
    }

    /** Scrapeable (match_engine_behavior_version): recorded behaviour, 0 when none. */
    public long recordedBehaviorVersion() {
        final EngineConfigState c = engine.getEngineConfig();
        return c == null ? 0L : c.behaviorVersion;
    }

    /** Scrapeable (match_engine_max_wire_version): recorded wire ceiling, 0 when none. */
    public long recordedMaxWireVersion() {
        final EngineConfigState c = engine.getEngineConfig();
        return c == null ? 0L : c.maxWireVersion;
    }

    /** Scrapeable (match_engine_config_duplicates_total): identical re-sends, no-op ACKed. */
    public long duplicateCount() {
        return duplicateCount;
    }

    /** Scrapeable (match_engine_config_rejects_total): every REJECTED_* decision, INVALID included. */
    public long rejectCount() {
        return rejectCount;
    }

    /**
     * Scrapeable (match_engine_config_genesis_non_virgin_refusals_total): genesis configs refused
     * because the engine already held state (counted in {@link #rejectCount()} too). Should stay 0:
     * a restored image without a config must be virgin.
     */
    public long nonVirginGenesisCount() {
        return nonVirginGenesisCount;
    }
}

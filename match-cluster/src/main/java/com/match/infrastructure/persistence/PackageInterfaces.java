// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.MatchSettingNames;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What this build speaks at run time, as the package manifest states it: the interface versions it provides and the
 * environment settings the member accepts. The packaging step runs {@link #main} on the built jar and writes its
 * output into the manifest; nothing in the manifest's {@code provides} or {@code settings} is typed elsewhere.
 *
 * <p>Every value comes from the constant the code runs with: the order and ME journal schema versions from the
 * generated codecs, the behaviour from the versions this jar runs, the config status format from its writer, the
 * settings from the member's own unknown-setting refusal. The constants below have no other home in the code;
 * {@code PackageInterfacesTest} ties cluster-auth to the pinned cluster-kit, aeron-protocol and cluster-consensus to the pinned Aeron.</p>
 */
public final class PackageInterfaces {

    /**
     * cluster-auth: the session challenge (OE-AUTH2) and archive challenge (OE-ARCH2) of the cluster-kit this jar
     * carries. Raised with the kit's challenge version.
     */
    public static final int CLUSTER_AUTH = 2;

    /**
     * aeron-protocol: the cluster and archive wire of the Aeron this jar carries (1 at Aeron 1.54.3). Raised when an
     * Aeron upgrade changes that wire; an upgrade that keeps it keeps the number.
     */
    public static final int AERON_PROTOCOL = 1;

    /** engine-http: the /health and /ready tokens and the /metrics names. Raised when one is renamed or removed. */
    public static final int ENGINE_HTTP = 1;

    /** nonzero-fill-quote: no fill or resting remainder worth less than one quote atom (member generation g4.0). */
    public static final int NONZERO_FILL_QUOTE = 1;

    /**
     * market-worst-price-bound: a MARKET create trades at most at the worst price in its {@code price}, and one without
     * it is refused (member generation g6.0). The core must send it ({@code market-worst-price-sent}, required in
     * {@code interfaces.json}): with one that does not, every market order is refused.
     */
    public static final int MARKET_WORST_PRICE_BOUND = 1;

    /**
     * client-session-limit: the member requires {@code MATCH_MAX_CLIENT_SESSIONS}. Whoever writes its settings sends
     * that one only to a build that provides this; an earlier build refuses the name and holds 50 sessions.
     */
    public static final int CLIENT_SESSION_LIMIT = 1;

    /**
     * The rule by which the members of this cluster count each other's log positions as committed: 1 (also a build that
     * does not name it) is the official Aeron 1.54.3, 2 is com.openexchange:aeron-all 1.54.3-oe.1. Members of two numbers
     * must never run in one cluster. Raise it with every consensus change that must not mix, together with the classes
     * of the new number in {@code .github/scripts/member-aeron.sha256}: the build fails when the two do not agree.
     */
    public static final int CLUSTER_CONSENSUS = 2;

    private PackageInterfaces() {
    }

    /** The interfaces this build provides, by manifest name. */
    public static Map<String, Integer> provides() {
        final Map<String, Integer> p = new TreeMap<>();
        p.put("order-wire", com.match.application.engine.BehaviorVersions.PRODUCTION.newest().orderWire());
        p.put("me-journal", com.match.application.engine.BehaviorVersions.PRODUCTION.newest().meJournal());
        p.put("match-behaviour", Arrays.stream(MatchMemberCompat.behaviors()).max().orElseThrow());
        p.put("config-status", ConfigStatusWriter.FORMAT_VERSION);
        p.put("cluster-auth", CLUSTER_AUTH);
        p.put("aeron-protocol", AERON_PROTOCOL);
        p.put("cluster-consensus", CLUSTER_CONSENSUS);
        p.put("engine-http", ENGINE_HTTP);
        p.put("nonzero-fill-quote", NONZERO_FILL_QUOTE);
        p.put("market-worst-price-bound", MARKET_WORST_PRICE_BOUND);
        p.put("client-session-limit", CLIENT_SESSION_LIMIT);
        return p;
    }

    /**
     * The environment variables the member accepts, sorted: every name its unknown-setting refusal accepts under its
     * environment prefixes, less the removed names it reads only to refuse them. Names outside those prefixes are
     * not judged by the member and are not listed.
     */
    public static List<String> settings() {
        final List<String> out = new ArrayList<>();
        for (final String name : MatchSettingNames.accepted()) {
            final boolean env = MatchSettingNames.ENV_PREFIXES.stream().anyMatch(name::startsWith);
            if (env && ClusterConfig.removedSettingsRefusal(n -> n.equals(name) ? "" : null) == null) {
                out.add(name);
            }
        }
        out.sort(null);
        return out;
    }

    /** One line of JSON: {@code {"provides":{...},"settings":[...]}}. Names are plain ASCII, nothing to escape. */
    static String json() {
        final StringBuilder sb = new StringBuilder("{\"provides\":{");
        String sep = "";
        for (final Map.Entry<String, Integer> e : provides().entrySet()) {
            sb.append(sep).append('"').append(e.getKey()).append("\":").append(e.getValue());
            sep = ",";
        }
        sb.append("},\"settings\":[");
        sep = "";
        for (final String s : settings()) {
            sb.append(sep).append('"').append(s).append('"');
            sep = ",";
        }
        return sb.append("]}").toString();
    }

    /** Prints {@link #json()}; takes no argument. */
    public static void main(final String[] args) {
        if (args.length != 0) {
            System.err.println("PackageInterfaces takes no argument");
            System.exit(64);
        }
        System.out.println(json());
    }
}

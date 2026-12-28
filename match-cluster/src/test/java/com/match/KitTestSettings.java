// SPDX-License-Identifier: Apache-2.0
package com.match;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The session limit and the cluster-kit settings a member requires and has no default for: the lifecycle
 * bounds, the rejoin probe, {@code CLUSTER_PORT_STRIDE}, the retention floor and the off-box bound, and the settlement
 * journal's retention. The in-JVM tests get them as system properties from the surefire configuration (the pom carries
 * the same values; {@code KitTestSettingsTest} checks they agree); a test that starts a member as a process of its own
 * puts {@link #childEnv()} into its environment first and then its own values over it.
 */
public final class KitTestSettings {

    /** Environment name, property name, value. */
    private record Setting(String env, String property, String value) { }

    private static final Setting[] SETTINGS = {
        new Setting("MATCH_MAX_CLIENT_SESSIONS", "match.max.client.sessions", "50"),
        new Setting("ENGINE_SHUTDOWN_TIMEOUT_MS", "engine.shutdown.timeout.ms", "4000"),
        new Setting("ENGINE_FATAL_EXIT_GRACE_MS", "engine.fatal.exit.grace.ms", "5000"),
        new Setting("TRANSPORT_EXTERNAL_DRIVER_TIMEOUT_MS", "transport.external.driver.timeout.ms", "30000"),
        new Setting("ENGINE_QUORUM_WAIT_MS", "engine.quorum.wait.ms", "120000"),
        new Setting("ENGINE_REJOIN_WAIT_MS", "engine.rejoin.wait.ms", "60000"),
        new Setting("ENGINE_REJOIN_PEER_WINDOW_MS", "engine.rejoin.peer.window.ms", "10000"),
        new Setting("ENGINE_LEADER_ELECT_WAIT_MS", "engine.leader.elect.wait.ms", "300000"),
        new Setting("ENGINE_REJOIN_PROBE_TERM_LENGTH", "engine.rejoin.probe.term.length", "65536"),
        new Setting("ENGINE_REJOIN_PROBE_STREAM_ID", "engine.rejoin.probe.stream.id", "4306"),
        new Setting("ENGINE_CATCHUP_REFUSALS", "engine.catchup.refusals", "3"),
        new Setting("ENGINE_CATCHUP_REFUSAL_WAIT_MS", "engine.catchup.refusal.wait.ms", "30000"),
        new Setting("CLUSTER_PORT_STRIDE", "cluster.port.stride", "0"),
        new Setting("RETENTION_FLOOR", "retention.floor", "apply"),
        new Setting("RETENTION_MEMBER_WAIT_MS", "retention.member.wait.ms", "1800000"),
        new Setting("RETENTION_MEMBER_WAIT_BYTES", "retention.member.wait.bytes", "2147483648"),
        new Setting("RETENTION_PROBE_TIMEOUT_MS", "retention.probe.timeout.ms", "5000"),
        new Setting("RETENTION_RECHECK_MAX_MS", "retention.recheck.max.ms", "60000"),
        new Setting("RETENTION_OFFBOX", "retention.offbox", "off"),
        new Setting("RETENTION_OFFBOX_ALARM_BYTES", "retention.offbox.alarm.bytes", "2147483648"),
        new Setting("RETENTION_OFFBOX_STALE_MS", "retention.offbox.stale.ms", "3600000"),
        new Setting("RETENTION_OFFBOX_MAX_HOLD_BYTES", "retention.offbox.max.hold.bytes", "4294967296"),
        new Setting("JOURNAL_RETENTION_SETTLEMENT", "journal.retention.settlement", "off"),
        // the reader that settles the journal's fills: a test that turns the mode on registers it
        new Setting("JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT", "journal.retention.required.readers.settlement",
                "ct-bridge"),
        new Setting("JOURNAL_RETENTION_POLL_MS", "journal.retention.poll.ms", "60000"),
        new Setting("JOURNAL_RETENTION_PASS_TIMEOUT_MS", "journal.retention.pass.timeout.ms", "10000"),
        new Setting("JOURNAL_RETENTION_ALARM_BYTES", "journal.retention.alarm.bytes", "2147483648"),
        new Setting("JOURNAL_RETENTION_STALE_MS", "journal.retention.stale.ms", "3600000"),
    };

    private static final Map<String, String> ENV;
    private static final Map<String, String> PROPERTIES;

    static {
        final Map<String, String> env = new LinkedHashMap<>();
        final Map<String, String> properties = new LinkedHashMap<>();
        for (final Setting s : SETTINGS) {
            env.put(s.env(), s.value());
            properties.put(s.property(), s.value());
        }
        ENV = Collections.unmodifiableMap(env);
        PROPERTIES = Collections.unmodifiableMap(properties);
    }

    private KitTestSettings() {
    }

    /** Every setting by its environment name: a new map, for a child's environment. */
    public static Map<String, String> childEnv() {
        return new LinkedHashMap<>(ENV);
    }

    /** Every setting by its property name (what the surefire configuration sets). */
    public static Map<String, String> properties() {
        return PROPERTIES;
    }

    /** Whether {@code env} names one of these settings (a rig that cleans its child's environment keeps them). */
    public static boolean isKitEnv(final String env) {
        return ENV.containsKey(env);
    }

    /**
     * Undo a test's {@link System#setProperty}: a property of this fixture goes back to its value, any other is
     * cleared. A test that cleared a fixture property would leave the next test in the JVM without a required setting.
     */
    public static void restore(final String property) {
        final String value = PROPERTIES.get(property);
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The one reader of the boot settings that place a process in the cluster: {@code CLUSTER_NODE} (or
 * {@code -Dnode.id}), {@code CLUSTER_ADDRESSES} (or {@code -Dcluster.addresses}), {@code CLUSTER_PORT_BASE} (or
 * {@code -Dport.base}), {@code BASE_DIR}, and the boot settings of the processes that are not members (the backup's
 * {@code BACKUP_HOST}, {@code BACKUP_INTERVAL_SEC}, {@code BACKUP_STALL_EXIT_SEC}; the gateway's {@code EGRESS_HOST},
 * {@code EGRESS_PORT}, {@code GATEWAY_TYPE}, and with the edge publisher on {@code MARKET_EDGE_MARKETS} and
 * {@code MARKET_EDGE_BUNDLE_MS}). Strict: a missing value, a
 * value the environment and the system property both give differently, a node id that is not a non-negative integer,
 * an empty host entry, a node id that names no host, a port base outside 1..{@value #PORT_BASE_MAX}, a port outside
 * 1..65535, a number outside its range and a state directory that is not an absolute path are refused; nothing is
 * defaulted. Each entry point
 * reads it once and hands the result on; nothing else reads these settings. The same rules and refusal texts as the
 * core's reader; both move to cluster-kit with the next kit release that carries one.
 */
public final class ClusterMembership {

    public static final String NODE_ENV = "CLUSTER_NODE";
    public static final String NODE_PROPERTY = "node.id";
    public static final String ADDRESSES_ENV = "CLUSTER_ADDRESSES";
    public static final String ADDRESSES_PROPERTY = "cluster.addresses";
    public static final String PORT_BASE_ENV = "CLUSTER_PORT_BASE";
    public static final String PORT_BASE_PROPERTY = "port.base";
    public static final String BASE_DIR_ENV = "BASE_DIR";
    /** The highest port base: base + the node endpoint offset (6) still fits 65535. */
    public static final int PORT_BASE_MAX = 65_529;
    /** The exit status of a refused setting (cluster-kit's {@code EngineLifecycle.EXIT_CONFIG}): never restarted. */
    public static final int EXIT_CONFIG = 78;

    /**
     * A refused setting: exit {@value #EXIT_CONFIG}, which the units never restart (a restart cannot fix a setting).
     * An {@link IllegalArgumentException}, so a caller that refuses any bad setting the same way still does.
     */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        Refused(final String text) {
            super(text);
        }

        public int exitCode() {
            return EXIT_CONFIG;
        }

        /** The one line a refused process prints. */
        public String line() {
            return "[CLUSTER-MEMBERSHIP] REFUSED " + getMessage();
        }
    }

    private final int nodeId;
    private final List<String> hosts;
    private final int portBase;
    private final File baseDir;

    private ClusterMembership(final int nodeId, final List<String> hosts, final int portBase, final File baseDir) {
        this.nodeId = nodeId;
        this.hosts = hosts;
        this.portBase = portBase;
        this.baseDir = baseDir;
    }

    /** A member's settings from the production source: the process environment and the system properties. */
    public static ClusterMembership fromEnvironment() {
        return from(System::getenv, System::getProperty);
    }

    /**
     * A member's settings. {@code env} and {@code properties} return the raw value of a name, or null when it is
     * unset.
     */
    public static ClusterMembership from(final UnaryOperator<String> env, final UnaryOperator<String> properties) {
        final List<String> hosts = hosts(env, properties);
        final String node = one(env, properties, NODE_ENV, NODE_PROPERTY);
        if (node == null) {
            throw new Refused(NODE_ENV + " is required (this member's id)");
        }
        final int id;
        try {
            id = Integer.parseInt(node);
        } catch (final NumberFormatException e) {
            throw new Refused(NODE_ENV + " '" + node + "' is not a member id (a non-negative integer)");
        }
        if (id < 0) {
            throw new Refused(NODE_ENV + " '" + node + "' is not a member id (a non-negative integer)");
        }
        if (id >= hosts.size()) {
            throw new Refused(NODE_ENV + " " + id + " names no member: " + ADDRESSES_ENV + " lists "
                    + hosts.size() + (hosts.size() == 1 ? " host" : " hosts"));
        }
        return new ClusterMembership(id, hosts, portBase(env, properties), baseDir(env));
    }

    /**
     * The member hosts of {@code CLUSTER_ADDRESSES}, in member-id order: required, comma-separated, no empty entry.
     */
    public static List<String> hosts(final UnaryOperator<String> env, final UnaryOperator<String> properties) {
        final String value = one(env, properties, ADDRESSES_ENV, ADDRESSES_PROPERTY);
        if (value == null) {
            throw new Refused(ADDRESSES_ENV + " is required (one host per member)");
        }
        final List<String> out = new ArrayList<>();
        for (final String h : value.split(",", -1)) {
            if (h.isBlank()) {
                throw new Refused(ADDRESSES_ENV + " has an empty entry: '" + value + "'");
            }
            out.add(h.trim());
        }
        return List.copyOf(out);
    }

    /** {@code CLUSTER_PORT_BASE}: required, an integer in 1..{@value #PORT_BASE_MAX}. */
    public static int portBase(final UnaryOperator<String> env, final UnaryOperator<String> properties) {
        final String value = one(env, properties, PORT_BASE_ENV, PORT_BASE_PROPERTY);
        if (value == null) {
            throw new Refused(PORT_BASE_ENV + " is required (the first port of the member's port block)");
        }
        final int base = parseIntIn(value, 1, PORT_BASE_MAX);
        if (base < 0) {
            throw new Refused(PORT_BASE_ENV + " '" + value + "' is not a port base (an integer in 1.."
                    + PORT_BASE_MAX + ")");
        }
        return base;
    }

    /**
     * {@code BASE_DIR}: required and absolute. A relative path would resolve against whatever directory the process
     * was started in, which is a default by another name.
     */
    public static File baseDir(final UnaryOperator<String> env) {
        final String value = trimmed(env.apply(BASE_DIR_ENV));
        if (value == null) {
            throw new Refused(BASE_DIR_ENV + " is required (the state directory, on disk)");
        }
        final File dir = new File(value);
        if (!dir.isAbsolute()) {
            throw new Refused(BASE_DIR_ENV + " '" + value + "' is not an absolute path");
        }
        return dir;
    }

    /**
     * A required text setting ({@code BACKUP_HOST}, {@code EGRESS_HOST}, {@code GATEWAY_TYPE}); {@code what} says what
     * it names. A null {@code propertyName} reads the environment only.
     */
    public static String required(final UnaryOperator<String> env, final UnaryOperator<String> properties,
                                  final String envName, final String propertyName, final String what) {
        final String value = one(env, properties, envName, propertyName);
        if (value == null) {
            throw new Refused(envName + " is required (" + what + ")");
        }
        return value;
    }

    /**
     * A required name setting ({@code GATEWAY_TYPE}): lower-case letters, digits and '-' only, since it becomes part
     * of a path; {@code what} says what it names.
     */
    public static String name(final UnaryOperator<String> env, final UnaryOperator<String> properties,
                              final String envName, final String propertyName, final String what) {
        final String value = required(env, properties, envName, propertyName, what);
        if (!value.matches("[a-z0-9-]+")) {
            throw new Refused(envName + " '" + value + "' is not a name (lower-case letters, digits and '-')");
        }
        return value;
    }

    /** A required port setting ({@code EGRESS_PORT}): an integer in 1..65535; {@code what} says what it names. */
    public static int port(final UnaryOperator<String> env, final UnaryOperator<String> properties,
                           final String envName, final String propertyName, final String what) {
        final String value = required(env, properties, envName, propertyName, what);
        final int port = parseIntIn(value, 1, 65_535);
        if (port < 0) {
            throw new Refused(envName + " '" + value + "' is not a port (an integer in 1..65535)");
        }
        return port;
    }

    /**
     * A required integer setting in [{@code min}, {@code max}] ({@code BACKUP_INTERVAL_SEC},
     * {@code MARKET_EDGE_BUNDLE_MS}); {@code what} says what it is.
     */
    public static long integer(final UnaryOperator<String> env, final UnaryOperator<String> properties,
                               final String envName, final String propertyName, final String what,
                               final long min, final long max) {
        final String value = required(env, properties, envName, propertyName, what);
        long v;
        try {
            v = Long.parseLong(value);
        } catch (final NumberFormatException e) {
            v = Long.MIN_VALUE;
        }
        if (v < min || v > max) {
            throw new Refused(envName + " '" + value + "' is not an integer in " + min + ".." + max);
        }
        return v;
    }

    /**
     * A required list of ids ({@code MARKET_EDGE_MARKETS}): comma-separated integers in 1..2147483647, no empty entry,
     * at least one; {@code what} says what they are.
     */
    public static int[] ids(final UnaryOperator<String> env, final UnaryOperator<String> properties,
                            final String envName, final String propertyName, final String what) {
        final String value = required(env, properties, envName, propertyName, what);
        final String[] parts = value.split(",", -1);
        final int[] ids = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            final int id = parseIntIn(parts[i].trim(), 1, Integer.MAX_VALUE);
            if (id < 0) {
                throw new Refused(envName + " '" + value + "' is not a list of ids (comma-separated integers >= 1)");
            }
            ids[i] = id;
        }
        return ids;
    }

    /** {@code value} as an int in [min, max], or -1 when it is not one. */
    private static int parseIntIn(final String value, final int min, final int max) {
        final int v;
        try {
            v = Integer.parseInt(value);
        } catch (final NumberFormatException e) {
            return -1;
        }
        return v < min || v > max ? -1 : v;
    }

    /**
     * The value given by the environment or the property (blank is unset; a null property name reads the environment
     * only); both set and different is refused.
     */
    private static String one(final UnaryOperator<String> env, final UnaryOperator<String> properties,
                              final String envName, final String propertyName) {
        final String e = trimmed(env.apply(envName));
        final String p = propertyName == null ? null : trimmed(properties.apply(propertyName));
        if (e != null && p != null && !e.equals(p)) {
            throw new Refused(envName + "='" + e + "' and -D" + propertyName + "='" + p
                    + "' disagree; set one");
        }
        return e != null ? e : p;
    }

    private static String trimmed(final String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    public int nodeId() {
        return nodeId;
    }

    /** The member hosts, in member-id order (immutable). */
    public List<String> hosts() {
        return hosts;
    }

    /** {@code CLUSTER_PORT_BASE}: the first port of the member's port block. */
    public int portBase() {
        return portBase;
    }

    /** {@code BASE_DIR}: the member's state directory (absolute). */
    public File baseDir() {
        return baseDir;
    }
}

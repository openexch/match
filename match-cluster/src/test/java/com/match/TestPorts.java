// SPDX-License-Identifier: Apache-2.0
package com.match;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/**
 * The ports the tests bind, kept below Linux's ephemeral range (net.ipv4.ip_local_port_range, 32768-60999 by default).
 *
 * <p>A port inside that range can be taken at any moment by the kernel as the source port of an unrelated outgoing
 * socket, so a member that is down for a restart can find its own port gone when it comes back (seen as an endless
 * {@code BindException} in {@code Election.addCatchupLogDestination}). Asking the OS for a free port
 * ({@code new ServerSocket(0)}) and binding it later is the same race twice over: the port it hands out is an
 * ephemeral one, and it is free only at the moment of asking.</p>
 *
 * <p>Two kinds of port:</p>
 * <ul>
 *   <li>a rig's fixed port base: the ten 100-port slots from the base up ({@code base + slot x 100 + offset}) must end
 *   at or below 32768, and the base must sit above the dynamic window; {@link #requireRigBase} refuses any other;</li>
 *   <li>a port a test only needs to be free (a JDWP port, a probe port, a pull endpoint, a one-member base at stride
 *   0): {@link #port} and {@link #base} hand them out in order from [{@value #DYNAMIC_FIRST}, {@value #DYNAMIC_END}),
 *   skipping any that something on this host has bound. Nothing else hands out ports there, so a port stays free
 *   between the check and the bind unless another test process on this host binds it on purpose.</li>
 * </ul>
 *
 * <p>Test classes run one at a time (surefire forkCount 1, one CI shard per runner), each in its own JVM, so every class
 * starts the window from the beginning.</p>
 */
public final class TestPorts {

    /** The first port of the default ephemeral range. */
    public static final int EPHEMERAL_FIRST = 32_768;
    /** The ports a rig's base may claim: ten 100-port slots. */
    public static final int RIG_SPAN = 1_000;
    public static final int DYNAMIC_FIRST = 10_000;
    public static final int DYNAMIC_END = 11_000;
    /** A {@link #base}: room for every offset of one member at stride 0. */
    public static final int BASE_SPAN = 20;

    private static int next = DYNAMIC_FIRST;

    /** {@code portBase}, if its rig's ports stay between the dynamic window and the ephemeral range. */
    public static int requireRigBase(final int portBase) {
        if (portBase < DYNAMIC_END || portBase + RIG_SPAN > EPHEMERAL_FIRST) {
            throw new IllegalArgumentException("rig port base " + portBase + ": its ports " + portBase + ".."
                    + (portBase + RIG_SPAN - 1) + " must lie in [" + DYNAMIC_END + ", " + EPHEMERAL_FIRST
                    + "), above the dynamic test ports and below the ephemeral range");
        }
        return portBase;
    }

    /** The next port of the window that is free for TCP and UDP now. */
    public static int port() {
        return take(1);
    }

    /** The first of the next {@value #BASE_SPAN} consecutive ports of the window that are all free now. */
    public static int base() {
        return take(BASE_SPAN);
    }

    private static synchronized int take(final int span) {
        for (int p = next; p + span <= DYNAMIC_END; p++) {
            if (allFree(p, span)) {
                next = p + span;
                return p;
            }
        }
        throw new IllegalStateException("no " + span + " free consecutive ports left in [" + DYNAMIC_FIRST + ", "
                + DYNAMIC_END + ") (next " + next + ")");
    }

    private static boolean allFree(final int first, final int span) {
        for (int p = first; p < first + span; p++) {
            if (!free(p)) {
                return false;
            }
        }
        return true;
    }

    private static boolean free(final int port) {
        try (ServerSocket tcp = new ServerSocket()) {
            tcp.setReuseAddress(false);
            tcp.bind(new InetSocketAddress(port));
        } catch (final IOException e) {
            return false;
        }
        try (DatagramSocket udp = new DatagramSocket(null)) {
            udp.bind(new InetSocketAddress(port));
        } catch (final IOException e) {
            return false;
        }
        return true;
    }

    private TestPorts() {
    }
}

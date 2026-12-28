// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig;
import io.aeron.driver.MediaDriver;
import org.agrona.SystemUtil;
import org.junit.Test;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The embedded driver and {@code deploy/media-driver/driver.properties} are one driver with the same settings. */
public class EmbeddedDriverSettingsTest {

    private static final long MB = 1024 * 1024;
    private static final long US = 1_000;
    private static final long MS = 1_000_000;

    /** What the embedded launch hands to Aeron, by the property names of the external driver's file. */
    private static Map<String, Long> embedded() {
        final MediaDriver.Context c = AeronCluster.embeddedDriverTimeouts(ClusterConfig.embeddedDriver("unused"),
                TransportConfig.DriverTimeouts.defaults());
        final Map<String, Long> v = new TreeMap<>();
        v.put("aeron.dir.delete.on.start", c.dirDeleteOnStart() ? 1L : 0L);
        v.put("aeron.dir.delete.on.shutdown", c.dirDeleteOnShutdown() ? 1L : 0L);
        v.put("aeron.term.buffer.sparse.file", c.termBufferSparseFile() ? 1L : 0L);
        v.put("aeron.term.buffer.length", (long) c.publicationTermBufferLength());
        v.put("aeron.ipc.term.buffer.length", (long) c.ipcTermBufferLength());
        v.put("aeron.mtu.length", (long) c.mtuLength());
        v.put("aeron.socket.so_sndbuf", (long) c.socketSndbufLength());
        v.put("aeron.socket.so_rcvbuf", (long) c.socketRcvbufLength());
        v.put("aeron.rcv.initial.window.length", (long) c.initialWindowLength());
        v.put("aeron.timer.interval", c.timerIntervalNs());
        v.put("aeron.client.liveness.timeout", c.clientLivenessTimeoutNs());
        v.put("aeron.publication.unblock.timeout", c.publicationUnblockTimeoutNs());
        v.put("aeron.untethered.window.limit.timeout", c.untetheredWindowLimitTimeoutNs());
        v.put("aeron.untethered.resting.timeout", c.untetheredRestingTimeoutNs());
        v.put("aeron.nak.unicast.delay", c.nakUnicastDelayNs());
        v.put("aeron.nak.multicast.max.backoff", c.nakMulticastMaxBackoffNs());
        v.put("aeron.retransmit.unicast.delay", c.retransmitUnicastDelayNs());
        return v;
    }

    /** Values, not only the comparison: a change of both at once is seen here. */
    @Test
    public void theSettingsAreTheseOnes() {
        final Map<String, Long> v = embedded();
        assertEquals(16 * MB, (long) v.get("aeron.term.buffer.length"));
        assertEquals(16 * MB, (long) v.get("aeron.ipc.term.buffer.length"));
        assertEquals(4 * MB, (long) v.get("aeron.socket.so_sndbuf"));
        assertEquals(4 * MB, (long) v.get("aeron.socket.so_rcvbuf"));
        assertEquals(4 * MB, (long) v.get("aeron.rcv.initial.window.length"));
        assertEquals(8192, (long) v.get("aeron.mtu.length"));
        assertEquals(500 * US, (long) v.get("aeron.timer.interval"));
        assertEquals(5_000 * MS, (long) v.get("aeron.client.liveness.timeout"));
        assertEquals(10_000 * MS, (long) v.get("aeron.publication.unblock.timeout"));
        assertEquals(100 * MS, (long) v.get("aeron.untethered.window.limit.timeout"));
        assertEquals(100 * MS, (long) v.get("aeron.untethered.resting.timeout"));
        assertEquals(500, ClusterConfig.embeddedDriver("unused").driverTimeoutMs());
        // the external driver's default: the cluster log does not wait for its slowest follower
        assertEquals(io.aeron.driver.MaxMulticastFlowControlSupplier.class,
                ClusterConfig.embeddedDriver("unused").multicastFlowControlSupplier().getClass());
    }

    @Test
    public void theExternalDriversFileSaysTheSame() throws Exception {
        final Properties file = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of("..", "deploy", "media-driver", "driver.properties"))) {
            file.load(r);
        }
        final Map<String, Long> embedded = embedded();
        final Set<String> unknown = new HashSet<>(file.stringPropertyNames());
        unknown.removeAll(embedded.keySet());
        assertTrue("a setting of the file that this test does not compare: " + unknown, unknown.isEmpty());
        embedded.forEach((name, value) -> assertEquals(name, value, parse(name, file.getProperty(name))));
    }

    private static Long parse(final String name, final String raw) {
        if (raw == null) {
            return null;
        }
        if (raw.equals("true") || raw.equals("false")) {
            return raw.equals("true") ? 1L : 0L;
        }
        return raw.endsWith("s") ? SystemUtil.parseDuration(name, raw) : SystemUtil.parseSize(name, raw);
    }
}

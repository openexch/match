// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import org.junit.Test;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static com.match.infrastructure.persistence.ImmediateOrderTimeLimitTest.before;
import static com.match.infrastructure.persistence.TifFrames.*;
import static org.junit.Assert.assertTrue;

/**
 * The counters of the immediate orders' time limit on the production service's /metrics. A class of its own because the
 * endpoint needs a CPU core of its own ({@code ./test-mvn}), which the fast run does not reserve; the rule itself is in
 * {@link ImmediateOrderTimeLimitTest}.
 */
public class ImmediateOrderMetricsTest {

    private static final long T0 = 1_700_000_000_000_000L;

    @Test
    public void lateUnlimitedAndInvalidOrdersAreCountedOnMetrics() throws Exception {
        for (final boolean direct : new boolean[]{false, true}) {
            final int port = com.match.TestPorts.port();
            try (MatchLogTimeMonotoneTest.Member m = new MatchLogTimeMonotoneTest.Member(true)) {
                m.svc.service.nodeEndpointPort(port);
                m.start();
                m.term(1, T0);
                m.apply(ClusterSessionClass.ADMIN, T0 + 100, config(direct, 100, 16));
                m.apply(ClusterSessionClass.FORWARDER, T0 + 500, limit(1, 0, 100, ASK, 60_000, 5, GTC));
                // late, in time, without a limit, and a limit on an order that takes none
                m.apply(ClusterSessionClass.FORWARDER, T0 + 500,
                        before(limit(9, 0, 200, BID, 60_000, 1, IOC), T0 + 499));
                m.apply(ClusterSessionClass.FORWARDER, T0 + 500,
                        before(limit(10, 0, 200, BID, 60_000, 1, IOC), T0 + 500));
                m.apply(ClusterSessionClass.FORWARDER, T0 + 600, limit(12, 0, 200, BID, 60_000, 1, IOC));
                m.apply(ClusterSessionClass.FORWARDER, T0 + 600,
                        before(limit(11, 0, 200, BID, 60_000, 1, GTC), T0 + 900));

                final String metrics;
                try (InputStream in = URI.create("http://127.0.0.1:" + port + "/metrics").toURL().openStream()) {
                    metrics = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                assertTrue(metrics, metrics.contains("\nmatch_too_late_total 1\n"));
                assertTrue(metrics, metrics.contains("\nmatch_immediate_without_limit_total 1\n"));
                assertTrue(metrics, metrics.contains("\nmatch_durable_invalid_execute_before_total 1\n"));
            }
        }
    }
}

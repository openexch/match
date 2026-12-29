// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.member.StateCheck;
import com.openexchange.cluster.member.StateCheckRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@code GET /state-check} of a member that takes no snapshot here: there, strict, and never without an answer. */
public class StateCheckRouteTest {

    private static final long GENESIS = 77L;

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();
    private final HttpClient http = HttpClient.newHttpClient();
    private final int port = com.match.TestPorts.port();

    /** Full snapshots, the default. A request is answered, and the answer is that the digest is not known. */
    @Test
    public void theRouteIsStrictAndOnFullSnapshotsTheDigestIsNotKnown() throws Exception {
        final MeStubCluster c = new MeStubCluster();
        c.clusterDir = tmp.getRoot();
        final AppClusteredService s = new AppClusteredService();
        s.nodeEndpointPort(port);
        s.failFast = () -> { throw new AssertionError("failFast"); };
        try {
            s.onStart(c, null);
            final HttpResponse<String> idle = send("GET", "");
            assertEquals(200, idle.statusCode());
            assertTrue(idle.body(), idle.body().startsWith("{\"id\":null,\"state\":\"idle\",\"position\":null,"));
            assertEquals("a query", 400, send("GET", "?id=1").statusCode());
            assertEquals("another method", 405, send("POST", "").statusCode());
            assertEquals("a longer path", 404, send("GET", "/x").statusCode());

            final java.lang.reflect.Field genesis = AppClusteredService.class.getDeclaredField("publishedGenesisId");
            genesis.setAccessible(true);
            genesis.set(s, GENESIS);
            final Path file = StateCheckRequest.file(tmp.getRoot());
            Files.createDirectories(file.getParent());
            Files.write(file, new StateCheckRequest("off", GENESIS, System.currentTimeMillis() + 60_000, 1_000, false)
                    .encode());
            final long deadline = System.nanoTime() + 20_000_000_000L;
            String body;
            do {
                assertTrue("an answer in time", System.nanoTime() - deadline < 0);
                s.shadow().onBackgroundWork(System.nanoTime(), 0L, 0); // as the duty cycle does
                Thread.sleep(20);
                body = send("GET", "").body();
            } while (!body.contains("\"id\":\"off\""));
            assertTrue(body, body.contains("\"state\":\"not_known\"") && body.contains("\"digest\":null")
                    && body.endsWith("\"reason\":\"not_shadow_mode\"}"));
        } finally {
            s.onTerminate(c);
        }
    }

    private HttpResponse<String> send(final String method, final String after) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + StateCheck.ROUTE + after))
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }
}

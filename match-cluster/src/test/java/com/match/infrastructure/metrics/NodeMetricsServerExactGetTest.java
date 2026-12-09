// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code /metrics} answers only a GET of exactly its path with no query and no body: a longer path is 404 (the JDK
 * server matches contexts by prefix), another method 405, a query or a body 400.
 */
public class NodeMetricsServerExactGetTest {

    private final NodeMetricsServer server = new NodeMetricsServer(new NodeMetrics());
    private final HttpClient client = HttpClient.newHttpClient();

    @Before
    public void start() throws Exception {
        server.start(0);
    }

    @After
    public void stop() {
        server.stop();
    }

    private HttpResponse<String> send(final String method, final String path, final String body) throws Exception {
        final HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    public void theExactPathAnswers() throws Exception {
        final HttpResponse<String> r = send("GET", "/metrics", null);
        assertEquals(200, r.statusCode());
        assertTrue(r.body(), r.body().contains("match_cluster_role "));
    }

    @Test
    public void aLongerPathIsNotFound() throws Exception {
        for (final String path : new String[] {"/metricsx", "/metrics/", "/metrics/anything", "/"}) {
            assertEquals(path, 404, send("GET", path, null).statusCode());
        }
    }

    @Test
    public void anotherMethodIsRefused() throws Exception {
        for (final String method : new String[] {"POST", "PUT", "DELETE"}) {
            final HttpResponse<String> r = send(method, "/metrics", null);
            assertEquals(method, 405, r.statusCode());
            assertEquals(method, "GET", r.headers().firstValue("Allow").orElse(""));
        }
    }

    @Test
    public void aQueryOrABodyIsRefused() throws Exception {
        assertEquals(400, send("GET", "/metrics?format=json", null).statusCode());
        assertEquals(400, send("GET", "/metrics", "{}").statusCode());
    }
}

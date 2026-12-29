// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.persistence.MeClusterHarness.Member;
import com.openexchange.cluster.member.StateCheck;
import com.openexchange.cluster.member.StateCheckRequest;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * The state check on three real members: asked before one snapshot, the leader and both followers answer one digest for
 * its position, the one the images written there carry. A member that came back from an image answers the same as the
 * others, and a member whose state no log gives answers another one.
 */
public class StateCheckClusterTest {

    private static final Pattern IMAGE_DIGEST =
            Pattern.compile("(?m)^match_snapshot_image_digest\\{producer=\"F(\\d+)\",copy=\"0\"} (\\d+)$");

    private final HttpClient http = HttpClient.newHttpClient();

    @Test(timeout = 600_000)
    public void theMembersAnswerOneDigestAndAChangedMemberAnotherOne() throws Exception {
        try (MeShadowRig r = new MeShadowRig(23400, "state-check").start(); AeronCluster second = r.h.connect()) {
            r.orders(200);
            r.ordersOf(second, 50); // two rows in the session table behind the image
            r.awaitVerified(r.snapshot());
            for (final Member m : r.h.members) {
                assertEquals("nobody asked member " + m.id, "\"idle\"", field(answer(m), "state"));
            }

            final Member leader = r.h.awaitLeaderQuietly();
            r.orders(100);
            final String[] one = measure(r, leader, "one");
            assertEquals("one state: " + String.join(" ", one), one[0], one[1]);
            assertEquals("one state: " + String.join(" ", one), one[0], one[2]);
            awaitImageDigests(r, leader, one);

            // its term base now comes from its own disk, and its tables were built by a restore
            final Member back = r.followers(leader).get(0);
            r.restart(back);
            r.awaitJoined(back);
            r.orders(100);
            r.awaitVerified(r.snapshot());
            final String[] restored = measure(r, leader, "restored");
            assertEquals("member " + back.id + " restored one state", restored[leader.id], restored[back.id]);
            assertEquals(restored[0], restored[1]);
            assertEquals(restored[0], restored[2]);
            assertNotEquals("the state moved", one[0], restored[0]);

            back.engine().advanceLogTime(Long.MAX_VALUE / 2); // a state no log gives
            final String[] changed = measure(r, leader, "changed");
            final Member other = r.followers(leader).get(1);
            assertEquals("the two that were not touched", changed[leader.id], changed[other.id]);
            assertNotEquals("another log time on member " + back.id, changed[leader.id], changed[back.id]);
            for (final Member m : r.h.members) {
                assertEquals("member " + m.id + " goes on", 0, m.failFast.get());
            }
        }
    }

    /** All three armed, then one snapshot; the digests by member id. */
    private String[] measure(final MeShadowRig r, final Member leader, final String id) throws Exception {
        for (final Member m : r.h.members) {
            final Path file = StateCheckRequest.file(MeShadowRig.clusterDir(m));
            Files.createDirectories(file.getParent());
            final Path temp = file.resolveSibling(StateCheckRequest.TEMP_FILE_NAME);
            Files.write(temp, new StateCheckRequest(id, MeShadowRig.GENESIS, System.currentTimeMillis() + 300_000,
                    StateCheckRequest.MAX_MAX_PAUSE_MS, false).encode());
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
        }
        for (final Member m : r.h.members) {
            assertEquals("member " + m.id + ": " + answerTo(r, m, id, false), "\"armed\"",
                    field(answer(m), "state"));
        }
        final long position = r.snapshot();
        final String[] digests = new String[r.h.members.length];
        for (final Member m : r.h.members) {
            final String a = answerTo(r, m, id, true);
            System.out.println("[TEST] member " + m.id + " " + a);
            assertEquals(a, "\"measured\"", field(a, "state"));
            assertEquals(a, Long.toString(position), field(a, "position"));
            assertEquals(a, m == leader ? "\"leader\"" : "\"follower\"", field(a, "role"));
            assertEquals("both followers write here: " + a, Boolean.toString(m != leader), field(a, "imageWritten"));
            digests[m.id] = field(a, "digest").replace("\"", "");
        }
        return digests;
    }

    /** {@code match_snapshot_image_digest} of both followers' images, on the page of each follower: a leader pulls none. */
    private void awaitImageDigests(final MeShadowRig r, final Member leader, final String[] digests) {
        for (final Member m : r.followers(leader)) {
            r.await(() -> {
                int images = 0;
                for (final Matcher i = IMAGE_DIGEST.matcher(m.metrics()); i.find(); images++) {
                    final int producer = Integer.parseInt(i.group(1));
                    if (producer == leader.id || !digests[producer].equals(i.group(2))) {
                        return false; // an earlier position until the pair of this one is known
                    }
                }
                return images == 2;
            }, "the digests " + String.join(" ", digests) + " on the page of member " + m.id);
        }
    }

    /** The answer to {@code id}: the first one, or the one after {@code armed}. */
    private String answerTo(final MeShadowRig r, final Member m, final String id, final boolean last) {
        final String[] seen = {""};
        r.await(() -> {
            seen[0] = answer(m);
            return field(seen[0], "id").equals('"' + id + '"')
                    && !(last && field(seen[0], "state").equals("\"armed\""));
        }, "member " + m.id + "'s answer to " + id);
        return seen[0];
    }

    private String answer(final Member m) {
        try {
            final HttpResponse<String> reply = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + m.service.nodeEndpointPort() + StateCheck.ROUTE)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(reply.body(), 200, reply.statusCode());
            return reply.body();
        } catch (final java.io.IOException | InterruptedException e) {
            throw new AssertionError("member " + m.id, e);
        }
    }

    private static String field(final String json, final String key) {
        final Matcher m = Pattern.compile("\"" + key + "\":(\"[^\"]*\"|[^,}]*)").matcher(json);
        assertTrue(key + " in " + json, m.find());
        return m.group(1);
    }
}

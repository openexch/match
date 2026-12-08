// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.match.infrastructure.persistence.TestAuth;
import com.openexchange.cluster.auth.ClusterPrincipal;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.archive.codecs.ArchiveIdRequestDecoder;
import io.aeron.security.SessionProxy;
import org.junit.Test;

import java.io.File;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The exact allowed set of every archive request, per principal and per archive: every {@code *Request*Decoder} of
 * {@code io.aeron.archive.codecs} (read from the Aeron jar, so a request added by an Aeron upgrade lands in a row
 * here and is refused to every reader until it is listed) is put to {@link ArchiveAuthority#authorisationService()}
 * for the owner, the catalog probe, the admitted GATEWAY journal reader, another GATEWAY key, and a REPLICA key.
 */
public class ArchiveAuthorityTableTest {

    /** What a reader may send: listed by name here, not taken from {@link ArchiveAuthority#READ_ACTIONS}. */
    private static final Set<String> READ = new TreeSet<>(Set.of(
            "ArchiveIdRequestDecoder", "KeepAliveRequestDecoder",
            "ReplayRequestDecoder", "BoundedReplayRequestDecoder", "ReplayTokenRequestDecoder",
            "ListRecordingsRequestDecoder", "ListRecordingsForUriRequestDecoder", "ListRecordingRequestDecoder",
            "ListRecordingSubscriptionsRequestDecoder", "FindLastMatchingRecordingRequestDecoder",
            "RecordingPositionRequestDecoder", "StartPositionRequestDecoder", "StopPositionRequestDecoder",
            "MaxRecordedPositionRequestDecoder"));

    /** SCAFFOLDING with {@link ArchiveAuthority#CATALOG_ACTIONS}: what the kit's uncredentialed probe may send. */
    private static final Set<String> CATALOG = new TreeSet<>(Set.of(
            "ArchiveIdRequestDecoder", "KeepAliveRequestDecoder", "ListRecordingRequestDecoder",
            "ListRecordingsForUriRequestDecoder", "RecordingPositionRequestDecoder"));

    private static final int PROTOCOL = ArchiveAuthority.ARCHIVE_PROTOCOL_ID;

    /** Every request decoder of the archive codecs: simple name to TEMPLATE_ID. */
    private static Map<String, Integer> requestDecoders() throws Exception {
        final File jar = new File(ArchiveIdRequestDecoder.class.getProtectionDomain().getCodeSource().getLocation()
                .toURI());
        final Map<String, Integer> out = new LinkedHashMap<>();
        try (JarFile jf = new JarFile(jar)) {
            final Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                final String n = entries.nextElement().getName();
                if (!n.startsWith("io/aeron/archive/codecs/") || !n.endsWith(".class") || n.contains("$")) {
                    continue;
                }
                final String simple = n.substring("io/aeron/archive/codecs/".length(), n.length() - ".class".length());
                if (simple.contains("/") || !simple.matches(".*Request.*Decoder")) {
                    continue;
                }
                final Class<?> c = Class.forName("io.aeron.archive.codecs." + simple);
                out.put(simple, c.getField("TEMPLATE_ID").getInt(null));
            }
        }
        return out;
    }

    /** The principal the archive hands the authorisation service for a session the gate admitted. */
    private static byte[] principalOf(final ArchiveAuthority authority, final byte[] credentials) {
        final byte[][] minted = {null};
        final long sessionId = 42;
        authority.authenticator().onConnectRequest(sessionId, credentials, 0);
        authority.authenticator().onConnectedSession(new SessionProxy() {
            public long sessionId() {
                return sessionId;
            }

            public boolean challenge(final byte[] encodedChallenge) {
                return false;
            }

            public boolean authenticate(final byte[] encodedPrincipal) {
                minted[0] = encodedPrincipal;
                return true;
            }

            public void reject() {
            }
        }, 0);
        return minted[0];
    }

    private static Set<String> allowed(final ArchiveAuthority authority, final Map<String, Integer> decoders,
                                       final byte[] principal) {
        final Set<String> out = new TreeSet<>();
        decoders.forEach((name, id) -> {
            if (authority.authorisationService().isAuthorised(PROTOCOL, id, null, principal)) {
                out.add(name);
            }
        });
        return out;
    }

    @Test
    public void everyArchiveRequestHasTheExactAllowedSetPerPrincipal() throws Exception {
        final Map<String, Integer> decoders = requestDecoders();
        assertTrue("the scan found the archive's requests: " + decoders.keySet(), decoders.size() > 30);
        assertTrue(decoders.keySet().containsAll(READ));
        assertTrue(decoders.containsKey("StopReplayRequestDecoder"));
        assertTrue(decoders.containsKey("PurgeRecordingRequestDecoder"));
        final Set<String> all = new TreeSet<>(decoders.keySet());

        final ArchiveAuthority journal = ArchiveAuthority.journal(TestAuth.keyTable(), TestAuth.JOURNAL_READERS);
        final ArchiveAuthority member = ArchiveAuthority.member(TestAuth.keyTable());

        // the principals each archive mints for its sessions (none when the gate rejects the credential)
        final byte[] journalOwner = principalOf(journal, journal.ownerCredentials().encodedCredentials());
        final byte[] memberOwner = principalOf(member, member.ownerCredentials().encodedCredentials());
        final byte[] catalog = principalOf(member, new byte[0]);
        assertEquals("the journal archive admits no uncredentialed session", null,
                principalOf(journal, new byte[0]));
        assertEquals("the journal archive rejects a GATEWAY key it does not name", null,
                principalOf(journal, TestAuth.otherGateway().encode()));

        final byte[] gatewayAllowed = TestAuth.principal(ClusterSessionClass.GATEWAY);
        final byte[] gatewayOther = ClusterPrincipal.anyUser(ClusterSessionClass.GATEWAY, 3).encode();
        final byte[] replica = TestAuth.principal(ClusterSessionClass.REPLICA);
        assertEquals(java.util.Arrays.toString(gatewayAllowed), java.util.Arrays.toString(
                principalOf(journal, TestAuth.credentialsOf(ClusterSessionClass.GATEWAY).encode())));

        final Set<String> none = new TreeSet<>();
        // owner: every request, on its own archive
        assertEquals(all, allowed(journal, decoders, journalOwner));
        assertEquals(all, allowed(member, decoders, memberOwner));
        // catalog probe (SCAFFOLDING): descriptors and positions on the member archive; nothing on the journal
        assertEquals(CATALOG, allowed(member, decoders, catalog));
        assertEquals(none, allowed(journal, decoders, catalog));
        // the admitted GATEWAY journal reader: reads on the journal archive, nothing on the member archive
        assertEquals(READ, allowed(journal, decoders, gatewayAllowed));
        assertEquals(none, allowed(member, decoders, gatewayAllowed));
        // another GATEWAY key: nothing anywhere (rejected at connect too, above)
        assertEquals(none, allowed(journal, decoders, gatewayOther));
        assertEquals(none, allowed(member, decoders, gatewayOther));
        // REPLICA: reads on the member archive, nothing on the journal archive
        assertEquals(READ, allowed(member, decoders, replica));
        assertEquals(none, allowed(journal, decoders, replica));

        // neither StopReplay nor StopAllReplays is a read: a reader cannot end another session's replay
        assertFalse(READ.contains("StopReplayRequestDecoder"));
        assertFalse(READ.contains("StopAllReplaysRequestDecoder"));
        // the action list the code carries is the one named here
        final Set<String> code = new TreeSet<>();
        for (final int id : ArchiveAuthority.READ_ACTIONS) {
            decoders.forEach((name, t) -> {
                if (t == id) {
                    code.add(name);
                }
            });
        }
        assertEquals(READ, code);

        // another protocol (the cluster's own codecs): nothing, owner included
        assertFalse(journal.authorisationService().isAuthorised(PROTOCOL + 1,
                decoders.get("ReplayRequestDecoder"), null, journalOwner));
        assertFalse(member.authorisationService().isAuthorised(PROTOCOL + 1,
                decoders.get("ReplayRequestDecoder"), null, memberOwner));
    }

    /** {@code /metrics}: one series per archive and counter, labelled {@code archive="member"|"journal"}. */
    @Test
    public void theCountersRenderOneSeriesPerArchive() {
        final ArchiveAuthority journal = ArchiveAuthority.journal(TestAuth.keyTable(), TestAuth.JOURNAL_READERS);
        final ArchiveAuthority member = ArchiveAuthority.member(TestAuth.keyTable());
        principalOf(member, member.ownerCredentials().encodedCredentials());
        principalOf(member, new byte[0]);
        principalOf(journal, TestAuth.otherGateway().encode());
        member.authorisationService().isAuthorised(PROTOCOL, decoders("PurgeRecordingRequestDecoder"), null,
                TestAuth.principal(ClusterSessionClass.REPLICA));

        final String body = ArchiveAuthority.renderMetrics(member, journal);
        assertTrue(body, body.contains("\nmatch_archive_auth_owner_sessions_total{archive=\"member\"} 1\n"));
        assertTrue(body, body.contains("\nmatch_archive_auth_owner_sessions_total{archive=\"journal\"} 0\n"));
        assertTrue(body, body.contains("\nmatch_archive_auth_catalog_sessions_total{archive=\"member\"} 1\n"));
        assertTrue(body, body.contains("\nmatch_archive_auth_rejected_sessions_total{archive=\"journal\"} 1\n"));
        assertTrue(body, body.contains("\nmatch_archive_auth_denied_requests_total{archive=\"member\"} 1\n"));
        assertTrue(body, body.contains("\nmatch_archive_auth_reader_sessions_total{archive=\"journal\"} 0\n"));
        assertEquals("one HELP and TYPE per name", 5, body.lines().filter(l -> l.startsWith("# TYPE ")).count());
        assertFalse(ArchiveAuthority.renderMetrics(member, null).contains("archive=\"journal\""));
        assertEquals("", ArchiveAuthority.renderMetrics(null, null));
    }

    private static int decoders(final String name) {
        try {
            return requestDecoders().get(name);
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }
}

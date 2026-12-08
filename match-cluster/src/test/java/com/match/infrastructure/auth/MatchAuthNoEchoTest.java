// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * A malformed key table ({@code ME_AUTH_KEYS}) or credential ({@code ME_AUTH_CREDENTIAL}) fails the boot, and the
 * failure is printed. With the fields in the wrong order the secret sits where another field is expected; the
 * refusal must not carry any of it: not in the message, not in a cause, not in the printed stack trace. Fed
 * through the same entry points the engine, the backup and the market gateway use.
 */
public class MatchAuthNoEchoTest {

    /** Three known 64-hex secrets: digit-led, letter-led and all decimal digits (each parser path). */
    private static final String[] SECRETS = {
        "0123456789abcdef1032547698badcfe2143658709cbedaf3254769810dcfeab",
        "deadbeef0123456789abcdef0a1b2c3d4e5f60718293a4b5c6d7e8f901234567",
        "1234567890123456789012345678901234567890987654321098765432109876",
    };
    private static final int WINDOW = 12;

    private String savedKeys;
    private String savedCredential;

    @Before
    public void save() {
        savedKeys = System.getProperty(MatchAuth.POLICY.keysProperty());
        savedCredential = System.getProperty(MatchAuth.POLICY.credentialProperty());
    }

    @After
    public void restore() {
        restore(MatchAuth.POLICY.keysProperty(), savedKeys);
        restore(MatchAuth.POLICY.credentialProperty(), savedCredential);
    }

    private static void restore(final String property, final String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }

    /** Every order of the three fields but the right one, plus the secret split by a stray separator. */
    private static List<String> misordered(final String keyId, final String cls, final String secret) {
        final List<String> out = new ArrayList<>();
        out.add(keyId + ":" + secret + ":" + cls);
        out.add(cls + ":" + keyId + ":" + secret);
        out.add(cls + ":" + secret + ":" + keyId);
        out.add(secret + ":" + keyId + ":" + cls);
        out.add(secret + ":" + cls + ":" + keyId);
        out.add(keyId + ":" + cls + ":" + secret.substring(0, 20) + ":" + secret.substring(20));
        return out;
    }

    @Test
    public void aMisorderedKeyTableEntryNeverEchoesTheSecret() {
        for (final String secret : SECRETS) {
            for (final String head : misordered("5", "REPLICA", secret)) {
                for (final String table : new String[] {
                    head + "::users=*",
                    // a good entry first: the bad one is the second
                    "1:GATEWAY:" + "a1".repeat(32) + "::users=*;" + head + "::users=*",
                }) {
                    System.setProperty(MatchAuth.POLICY.keysProperty(), table);
                    assertRefusedWithoutSecret(table, secret, () -> MatchAuth.authenticatorFromEnvironment(() -> 1L));
                }
            }
        }
    }

    @Test
    public void aMisorderedBackupCredentialNeverEchoesTheSecret() {
        for (final String secret : SECRETS) {
            for (final String spec : misordered("7", "REPLICA", secret)) {
                System.setProperty(MatchAuth.POLICY.credentialProperty(), spec);
                // ClusterBackupApp's call
                assertRefusedWithoutSecret(spec, secret, () -> ClusterCredentials.requireFromEnvironment(
                        MatchAuth.POLICY, ClusterSessionClass.REPLICA));
            }
        }
    }

    @Test
    public void aMisorderedGatewayCredentialNeverEchoesTheSecret() {
        for (final String secret : SECRETS) {
            for (final String spec : misordered("1", "GATEWAY", secret)) {
                System.setProperty(MatchAuth.POLICY.credentialProperty(), spec);
                // a GATEWAY-class client's call
                assertRefusedWithoutSecret(spec, secret, () -> ClusterCredentials.requireFromEnvironment(
                        "match.auth.credential", "ME_AUTH_CREDENTIAL", "match", ClusterSessionClass.GATEWAY));
            }
        }
    }

    @Test
    public void theRightOrderStillLoads() {
        System.setProperty(MatchAuth.POLICY.keysProperty(), "5:REPLICA:" + SECRETS[0] + "::users=*");
        MatchAuth.authenticatorFromEnvironment(() -> 1L);
        System.setProperty(MatchAuth.POLICY.credentialProperty(), "7:REPLICA:" + SECRETS[0]);
        ClusterCredentials.requireFromEnvironment(MatchAuth.POLICY, ClusterSessionClass.REPLICA);
    }

    private static void assertRefusedWithoutSecret(final String input, final String secret, final Supplier<?> load) {
        final RuntimeException refused;
        try {
            load.get();
            fail("accepted a misordered value: field order " + shape(input, secret));
            return;
        } catch (final RuntimeException e) {
            refused = e;
        }
        final StringBuilder text = new StringBuilder();
        for (Throwable t = refused; t != null; t = t.getCause()) {
            text.append(t).append('\n').append(t.getMessage()).append('\n');
        }
        final StringWriter trace = new StringWriter();
        refused.printStackTrace(new PrintWriter(trace));
        text.append(trace);
        final String all = text.toString().toLowerCase(Locale.ROOT);
        for (int i = 0; i + WINDOW <= secret.length(); i++) {
            final String piece = secret.substring(i, i + WINDOW).toLowerCase(Locale.ROOT);
            // the failure message names the shape only, so a red run does not print the secret either
            assertTrue("the refusal for field order " + shape(input, secret) + " contains secret characters "
                    + i + ".." + (i + WINDOW), !all.contains(piece));
        }
    }

    /** The input with the secret's characters replaced, for a failure message. */
    private static String shape(final String input, final String secret) {
        return input.replace(secret, "<secret>").replace(secret.substring(0, 20), "<secret-head>")
                .replace(secret.substring(20), "<secret-tail>");
    }
}

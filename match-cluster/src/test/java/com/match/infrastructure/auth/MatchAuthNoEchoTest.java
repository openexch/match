// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;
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
 * through the same entry points the engine and the bundle capture use.
 */
public class MatchAuthNoEchoTest {

    /** Three known 64-hex secrets: digit-led, letter-led and all decimal digits (each parser path). */
    private static final String[] SECRETS = {
        "0123456789abcdef1032547698badcfe2143658709cbedaf3254769810dcfeab",
        "deadbeef0123456789abcdef0a1b2c3d4e5f60718293a4b5c6d7e8f901234567",
        "1234567890123456789012345678901234567890987654321098765432109876",
    };
    private static final int WINDOW = 12;

    /** The credential's environment: {@code ME_AUTH_CREDENTIAL} only (the kit refuses a set property). */
    private static java.util.function.Function<String, String> env(final String spec) {
        return java.util.Map.of(MatchAuth.POLICY.credentialEnv(), spec)::get;
    }

    /** The member's key table and authenticator from {@code ME_AUTH_KEYS} = {@code table}, as ClusterConfig loads them. */
    private static com.openexchange.cluster.auth.ClusterAuthenticator authenticatorOver(final String table) {
        return MatchAuth.authenticator(com.openexchange.cluster.auth.AuthKeyTable.fromEnvironment(MatchAuth.POLICY,
                java.util.Map.of(MatchAuth.POLICY.keysEnv(), table)::get), () -> 1L);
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
                    assertRefusedWithoutSecret(table, secret, () -> authenticatorOver(table));
                }
            }
        }
    }

    @Test
    public void aMisorderedReplicaCredentialNeverEchoesTheSecret() {
        for (final String secret : SECRETS) {
            for (final String spec : misordered("7", "REPLICA", secret)) {
                // the bundle capture's rule on an explicit environment
                assertRefusedWithoutSecret(spec, secret, () -> ClusterCredentials.requireFrom(env(spec),
                        MatchAuth.POLICY.credentialProperty(), MatchAuth.POLICY.credentialEnv(),
                        MatchAuth.POLICY.engine(), ClusterSessionClass.REPLICA));
                // the member's call (ClusterConfig.create)
                assertRefusedWithoutSecret(spec, secret, () -> MatchAuth.requirePeerCredential(env(spec),
                        com.openexchange.cluster.auth.AuthKeyTable.fromSpec("7:REPLICA:" + secret + "::users=*",
                                MatchAuth.POLICY)));
            }
        }
    }

    @Test
    public void aMisorderedGatewayCredentialNeverEchoesTheSecret() {
        for (final String secret : SECRETS) {
            for (final String spec : misordered("1", "GATEWAY", secret)) {
                // a GATEWAY-class client's rule on an explicit environment
                assertRefusedWithoutSecret(spec, secret, () -> ClusterCredentials.requireFrom(env(spec),
                        "match.auth.credential", "ME_AUTH_CREDENTIAL", "match", ClusterSessionClass.GATEWAY));
            }
        }
    }

    @Test
    public void theRightOrderStillLoads() {
        authenticatorOver("5:REPLICA:" + SECRETS[0] + "::users=*");
        ClusterCredentials.requireFrom(env("7:REPLICA:" + SECRETS[0]), MatchAuth.POLICY.credentialProperty(),
                MatchAuth.POLICY.credentialEnv(), MatchAuth.POLICY.engine(), ClusterSessionClass.REPLICA);
        MatchAuth.requirePeerCredential(env("5:REPLICA:" + SECRETS[0]),
                com.openexchange.cluster.auth.AuthKeyTable.fromSpec("5:REPLICA:" + SECRETS[0] + "::users=*",
                        MatchAuth.POLICY));
    }

    /**
     * A set -Dmatch.auth.keys is refused beside a valid ME_AUTH_KEYS, naming the property and never a value (here a
     * valid table, its own and the environment's secrets both absent from the refusal).
     */
    @Test
    public void aSetKeysPropertyIsRefusedWithoutItsValue() {
        for (final String secret : SECRETS) {
            System.setProperty("match.auth.keys", "5:REPLICA:" + secret + "::users=*");
            try {
                assertRefusedWithoutSecret("5:REPLICA:" + secret, secret,
                        () -> authenticatorOver("5:REPLICA:" + secret + "::users=*"));
            } finally {
                System.clearProperty("match.auth.keys");
            }
        }
    }

    /** A set -Dmatch.auth.credential is refused, naming the property and never its value (here a valid credential). */
    @Test
    public void aSetCredentialPropertyIsRefusedWithoutItsValue() {
        for (final String secret : SECRETS) {
            System.setProperty(MatchAuth.POLICY.credentialProperty(), "7:REPLICA:" + secret);
            try {
                // a valid environment value beside it changes nothing
                assertRefusedWithoutSecret("7:REPLICA:" + secret, secret, () -> MatchAuth.requirePeerCredential(
                        env("7:REPLICA:" + secret), com.openexchange.cluster.auth.AuthKeyTable.fromSpec("7:REPLICA:" + secret + "::users=*",
                                MatchAuth.POLICY)));
            } finally {
                System.clearProperty(MatchAuth.POLICY.credentialProperty());
            }
        }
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

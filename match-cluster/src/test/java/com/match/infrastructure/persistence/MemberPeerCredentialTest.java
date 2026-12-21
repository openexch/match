// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.auth.MatchAuth;
import com.openexchange.cluster.ClusterPorts;
import io.aeron.security.NullCredentialsSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * A member's archive credentials, as {@code ClusterConfig.create} wires them: its REPLICA credential
 * ({@code ME_AUTH_CREDENTIAL}, required, no default) is what its archive presents to a peer's archive; unset, of
 * another class or not in the member's own table, the boot is refused (exit 78) before any Aeron component exists,
 * and the message never carries the secret. The engine's own archive clients present the member archive's owner
 * credential, and both differ from the default (no credential).
 */
public class MemberPeerCredentialTest {

    private static final List<String> HOSTS = List.of("localhost", "localhost", "localhost");

    @Before
    public void keys() {
        ClusterPorts.resetStrideForTest();
    }

    @After
    public void tearDown() {
        ClusterPorts.resetStrideForTest();
    }

    private static ClusterConfig config(final java.util.function.Function<String, String> env) {
        return ClusterConfig.create(env, 0, HOSTS, HOSTS, 9000, new AppClusteredService());
    }

    private static void assertRefused(final String what, final String credential, final String startsWith) {
        final java.util.Map<String, String> env = new java.util.HashMap<>(java.util.Map.of("ME_AUTH_KEYS", TestAuth.KEYS));
        if (credential != null) {
            env.put("ME_AUTH_CREDENTIAL", credential);
        }
        try {
            config(env::get);
            fail(what + " was accepted");
        } catch (final ClusterConfig.SettingRefusedException e) {
            assertTrue(what + ": " + e.getMessage(), e.getMessage().startsWith(startsWith));
            for (final String secret : new String[] {TestAuth.SECRET_REPLICA, TestAuth.SECRET_GATEWAY, "ee".repeat(32)}) {
                assertFalse(what + " echoes a secret: " + e.getMessage(), e.getMessage().contains(secret));
            }
        }
    }

    @Test
    public void aMemberWithoutItsReplicaCredentialIsRefused() {
        assertRefused("no credential", null, "ME_AUTH_CREDENTIAL is not set");
        assertRefused("a blank credential", "  ", "ME_AUTH_CREDENTIAL is not set");
        assertRefused("a GATEWAY credential", "1:GATEWAY:" + TestAuth.SECRET_GATEWAY,
                "ME_AUTH_CREDENTIAL claims class GATEWAY (keyId 1)");
        assertRefused("a REPLICA credential with another secret", "7:REPLICA:" + "ee".repeat(32),
                "ME_AUTH_CREDENTIAL (keyId 7) does not authenticate");
        assertRefused("a REPLICA key the table does not hold", "9:REPLICA:" + TestAuth.SECRET_REPLICA,
                "ME_AUTH_CREDENTIAL (keyId 9) does not authenticate");
        assertRefused("a malformed credential", "7:REPLICA:" + TestAuth.SECRET_REPLICA.substring(2),
                "ME_AUTH_CREDENTIAL is malformed");
    }

    /** The value is the environment lookup's, and only that variable is asked for. */
    @Test
    public void theEnvironmentValueIsUsed() {
        final List<String> asked = new java.util.ArrayList<>();
        final ClusterConfig cfg = config(name -> {
            asked.add(name);
            return TestAuth.MEMBER_ENV.get(name);
        });
        assertTrue(asked.toString(), asked.equals(List.of("ME_AUTH_KEYS", "ME_AUTH_CREDENTIAL")));
        assertTrue(Arrays.equals(TestAuth.credentialsOf(com.openexchange.cluster.auth.ClusterSessionClass.REPLICA)
                .archiveSupplier().encodedCredentials(), cfg.archiveContext().archiveClientContext().credentialsSupplier().encodedCredentials()));
    }

    /**
     * A set {@code -Dmatch.auth.credential} refuses the boot, whatever its value and even beside a valid environment
     * value: a property puts the secret in the process arguments. The refusal names the property, never the value.
     */
    @Test
    public void aSetCredentialPropertyIsRefusedEvenWithAValidEnvironment() {
        for (final String value : new String[] {TestAuth.MEMBER_CREDENTIAL, "", "x"}) {
            System.setProperty(MatchAuth.POLICY.credentialProperty(), value);
            try {
                config(TestAuth.memberEnv());
                fail("accepted a set property '" + value + "'");
            } catch (final ClusterConfig.SettingRefusedException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith("-Dmatch.auth.credential is set; the client"
                        + " credential is read only from the environment variable ME_AUTH_CREDENTIAL"));
                assertFalse(e.getMessage(), e.getMessage().contains(TestAuth.SECRET_REPLICA));
            } finally {
                System.clearProperty(MatchAuth.POLICY.credentialProperty());
            }
        }
    }

    /**
     * The key table is read from {@code ME_AUTH_KEYS} only: a set {@code -Dmatch.auth.keys} refuses the boot, whatever
     * its value and even beside a valid environment, and the refusal names the property, never a value.
     */
    @Test
    public void aSetKeysPropertyIsRefusedEvenWithAValidEnvironment() {
        for (final String value : new String[] {TestAuth.KEYS, "", "x"}) {
            System.setProperty("match.auth.keys", value);
            try {
                config(TestAuth.memberEnv());
                fail("accepted a set -Dmatch.auth.keys '" + value + "'");
            } catch (final ClusterConfig.SettingRefusedException e) {
                assertTrue(e.getMessage(), e.getMessage().equals("-Dmatch.auth.keys is set; the match key table is"
                        + " read only from the environment variable ME_AUTH_KEYS (a system property shows the secrets"
                        + " in the process list): remove the property"));
                assertFalse(e.getMessage(), e.getMessage().contains(TestAuth.SECRET_REPLICA));
                assertFalse(e.getMessage(), e.getMessage().contains(TestAuth.SECRET_GATEWAY));
            } finally {
                System.clearProperty("match.auth.keys");
            }
        }
    }

    @Test
    public void theMembersArchiveClientsPresentTheirCredentials() {
        final ClusterConfig cfg = config(TestAuth.memberEnv());
        final byte[] owner = cfg.aeronArchiveContext().credentialsSupplier().encodedCredentials();
        final byte[] peer = cfg.archiveContext().archiveClientContext().credentialsSupplier().encodedCredentials();
        assertTrue("the engine's own clients present the owner credential", owner.length > 0);
        assertTrue("the consensus module presents it too", Arrays.equals(owner,
                cfg.consensusModuleContext().archiveContext().credentialsSupplier().encodedCredentials()));
        assertTrue("the replication client presents the member's REPLICA credential",
                Arrays.equals(peer, TestAuth.credentialsOf(
                        com.openexchange.cluster.auth.ClusterSessionClass.REPLICA).archiveSupplier().encodedCredentials()));
        assertFalse(Arrays.equals(owner, peer));
        assertFalse(cfg.aeronArchiveContext().credentialsSupplier() instanceof NullCredentialsSupplier);
        assertNotNull("the member archive carries its authority", cfg.archiveContext().authenticatorSupplier());
        assertTrue(cfg.archiveContext().authenticatorSupplier().get() == cfg.archiveAuthority().authenticator());
        assertTrue(cfg.archiveContext().authorisationServiceSupplier().get()
                == cfg.archiveAuthority().authorisationService());
    }
}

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
        TestAuth.install();
        ClusterPorts.resetStrideForTest();
    }

    @After
    public void tearDown() {
        TestAuth.clear();
        ClusterPorts.resetStrideForTest();
    }

    private static void assertRefused(final String what, final String credential) {
        if (credential == null) {
            System.clearProperty(MatchAuth.POLICY.credentialProperty());
        } else {
            System.setProperty(MatchAuth.POLICY.credentialProperty(), credential);
        }
        try {
            ClusterConfig.create(0, HOSTS, HOSTS, 9000, new AppClusteredService());
            fail(what + " was accepted");
        } catch (final ClusterConfig.SettingRefusedException e) {
            assertTrue(what + ": " + e.getMessage(), e.getMessage().contains("ME_AUTH_CREDENTIAL"));
            for (final String secret : new String[] {TestAuth.SECRET_REPLICA, TestAuth.SECRET_GATEWAY, "ee".repeat(32)}) {
                assertFalse(what + " echoes a secret: " + e.getMessage(), e.getMessage().contains(secret));
            }
        }
    }

    @Test
    public void aMemberWithoutItsReplicaCredentialIsRefused() {
        assertRefused("no credential", null);
        assertRefused("a GATEWAY credential", "1:GATEWAY:" + TestAuth.SECRET_GATEWAY);
        assertRefused("a REPLICA credential with another secret", "7:REPLICA:" + "ee".repeat(32));
        assertRefused("a REPLICA key the table does not hold", "9:REPLICA:" + TestAuth.SECRET_REPLICA);
    }

    @Test
    public void theMembersArchiveClientsPresentTheirCredentials() {
        final ClusterConfig cfg = ClusterConfig.create(0, HOSTS, HOSTS, 9000, new AppClusteredService());
        final byte[] owner = cfg.aeronArchiveContext().credentialsSupplier().encodedCredentials();
        final byte[] peer = cfg.archiveContext().archiveClientContext().credentialsSupplier().encodedCredentials();
        assertTrue("the engine's own clients present the owner credential", owner.length > 0);
        assertTrue("the consensus module presents it too", Arrays.equals(owner,
                cfg.consensusModuleContext().archiveContext().credentialsSupplier().encodedCredentials()));
        assertTrue("the replication client presents the member's REPLICA credential",
                Arrays.equals(peer, TestAuth.credentialsOf(
                        com.openexchange.cluster.auth.ClusterSessionClass.REPLICA).encode()));
        assertFalse(Arrays.equals(owner, peer));
        assertFalse(cfg.aeronArchiveContext().credentialsSupplier() instanceof NullCredentialsSupplier);
        assertNotNull("the member archive carries its authority", cfg.archiveContext().authenticatorSupplier());
        assertTrue(cfg.archiveContext().authenticatorSupplier().get() == cfg.archiveAuthority().authenticator());
        assertTrue(cfg.archiveContext().authorisationServiceSupplier().get()
                == cfg.archiveAuthority().authorisationService());
    }
}

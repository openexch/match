// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.gateway.edge;

import org.junit.Test;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * MARKET_EDGE_URL is printed at boot, so it may not carry a credential: user info before an {@code @} in the
 * authority, or a query parameter named like a token, key, secret or password, is refused with a fixed text that
 * holds no byte of the URL. The token has its own setting.
 */
public class EdgeUrlCredentialTest {

    @Test
    public void aUrlWithACredentialIsRefusedWithoutEchoingIt() {
        String[][] cases = {
            {"wss://pub:Zq8xV3mW7kJ2@relay.example/publish", "Zq8xV3mW7kJ2"},
            {"wss://relay.example/publish?token=Hy5bN1cQ9z", "Hy5bN1cQ9z"},
            {"wss://relay.example/publish?market=1&api_key=Wv2gT6pR4x", "Wv2gT6pR4x"},
            {"wss://relay.example/publish?Secret=Jm7dK3sF8q", "Jm7dK3sF8q"},
            {"wss://relay.example/publish?PASSWORD=Xb9hL2nC5v", "Xb9hL2nC5v"},
            {"wss://relay.example/publish?%74oken=Qf6yG1tZ8wE", "Qf6yG1tZ8wE"},
            {"wss://relay.example/publish?a=1;x-access-token=Rk3jB7mX0p#frag", "Rk3jB7mX0p"},
        };
        for (String[] c : cases) {
            IllegalArgumentException e = assertThrows(c[0].replace(c[1], "<secret>"),
                    IllegalArgumentException.class, () -> EdgePublisher.refuseCredentialInUrl(c[0]));
            assertTrue(e.getMessage(), e.getMessage().contains("MARKET_EDGE_URL")
                    && e.getMessage().contains("MARKET_EDGE_TOKEN_FILE"));
            for (int i = 0; i + 4 <= c[1].length(); i++) {
                assertTrue("refusal holds characters " + i + ".." + (i + 4) + " of the secret",
                        !e.getMessage().contains(c[1].substring(i, i + 4)));
            }
        }
    }

    @Test
    public void aUrlWithoutACredentialIsAccepted() {
        for (String url : new String[] {
            "wss://relay.example/publish",
            "wss://relay.example:8443/publish?market=1&lane=snapshot",
            "wss://[::1]:8443/publish",
            "wss://relay.example/feeds/@latest",
        }) {
            EdgePublisher.refuseCredentialInUrl(url);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.gateway.persistence;

import org.junit.Test;

import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The no-fallback contract: persistence is mandatory — an absent password refuses
 * startup instead of quietly running in-memory (a chart wipe scheduled for the
 * next restart). There is deliberately no off switch to test.
 */
public class MarketDataDbConfigTest {

    private static UnaryOperator<String> env(Map<String, String> values) {
        return values::get;
    }

    @Test
    public void configuredPasswordEnablesPersistence() {
        MarketDataDbConfig cfg = MarketDataDbConfig.fromEnv(env(Map.of(
                "MARKET_PG_PASSWORD", "hunter2")));
        assertEquals("hunter2", cfg.password());
        assertEquals("jdbc:postgresql://localhost:5432/marketdata", cfg.url());
        assertEquals("market", cfg.user());
    }

    @Test
    public void toStringNeverPrintsThePassword() {
        MarketDataDbConfig cfg = MarketDataDbConfig.fromEnv(env(Map.of(
                "MARKET_PG_PASSWORD", "hunter2-not-printed")));
        assertTrue(cfg.toString(), !cfg.toString().contains("hunter2"));
        assertTrue(cfg.toString(), cfg.toString().contains("<redacted>"));
    }

    /** Each URL carries the password "{@code <pw>}"; the refusal must hold no 4-character piece of it. */
    @Test
    public void aUrlWithACredentialIsRefusedWithoutEchoingIt() {
        String[][] cases = {
            {"postgresql://u:Pw4UserInfo9@h/db", "Pw4UserInfo9"},
            {"jdbc:postgresql://h/db?user=u&password=Pw4Query77", "Pw4Query77"},
            {"jdbc:postgresql://h/db?password=se#cretHash5", "se#cretHash5"},
            {"jdbc:postgresql:db?sslfactoryarg=http://x&password=s1Factory88", "s1Factory88"},
            {"jdbc:postgresql://h/db?user=u&PASSWORD=UpperCase66", "UpperCase66"},
        };
        for (String[] c : cases) {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> MarketDataDbConfig.fromEnv(env(Map.of("MARKET_PG_URL", c[0], "MARKET_PG_PASSWORD", "x"))));
            assertTrue(e.getMessage(), e.getMessage().contains("MARKET_PG_URL")
                    && e.getMessage().contains("MARKET_PG_PASSWORD_FILE"));
            assertNoPiece(e.getMessage(), c[1]);
            // the record itself refuses too (tests and other callers build it directly)
            IllegalStateException direct = assertThrows(IllegalStateException.class,
                    () -> new MarketDataDbConfig(c[0], "u", "x"));
            assertNoPiece(direct.getMessage(), c[1]);
        }
    }

    @Test
    public void aUrlWithoutACredentialIsAcceptedAndKeptAsConfigured() {
        for (String url : new String[] {
            "jdbc:postgresql://localhost:5432/marketdata?user=market",
            "jdbc:postgresql://h1:5432,h2:5433/marketdata?targetServerType=primary",
            "jdbc:postgresql://[::1]:5432/marketdata",
        }) {
            MarketDataDbConfig cfg = MarketDataDbConfig.fromEnv(env(Map.of(
                    "MARKET_PG_URL", url, "MARKET_PG_PASSWORD", "x")));
            assertEquals(url, cfg.url());
        }
    }

    private static void assertNoPiece(String message, String secret) {
        for (int i = 0; i + 4 <= secret.length(); i++) {
            assertTrue("refusal holds characters " + i + ".." + (i + 4) + " of the password",
                    !message.contains(secret.substring(i, i + 4)));
        }
    }

    @Test
    public void thereIsNoOffSwitch() {
        // MARKET_PG_ENABLED used to declare persistence off; the mode is gone — the
        // flag is ignored and the password requirement stands.
        assertThrows(IllegalStateException.class,
                () -> MarketDataDbConfig.fromEnv(env(Map.of("MARKET_PG_ENABLED", "false"))));
    }

    @Test
    public void missingPasswordRefusesStartupLoudly() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> MarketDataDbConfig.fromEnv(env(Map.of())));
        assertTrue("the refusal must say how to fix it: " + e.getMessage(),
                e.getMessage().contains("MARKET_PG_PASSWORD"));
        assertTrue("and that there is deliberately no in-memory mode: " + e.getMessage(),
                e.getMessage().contains("does not run without its database"));
    }

    @Test
    public void emptyPasswordIsMissingNotConfigured() {
        assertThrows(IllegalStateException.class,
                () -> MarketDataDbConfig.fromEnv(env(Map.of("MARKET_PG_PASSWORD", ""))));
    }

    @Test
    public void unreadablePasswordFileIsAConfigurationErrorNotAnAbsence() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> MarketDataDbConfig.fromEnv(env(Map.of(
                        "MARKET_PG_PASSWORD_FILE", "/nonexistent/market-pg-password"))));
        assertTrue(e.getMessage().contains("MARKET_PG_PASSWORD_FILE"));
    }
}

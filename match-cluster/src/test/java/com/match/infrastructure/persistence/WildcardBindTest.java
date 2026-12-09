// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import org.junit.Test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** An archive control listen address: a named host passes; a wildcard, blank or unset (where required) is refused. */
public class WildcardBindTest {

    @Test
    public void wildcardsAreRefusedAndNamedAddressesPass() {
        for (final String w : new String[] {"0.0.0.0", " 0.0.0.0 ", "0", "::", "[::]", "0:0:0:0:0:0:0:0", "*", "", "  "}) {
            final String r = ClusterConfig.wildcardBindRefusal("SETTLEMENT_JOURNAL_ARCHIVE_BIND", w, true);
            assertNotNull("'" + w + "' must be refused", r);
            assertTrue(r, r.startsWith("SETTLEMENT_JOURNAL_ARCHIVE_BIND='" + w.trim() + "' is a wildcard"));
        }
        for (final String ok : new String[] {"localhost", "127.0.0.1", "10.0.0.2", "::1", "[::1]",
                "match-0.example.internal"}) {
            assertNull(ok, ClusterConfig.wildcardBindRefusal("X", ok, false));
        }
        assertNull("unset journal bind: localhost", ClusterConfig.wildcardBindRefusal("X", null, true));
        assertNotNull("unset member address", ClusterConfig.wildcardBindRefusal("X", null, false));
    }
}

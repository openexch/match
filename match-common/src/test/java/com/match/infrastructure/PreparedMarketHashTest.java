// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** The values another repository pins too. */
public class PreparedMarketHashTest {

    private static String hash(final long configVersion) {
        return Long.toUnsignedString(PreparedMarketHash.of(1311768467463790321L, configVersion, 2, "ETH-USD",
                100_000_000_000L, 1_000_000_000_000L, 10_000_000L));
    }

    /**
     * {@code prepared-market-v1|genesisId=1311768467463790321|configVersion=1|2,ETH-USD,100000000000,1000000000000,10000000},
     * the row of {@code java-prepare-market.bin}.
     */
    @Test
    public void theRowOfTheFixture() {
        assertEquals("8823853257290283644", hash(1));
    }

    /** Above the largest signed long: the text is unsigned. */
    @Test
    public void theTextIsUnsigned() {
        assertEquals("13619339414309543136", hash(4));
    }
}

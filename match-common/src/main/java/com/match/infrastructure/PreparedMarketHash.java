// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Which row a member has prepared, as the sender of PrepareMarket computes it too: the first 8 bytes of SHA-256, big
 * endian, over the ASCII text
 * {@code prepared-market-v1|genesisId=<G>|configVersion=<V>|<marketId>,<symbol>,<minPrice>,<maxPrice>,<tickSize>},
 * where V is the version the command names. Shown as unsigned decimal; compare it as text.
 */
public final class PreparedMarketHash {

    private PreparedMarketHash() {
    }

    public static long of(final long genesisId, final long configVersion, final int marketId, final String symbol,
                          final long minPrice, final long maxPrice, final long tickSize) {
        final String text = "prepared-market-v1|genesisId=" + genesisId + "|configVersion=" + configVersion + "|"
                + marketId + "," + symbol + "," + minPrice + "," + maxPrice + "," + tickSize;
        try {
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.US_ASCII))).getLong();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every JVM has SHA-256
        }
    }
}

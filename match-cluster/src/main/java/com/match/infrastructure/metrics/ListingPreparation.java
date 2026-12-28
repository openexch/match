// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.metrics;

import java.util.List;

/**
 * What this node has prepared for the next listing, as one immutable value for a scrape.
 *
 * @param marketId the prepared market; 0 none or still being built, {@link #FAILED} when the last build failed
 * @param hash     {@link com.match.infrastructure.PreparedMarketHash} of the prepared row; 0 unless a market is prepared
 * @param attempts builds started since this node started
 * @param parts    the memory it holds, and what it dropped lately
 */
public record ListingPreparation(long marketId, long hash, long attempts, List<Parts> parts) {

    public static final long FAILED = -1L;
    public static final ListingPreparation NONE = new ListingPreparation(0, 0, 0, List.of());

    /**
     * Memory built for a market that is not listed. Times are milliseconds of JVM uptime.
     *
     * @param droppedAtMs when the last reference went, {@link #HELD} before that
     */
    public record Parts(long bytes, long builtAtMs, long droppedAtMs) {
        public static final long HELD = Long.MAX_VALUE;

        public Parts dropped(final long atMs) {
            return new Parts(bytes, builtAtMs, atMs);
        }
    }
}

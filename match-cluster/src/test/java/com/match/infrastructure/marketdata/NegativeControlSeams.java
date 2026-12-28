// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import java.util.Arrays;

/**
 * Test scope (the match test convention): the ME negative-control switches. A rule is
 * switched off for a run with {@code -Dmatch.test.disable=RULE[,RULE...]}; the tests then flip the
 * package-private seam field it names, which main code never writes. Rules: {@code FULL_BOOK_AFTER_VERSION_ZERO}, {@code BOOK_CLUSTER_TIME}, {@code WALL_CLOCK_MICROS},
 * {@code SNAPSHOT_AFTER_MISSED_FRAME}.
 */
public final class NegativeControlSeams {

    public static final String PROPERTY = "match.test.disable";

    private NegativeControlSeams() {
    }

    /** True when {@code rule} is switched off for this run. */
    public static boolean off(final String rule) {
        final String v = System.getProperty(PROPERTY, "");
        return Arrays.stream(v.split(",")).map(String::trim).anyMatch(rule::equals);
    }

    /** Apply the publisher seam of this run to {@code p}. */
    public static void apply(final MarketPublisher p) {
        p.fullBookAfterVersionZero = !off("FULL_BOOK_AFTER_VERSION_ZERO");
        p.bookClusterTime = !off("BOOK_CLUSTER_TIME");
        p.snapshotAfterMissedFrame = !off("SNAPSHOT_AFTER_MISSED_FRAME");
        p.wallClockMicros = !off("WALL_CLOCK_MICROS");
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.orderbook.MatchingEngine;
import com.match.application.publisher.MarketDataAudience;

/** Test scope: a market publisher without its thread, for tests of other packages. */
public final class MarketPublisherAccess {

    private MarketPublisherAccess() {
    }

    /** One tick of the publisher of market 1 over {@code book}. */
    public static Runnable flushOf(final MatchingEngine book, final MarketDataAudience audience,
                                   final boolean snapshotAfterMissedFrame) {
        final MarketPublisher publisher = new MarketPublisher(1, book,
                com.match.application.engine.Engine.deferredUntilConfig().versions(), audience);
        publisher.snapshotAfterMissedFrame = snapshotAfterMissedFrame;
        return () -> PublisherRig.flush(publisher);
    }

    /** One round of {@code publisher}, with this thread as the service thread too. */
    public static void flush(final MarketPublisher publisher) {
        PublisherRig.flush(publisher);
    }
}

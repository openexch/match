// SPDX-License-Identifier: Apache-2.0
package com.match.application.publisher;

import java.util.concurrent.atomic.AtomicLong;

/** The market data streams in numbers. Written by the publisher thread, read by the metrics endpoint. */
public final class MarketDataCounters {

    /** Frames and bytes the streams took. */
    public final AtomicLong framesSent = new AtomicLong();
    public final AtomicLong bytesSent = new AtomicLong();
    /** Frames a reader's stream did not take: that reader gets a full snapshot of the market next. */
    public final AtomicLong failedOffers = new AtomicLong();
    /** Full snapshots sent because an earlier frame did not reach the reader. */
    public final AtomicLong forcedSnapshots = new AtomicLong();
    /** Flushes that threw. Every reader of the market gets a full snapshot after one. */
    public final AtomicLong flushErrors = new AtomicLong();
    /** Times the publisher's thread failed outside one market and went on after a pause. */
    public final AtomicLong publisherRestarts = new AtomicLong();
}

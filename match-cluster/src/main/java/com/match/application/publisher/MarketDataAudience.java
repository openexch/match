// SPDX-License-Identifier: Apache-2.0
package com.match.application.publisher;

import org.agrona.DirectBuffer;

/**
 * Who the market data is sent to, and as which leader. The publisher reads {@link #lead()} first and
 * {@link #readers()} after it, and offers to the readers itself. Any thread; nothing here waits.
 */
public interface MarketDataAudience {

    /**
     * The leadership this member holds: the term and the epoch of every frame it sends, published together as one
     * object. A new object means a new leadership or a newly bound epoch, never a mere repeat.
     *
     * @param meEpoch the recorded genesisId, 0 before a config is recorded: nothing is sent then
     */
    record Lead(long leadershipTermId, long meEpoch) { }

    /** One entitled session's own stream. The object lives as long as the stream, so its identity names it. */
    interface Reader {

        /** Whether somebody receives the stream now. */
        boolean isConnected();

        /** One attempt to send a frame; it never waits. True when the stream took it. */
        boolean offer(DirectBuffer buffer, int offset, int length);
    }

    /** Null on a member that does not lead. */
    Lead lead();

    /** The open streams. The array is never changed in place; the same array means the same readers. */
    Reader[] readers();

    /** What the publisher counts. */
    MarketDataCounters counters();
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.Publication;
import org.agrona.collections.Long2LongHashMap;

/**
 * The offers each cluster session skipped because it went dark ({@code NOT_CONNECTED}, {@code CLOSED},
 * {@code MAX_POSITION_EXCEEDED}, or any other disposition that is not backpressure), so that the log names a dark
 * session at a bounded rate. Service thread only.
 */
final class EgressSessionMetrics {

    /** Log at the first skip for a session and every N thereafter. */
    static final long SKIP_LOG_INTERVAL = 1000L;

    // Absent session -> 0 (missingValue), so the first skip reads tally 1.
    private final Long2LongHashMap skipTallyBySession = new Long2LongHashMap(0L);

    /** Record a skip; returns the session's tally for {@link #shouldLog}. */
    long recordSkip(final long sessionId) {
        final long tally = skipTallyBySession.get(sessionId) + 1;
        skipTallyBySession.put(sessionId, tally);
        return tally;
    }

    /** Drop a closed session. */
    void removeSession(final long sessionId) {
        skipTallyBySession.remove(sessionId);
    }

    /** True if this per-session tally should emit a (rate-limited) log line. */
    static boolean shouldLog(final long tally) {
        return tally == 1 || tally % SKIP_LOG_INTERVAL == 0;
    }

    /** Human-readable disposition for logs. */
    static String dispositionName(final long result) {
        if (result == Publication.NOT_CONNECTED) {
            return "NOT_CONNECTED";
        }
        if (result == Publication.CLOSED) {
            return "CLOSED";
        }
        if (result == Publication.MAX_POSITION_EXCEEDED) {
            return "MAX_POSITION_EXCEEDED";
        }
        if (result == Publication.BACK_PRESSURED) {
            return "BACK_PRESSURED";
        }
        if (result == Publication.ADMIN_ACTION) {
            return "ADMIN_ACTION";
        }
        return "OTHER(" + result + ")";
    }
}

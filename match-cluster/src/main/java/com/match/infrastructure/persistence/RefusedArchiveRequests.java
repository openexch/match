// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.archive.client.ArchiveEvent;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The warnings an archive of this member raises when it refuses a request: one the authorisation service refuses, one
 * naming another connection's session, one naming no session. The archive hands them to the member's error handler,
 * once per request, and the text is the same for every request a client repeats. They say what a client asked, not
 * that this member is broken: they are counted and logged at most once in {@link #LOG_INTERVAL_NS}, and take no part
 * in the count of consecutive identical errors that ends the member.
 *
 * <p>Aeron gives these warnings no type or code of their own: an {@link ArchiveEvent} is also how an archive reports a
 * recording it could not start or extend, and those are faults. What tells them apart is who raises them. The archive
 * reports every refused request, and nothing else, through {@code ArchiveConductor.logWarning}, which calls the error
 * handler before it returns, so that method is on the calling stack here. The text is never read. Should an Aeron
 * upgrade rename the method, the warnings count as errors again and {@code RefusedArchiveRequestsProcessTest} fails.</p>
 */
final class RefusedArchiveRequests {

    static final long LOG_INTERVAL_NS = TimeUnit.SECONDS.toNanos(10);

    private static final String REPORTER_CLASS = "io.aeron.archive.ArchiveConductor";
    private static final String REPORTER_METHOD = "logWarning";
    /** The frames between the member's handler and the reporter: this class, the handler, Aeron's two wrappers. */
    private static final int MAX_FRAMES = 12;

    private final AtomicLong count = new AtomicLong();
    private final Consumer<String> log;
    private long loggedAtNs;
    private long loggedCount;

    RefusedArchiveRequests(final Consumer<String> log) {
        this.log = log;
    }

    /** Whether {@code t}, just handed to the error handler on this thread, reports a refused request; counts it if so. */
    boolean onError(final Throwable t) {
        if (!(t instanceof ArchiveEvent) || !raisedByReporter()) {
            return false;
        }
        record(t, System.nanoTime());
        return true;
    }

    /** Requests refused so far, by every archive of this member. */
    long count() {
        return count.get();
    }

    private static boolean raisedByReporter() {
        return StackWalker.getInstance().walk(frames -> frames.limit(MAX_FRAMES).anyMatch(
                f -> REPORTER_METHOD.equals(f.getMethodName()) && REPORTER_CLASS.equals(f.getClassName())));
    }

    /** Synchronized: each archive of the member has its own conductor thread. */
    synchronized void record(final Throwable t, final long nowNs) {
        final long total = count.incrementAndGet();
        if (loggedCount == 0 || nowNs - loggedAtNs >= LOG_INTERVAL_NS) {
            log.accept("an archive refused " + (total - loggedCount) + " request(s) since the last such line, "
                    + total + " in all; the latest: " + t.getMessage());
            loggedAtNs = nowNs;
            loggedCount = total;
        }
    }
}

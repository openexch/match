// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Finds an error that keeps coming back while its text changes and other errors come in between, as from a replay that
 * fails at the same position again and again: every text has new ids, and each failure is reported twice.
 *
 * <p>Errors are counted by kind: the type and message of the error and of its cause without the digits, and the place
 * that raised it. A kind loops when it came at least {@link #MIN_ERRORS} times within {@link #WINDOW_NS} and in every
 * part of that window; a burst is no loop. The loop lasts until fewer than half as many are left in the window.</p>
 *
 * <p>A client may be able to cause an error of the member's own again and again. So a loop ends the member only when the
 * member was not ready at any time in the window ({@link #memberReady}); the loop of a ready member is reported only.</p>
 *
 * <p>At most {@link #MAX_KINDS} kinds are remembered, the one not seen for the longest time makes room, and a place
 * whose message varies in more than its digits gets {@link #MAX_TEXTS_PER_PLACE} kinds and one for its further
 * messages. No thread runs and nothing is allocated while no error comes.</p>
 */
final class RepeatedErrorLoop {

    static final long WINDOW_NS = TimeUnit.SECONDS.toNanos(30);
    static final int MIN_ERRORS = 200;
    static final int MAX_KINDS = 64;
    static final int MAX_TEXTS_PER_PLACE = 8;

    private static final int PARTS = 10;
    private static final long PART_NS = WINDOW_NS / PARTS;
    private static final int MAX_TEXT_CHARS = 1_000;

    /** What one error changed: a loop began, or the member has to end because of it. */
    record Finding(boolean endsMember, String kind, long count) {

        String line() {
            final long seconds = TimeUnit.NANOSECONDS.toSeconds(WINDOW_NS);
            return endsMember
                    ? "FAIL-FAST: " + count + " Aeron errors of one kind within " + seconds + " s, and this member was not"
                            + " ready in that time (hot-loop), the text without its numbers: " + kind
                    : "CRITICAL: an Aeron error keeps coming back, " + count + " times within " + seconds + " s; the member"
                            + " ends if it is not ready for " + seconds + " s meanwhile; the text without its numbers: "
                            + kind;
        }
    }

    private record Key(String place, String text) { }

    private static final class Kind {
        private final long[] counts = new long[PARTS];
        /** The part of time the newest count belongs to. */
        private long part;
        private final String type;
        private final String text;
        private boolean loops;

        private Kind(final String type, final String text, final long part) {
            this.type = type;
            this.text = text;
            this.part = part;
        }

        private void moveTo(final long now) {
            for (long p = Math.max(part + 1, now - PARTS + 1); p <= now; p++) {
                counts[(int) (p % PARTS)] = 0;
            }
            part = Math.max(part, now);
        }

        private long count() {
            long sum = 0;
            for (final long c : counts) {
                sum += c;
            }
            return sum;
        }

        private boolean inEveryPart() {
            for (final long c : counts) {
                if (c == 0) {
                    return false;
                }
            }
            return true;
        }
    }

    private final LongSupplier nanoClock;
    private final long startNs;
    private volatile long readyNs;
    /** Least recently seen first. */
    private final Map<Key, Kind> kinds = new LinkedHashMap<>(16, 0.75f, true);
    private boolean ended;

    RepeatedErrorLoop() {
        this(System::nanoTime);
    }

    RepeatedErrorLoop(final LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.startNs = nanoClock.getAsLong();
        this.readyNs = startNs;
    }

    /** The member is ready now. The service thread says so every few milliseconds while it is. */
    void memberReady() {
        readyNs = nanoClock.getAsLong();
    }

    /** Count {@code t}; null when it changed nothing. Any thread may call it. */
    synchronized Finding onError(final Throwable t) {
        final long nowNs = nanoClock.getAsLong();
        final Kind kind = kindOf(t, part(nowNs));
        kind.moveTo(part(nowNs));
        kind.counts[(int) (kind.part % PARTS)]++;
        final long count = kind.count();
        final boolean began = !kind.loops && count >= MIN_ERRORS && kind.inEveryPart();
        if (began) {
            kind.loops = true;
        } else if (count < MIN_ERRORS / 2) {
            kind.loops = false;
        }
        if (kind.loops && !ended && nowNs - readyNs >= WINDOW_NS) {
            ended = true;
            return new Finding(true, kind.text, count);
        }
        return began ? new Finding(false, kind.text, count) : null;
    }

    /** Whether an error loops now. */
    boolean active() {
        return worst() != null;
    }

    /** The loop for the detail line of /health, without the message, which can quote a client; null when there is none. */
    synchronized String healthText() {
        final Kind kind = worst();
        return kind == null ? null : "aeron-error-loop: " + kind.type + " " + kind.count() + " in "
                + TimeUnit.NANOSECONDS.toSeconds(WINDOW_NS) + " s";
    }

    synchronized int kinds() {
        return kinds.size();
    }

    private synchronized Kind worst() {
        final long now = part(nanoClock.getAsLong());
        Kind worst = null;
        for (final Kind kind : kinds.values()) {
            if (kind.loops) {
                kind.moveTo(now);
                kind.loops = kind.count() >= MIN_ERRORS / 2;
                if (kind.loops && (worst == null || kind.count() > worst.count())) {
                    worst = kind;
                }
            }
        }
        return worst;
    }

    private long part(final long nowNs) {
        return (nowNs - startNs) / PART_NS;
    }

    private Kind kindOf(final Throwable t, final long part) {
        final StackTraceElement[] trace = t.getStackTrace();
        final String place = trace.length == 0 ? "" : trace[0].toString();
        final String text = text(t);
        Key key = new Key(place, text);
        Kind kind = kinds.get(key);
        if (kind != null) {
            return kind;
        }
        int texts = 0;
        for (final Key known : kinds.keySet()) {
            if (known.place.equals(place) && known.text != null) {
                texts++;
            }
        }
        if (texts >= MAX_TEXTS_PER_PLACE) {
            key = new Key(place, null);
            kind = kinds.get(key);
            if (kind != null) {
                return kind;
            }
        }
        if (kinds.size() >= MAX_KINDS) {
            final Iterator<Kind> oldest = kinds.values().iterator();
            oldest.next();
            oldest.remove();
        }
        kind = new Kind(t.getClass().getName(), text, part);
        kinds.put(key, kind);
        return kind;
    }

    /** Type and message of {@code t} and of its cause on one line, a # for each number. */
    private static String text(final Throwable t) {
        final StringBuilder out = new StringBuilder();
        append(out, t);
        if (t.getCause() != null) {
            append(out.append("; caused by "), t.getCause());
        }
        return out.toString();
    }

    private static void append(final StringBuilder out, final Throwable t) {
        final String s = String.valueOf(t);
        final int end = Math.min(s.length(), MAX_TEXT_CHARS);
        boolean number = false;
        for (int i = 0; i < end; i++) {
            final char c = s.charAt(i);
            final boolean digit = c >= '0' && c <= '9';
            if (!digit) {
                out.append(c >= ' ' && c <= '~' ? c : '?');
            } else if (!number) {
                out.append('#');
            }
            number = digit;
        }
    }
}

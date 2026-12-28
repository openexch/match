// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

/**
 * How many log lines one kind of event may write that a client can cause as often as it likes: {@link #LINES} in
 * {@link #WINDOW_MS}. The rest are counted, and the next line that is written names their number. A
 * member's own events never come near it; a client that opens and closes sessions in a loop is cut off.
 *
 * <p>The thread that applies the log gives the log time and not the wall clock, so a replay is bounded too. One thread. It decides about lines only, nothing
 * replicated reads it. A line that is left out costs no allocation: ask {@link #take} before the text is built.</p>
 */
public final class LineBudget {

    public static final int LINES = 20;
    public static final long WINDOW_MS = 10_000;

    private long windowStart;
    private int written;
    private long leftOut;

    /** Whether a line may be written at {@code now}; the window is in the same unit. A refused line is counted. */
    public boolean take(final long now, final long window) {
        if (written == 0 || now - windowStart >= window) {
            windowStart = now;
            written = 0;
        }
        if (written == LINES) {
            leftOut++;
            return false;
        }
        written++;
        return true;
    }

    /** The end of a line that is written: names the lines left out since the last one, or is empty. */
    public String leftOut() {
        if (leftOut == 0) {
            return "";
        }
        final String text = " [" + leftOut + " such lines left out before this one]";
        leftOut = 0;
        return text;
    }
}

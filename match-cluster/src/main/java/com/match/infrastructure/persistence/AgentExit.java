// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.EngineLifecycle;
import com.openexchange.cluster.LogTimestamps;
import org.agrona.concurrent.AgentRunner;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * Ends the member when one of its agents (archive, consensus module, service container, media driver, journal writer)
 * cannot go on. Aeron ends an agent's thread on any {@link Error} and leaves the process and its other agents running,
 * so without this a member without an archive or a consensus module could stay up and answer ready.
 *
 * <p>An {@link Error} halts the process at once with {@link #EXIT_ERROR}: nothing is closed, because a close waits for
 * the agent that is gone. It may be an {@link OutOfMemoryError}, so the exit takes nothing from the heap: the line is
 * written from a buffer made at the start. A thread made at the start halts the process after {@link #BOUND_NS} if the
 * reporting thread is held up. An agent whose thread ended for any other reason, without having been closed, is a fatal
 * fault of the lifecycle (exit 1).</p>
 */
final class AgentExit implements ThreadFactory {

    /** Exit status after an {@link Error}; the units restart it. */
    static final int EXIT_ERROR = 4;
    /** How long the line and the stack trace may take before the process halts without them. */
    private static final long BOUND_NS = TimeUnit.SECONDS.toNanos(1);
    /** The start of the line in the systemd journal: the priority of a FATAL line. The journal has the time. */
    private static final String JOURNAL_START = "<2>";
    private static final char[] CIVIL_TIME = "0000-00-00T00:00:00.000Z ".toCharArray();

    private final String node;
    private final EngineLifecycle lifecycle;
    private final AtomicBoolean ending = new AtomicBoolean();
    private final FileOutputStream err = new FileOutputStream(FileDescriptor.err);
    /** Looked up at the start: at the exit there may be no heap for it. */
    private final boolean journal = LogTimestamps.errIsJournal();
    private final byte[] line = new byte[1_024];
    private int length;
    private final Thread backstop = new Thread(this::haltWhenHeldUp, "agent-exit");

    AgentExit(final String node, final EngineLifecycle lifecycle) {
        this.node = node;
        this.lifecycle = lifecycle;
        backstop.setDaemon(true);
        backstop.start();
        rehearse();
    }

    /**
     * Takes every step of the exit but the halt: the JVM links a call at its first use, and that needs heap. The halt
     * itself is ready since the lifecycle registered its shutdown hook.
     */
    private void rehearse() {
        ending.compareAndSet(true, false);
        LockSupport.unpark(backstop);
        compose(new OutOfMemoryError("rehearsal"));
        try {
            err.write(line, 0, 0);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A thread for one agent of the member, watched to its end. Call it on the thread that closes the agent later: the
     * main thread for what it launches, the archive's conductor for its recorder and replayer.
     */
    @Override
    public Thread newThread(final Runnable agent) {
        final Thread owner = Thread.currentThread();
        return new Thread(() -> {
            try {
                agent.run();
            } catch (final Error error) {
                end(error); // it did not reach the error handler: reporting it failed too
            } finally {
                final boolean closed = agent instanceof AgentRunner runner && closed(runner, owner);
                if (!closed && !lifecycle.stopRequested()) {
                    lifecycle.fatal(EngineLifecycle.EXIT_FATAL,
                            "agent " + Thread.currentThread().getName() + " ended while the member runs");
                }
            }
        });
    }

    /**
     * Whether {@code owner} closed the runner of this thread, which is at its end. {@link AgentRunner#close} first
     * stops the agent and then takes the thread from the runner, so an agent can be here between the two; but it
     * returns only when this thread is gone. So the owner is in {@code close} now, or it did not close this runner.
     * When it is there, the runner loses its thread next, unless the owner is closing another one and leaves it.
     */
    private static boolean closed(final AgentRunner runner, final Thread owner) {
        while (runner.thread() == Thread.currentThread()) {
            if (!closing(owner)) {
                return runner.thread() != Thread.currentThread();
            }
            Thread.onSpinWait();
        }
        return true;
    }

    private static boolean closing(final Thread owner) {
        for (final StackTraceElement frame : owner.getStackTrace()) {
            if ("close".equals(frame.getMethodName()) && AgentRunner.class.getName().equals(frame.getClassName())) {
                return true;
            }
        }
        return false;
    }

    /** Halts the process; does not return. Call it on the thread the error was thrown on, whose name is the agent's. */
    void end(final Error error) {
        if (!ending.compareAndSet(false, true)) {
            while (true) {
                LockSupport.park(this); // another agent's error is halting the process
            }
        }
        try {
            LockSupport.unpark(backstop);
            compose(error);
            err.write(line, 0, length);
            error.printStackTrace(); // needs heap: when there is none, the line above is all
        } catch (final Throwable noHeap) {
            // the exit matters, not its text
        } finally {
            Runtime.getRuntime().halt(EXIT_ERROR);
        }
    }

    private void haltWhenHeldUp() {
        while (!ending.get()) {
            LockSupport.park(this);
        }
        final long deadline = System.nanoTime() + BOUND_NS;
        for (long left = BOUND_NS; left > 0; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(this, left);
        }
        Runtime.getRuntime().halt(EXIT_ERROR);
    }

    /** The line, from what exists already. Allocates nothing. */
    private void compose(final Error error) {
        length = 0;
        if (journal) {
            append(JOURNAL_START);
        } else {
            time(System.currentTimeMillis());
        }
        append(node);
        append(" FATAL (exit 4): agent ");
        append(Thread.currentThread().getName());
        append(" ended by ");
        append(error.getClass().getName());
        append(": ");
        append(error.getMessage());
        append(" - halting now, no component close");
        line[length++] = '\n';
    }

    private void append(final String text) {
        if (text == null) {
            return;
        }
        // one line, bounded, with room for the newline
        for (int i = 0; i < text.length() && i < 400 && length < line.length - 1; i++) {
            final char c = text.charAt(i);
            line[length++] = (byte) (c < ' ' || c > '~' ? '?' : c);
        }
    }

    /** The time a line starts with outside the systemd journal: ISO-8601, UTC, milliseconds. */
    private void time(final long epochMs) {
        for (final char c : CIVIL_TIME) {
            line[length++] = (byte) c;
        }
        final long days = Math.floorDiv(epochMs, 86_400_000L);
        final int ms = (int) Math.floorMod(epochMs, 86_400_000L);
        final long z = days + 719_468;
        final long era = Math.floorDiv(z, 146_097);
        final int dayOfEra = (int) (z - era * 146_097);
        final int yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365;
        final int dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
        final int mp = (5 * dayOfYear + 2) / 153;
        final int month = mp < 10 ? mp + 3 : mp - 9;
        digits(3, (int) (yearOfEra + era * 400) + (month <= 2 ? 1 : 0));
        digits(6, month);
        digits(9, dayOfYear - (153 * mp + 2) / 5 + 1);
        digits(12, ms / 3_600_000);
        digits(15, ms / 60_000 % 60);
        digits(18, ms / 1_000 % 60);
        digits(22, ms % 1_000);
    }

    /** {@code value} with its last digit at {@code end}, over the zeros already there. */
    private void digits(final int end, final int value) {
        for (int i = end, v = value; v > 0; i--, v /= 10) {
            line[i] = (byte) ('0' + v % 10);
        }
    }
}

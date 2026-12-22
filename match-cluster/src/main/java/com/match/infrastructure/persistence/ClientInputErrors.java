// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.ErrorCode;
import io.aeron.exceptions.AeronEvent;
import io.aeron.exceptions.AeronException;
import io.aeron.exceptions.RegistrationException;
import io.aeron.exceptions.StorageSpaceException;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The errors Aeron hands to the member's error handler because of what a client sent, not because something of this
 * member is broken. A client can repeat them with the same text at will, so each kind is counted on its own and logged
 * at most once in {@link #LOG_INTERVAL_NS}, and none takes part in the count of consecutive identical errors that ends
 * the member.
 *
 * <p>Aeron gives them no type or code of their own, so they are told apart by where they are raised; the text is never
 * read. Whatever does not match a place named here stays an error of the member. In particular an exception raised
 * further in than the reading of the frame (a session's work, the recorder, the log) is one, and so is any
 * {@link Error}. An Aeron upgrade that renames such a place makes its reports count as errors again, and
 * {@code ClientInputErrorsProcessTest} fails.</p>
 */
final class ClientInputErrors {

    /** What the client did. */
    enum Kind {
        /**
         * A request an archive refused (not authorised, on another connection's session, or on no session), or a
         * control session it ended: login rejected, too late, or gone. A fault that ends a session is reported itself.
         */
        REFUSED_REQUEST("refused archive request"),
        /** A frame that cannot be read, or a connect request with a response channel or a name that cannot be used. */
        MALFORMED_FRAME("malformed client frame"),
        /**
         * A channel this member's own media driver refused one of its clients. The driver answers the client with the
         * same refusal, and a component of this member whose channel it was reports that as its own error. Also a
         * stream of this member that its receiver refused, which the same driver reports.
         */
        REFUSED_CHANNEL("refused channel");

        private final String label;

        Kind(final String label) {
            this.label = label;
        }
    }

    static final long LOG_INTERVAL_NS = TimeUnit.SECONDS.toNanos(10);

    private static final String ARCHIVE_CONDUCTOR = "io.aeron.archive.ArchiveConductor";
    private static final String ARCHIVE_ADAPTER = "io.aeron.archive.ControlSessionAdapter";
    private static final String CONSENSUS_MODULE = "io.aeron.cluster.ConsensusModuleAgent";

    /** The methods that read one frame of a subscription a remote client can send to. */
    private static final Set<String> FRAME_READERS = Set.of(
            ARCHIVE_ADAPTER + ".onFragment",
            "io.aeron.cluster.IngressAdapter.onMessage",
            "io.aeron.cluster.ConsensusAdapter.onFragment",
            // of the embedded driver: the frame that opens a stream names its packet and term lengths
            "io.aeron.driver.DriverConductor$CreatePublicationImageCommand.execute");

    /** What a frame reader calls to read the frame's fields, before it acts on them. */
    private static final Set<String> FIELD_READERS = Set.of(
            "io.aeron.driver.Configuration.validateMtuLength",
            "io.aeron.driver.Configuration.validateInitialWindowLength",
            ARCHIVE_ADAPTER + ".setupSessionAndChannelForReplay",
            ARCHIVE_CONDUCTOR + ".newControlSession",
            ARCHIVE_CONDUCTOR + ".strippedChannelBuilder",
            CONSENSUS_MODULE + ".refineResponseChannel",
            CONSENSUS_MODULE + ".onSessionConnect",
            CONSENSUS_MODULE + ".onBackupQuery",
            CONSENSUS_MODULE + ".onHeartbeatRequest",
            CONSENSUS_MODULE + ".onStandbySnapshot",
            // a counter is labelled with the name the client gave itself, which can be too long for one
            "io.aeron.archive.ControlSessionCounter.allocate",
            "io.aeron.cluster.SessionManager.onSessionConnect",
            "io.aeron.cluster.ClusterSession.asyncConnect",
            "io.aeron.cluster.ClusterSession.addSessionCounter",
            "io.aeron.Image.reject",
            "io.aeron.Subscription.rejectImage");

    /**
     * Where a session takes the publication on the response channel its client named. The driver refuses a bad channel
     * with almost any code (the C driver answers most with a generic error), so the place decides, not the code.
     */
    private static final Set<String> RESPONSE_CHANNEL_USERS = Set.of(
            "io.aeron.archive.ControlSession.init",
            "io.aeron.cluster.ClusterSession.isResponsePublicationConnected");

    /**
     * Where an archive cuts the connection of a client whose session it ended. It names the reason, which can quote the
     * client, and the driver refuses a reason that is too long or a connection that is gone. The archive then reports
     * this refusal and not the end of the session.
     */
    private static final Set<String> CONNECTION_CUTTERS = Set.of(ARCHIVE_ADAPTER + ".removeControlSession");

    private static final Set<String> COUNTER_USERS = Set.of("io.aeron.Aeron.getCounter");

    private static final int MAX_CLIENT_CHARS = 300;
    private static final int MAX_OWN_CHARS = 4_000;
    private static final int MAX_CAUSES = 8;

    /** The frames between this class and the reporter: the handler and Aeron's wrappers. */
    private static final int MAX_HANDLER_FRAMES = 12;

    private final AtomicLong[] counts = {new AtomicLong(), new AtomicLong(), new AtomicLong()};
    private final long[] loggedAtNs = new long[Kind.values().length];
    private final long[] loggedCount = new long[Kind.values().length];
    private final Consumer<String> log;

    ClientInputErrors(final Consumer<String> log) {
        this.log = log;
    }

    /** Whether {@code t}, just handed to the error handler on this thread, is a client's doing; counts it if so. */
    boolean onError(final Throwable t) {
        final Kind kind = kindOf(t);
        if (kind == null) {
            return false;
        }
        record(kind, t, System.nanoTime());
        return true;
    }

    long count(final Kind kind) {
        return counts[kind.ordinal()].get();
    }

    private static Kind kindOf(final Throwable t) {
        if (!(t instanceof Exception) || StorageSpaceException.isStorageSpaceError(t)) {
            return null;
        }
        if (t instanceof RegistrationException refused) {
            // no space, or no counter for the session, is not about the channel
            if (refused.errorCode() == ErrorCode.STORAGE_SPACE || raisedIn(t, COUNTER_USERS)) {
                return null;
            }
            return raisedIn(t, RESPONSE_CHANNEL_USERS) ? Kind.MALFORMED_FRAME
                    : raisedIn(t, CONNECTION_CUTTERS) ? Kind.REFUSED_REQUEST : null;
        }
        // the bare type is the Aeron client's own: closed, or no room for a command to the driver
        if (t.getClass() != AeronException.class && raisedIn(t, FRAME_READERS)) {
            return Kind.MALFORMED_FRAME;
        }
        // an event carries no stack trace, and the driver throws any type; the reporter is still on this thread's stack
        final Kind reported = reportedBy();
        return t instanceof AeronEvent || reported == Kind.REFUSED_CHANNEL ? reported : null;
    }

    private static Kind reportedBy() {
        return StackWalker.getInstance().walk(frames -> frames.limit(MAX_HANDLER_FRAMES)
                .map(f -> switch (f.getClassName() + '.' + f.getMethodName()) {
                    // the archive reports every refused request, and nothing else, through this method
                    case ARCHIVE_CONDUCTOR + ".logWarning" -> Kind.REFUSED_REQUEST;
                    // a control session it ended, one report each
                    case "io.aeron.archive.ControlSession.close" -> Kind.REFUSED_REQUEST;
                    // an ingress frame of another schema, with no extension that would take it
                    case CONSENSUS_MODULE + ".onExtensionMessage" -> Kind.MALFORMED_FRAME;
                    case "io.aeron.driver.ClientCommandAdapter.onError",
                         "io.aeron.driver.DriverConductor.onPublicationError" -> Kind.REFUSED_CHANNEL;
                    default -> null;
                }).filter(k -> k != null).findFirst().orElse(null));
    }

    /** Whether {@code t} was thrown in one of {@code places}, or in what they call only to read a client's input. */
    private static boolean raisedIn(final Throwable t, final Set<String> places) {
        for (final StackTraceElement frame : t.getStackTrace()) {
            final String type = frame.getClassName();
            final String method = type + '.' + frame.getMethodName();
            if (places.contains(method)) {
                return true;
            }
            if (!FIELD_READERS.contains(method) && !readsInput(type)) {
                return false;
            }
        }
        return false;
    }

    /** The decoders, the channel parser, the buffers and the JDK below them; the Aeron client's own calls. */
    private static boolean readsInput(final String type) {
        return type.startsWith("java.") || type.startsWith("jdk.") || type.startsWith("org.agrona.")
                || type.startsWith("io.aeron.archive.codecs.") || type.startsWith("io.aeron.cluster.codecs.")
                || type.startsWith("io.aeron.ChannelUri") // and its builder
                || type.equals("io.aeron.logbuffer.LogBufferDescriptor") // the builder's check of a term length
                || type.equals("io.aeron.Aeron") || type.equals("io.aeron.ClientConductor")
                || type.equals("io.aeron.DriverEventsAdapter"); // the driver's answer to the client
    }

    /** Synchronized: each archive of the member and its consensus module have their own thread. */
    synchronized void record(final Kind kind, final Throwable t, final long nowNs) {
        final int k = kind.ordinal();
        final long total = counts[k].incrementAndGet();
        if (loggedCount[k] == 0 || nowNs - loggedAtNs[k] >= LOG_INTERVAL_NS) {
            log.accept(kind.label + ": " + (total - loggedCount[k]) + " since the last such line, " + total
                    + " in all; the latest: " + oneLine(String.valueOf(t), MAX_CLIENT_CHARS));
            loggedAtNs[k] = nowNs;
            loggedCount[k] = total;
        }
    }

    /** The text can hold what the client sent, of any length and any characters. */
    private static String oneLine(final String text, final int maxChars) {
        return text.substring(0, Math.min(text.length(), maxChars)).replaceAll("[^ -~]", "?");
    }

    /** What {@code t} says, on one line: the message of an error of the member's own can quote a client too. */
    static String line(final Throwable t) {
        return oneLine(String.valueOf(t), MAX_OWN_CHARS);
    }

    /** {@code t} with its causes and stack traces, where no message can start a line of its own. */
    static String trace(final Throwable t) {
        final StringBuilder out = new StringBuilder();
        trace(out, "", t, 0);
        return out.toString();
    }

    private static void trace(final StringBuilder out, final String caption, final Throwable t, final int depth) {
        out.append(caption).append(line(t)).append('\n');
        if (depth == MAX_CAUSES) {
            return;
        }
        for (final StackTraceElement frame : t.getStackTrace()) {
            out.append("\tat ").append(frame).append('\n');
        }
        for (final Throwable suppressed : t.getSuppressed()) {
            trace(out, "Suppressed: ", suppressed, depth + 1);
        }
        if (t.getCause() != null) {
            trace(out, "Caused by: ", t.getCause(), depth + 1);
        }
    }
}

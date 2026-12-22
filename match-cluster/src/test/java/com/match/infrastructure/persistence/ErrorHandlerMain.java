// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig.DriverMode;
import com.openexchange.cluster.EngineLifecycle;
import io.aeron.ErrorCode;
import io.aeron.archive.client.ArchiveEvent;
import io.aeron.archive.client.ArchiveException;
import io.aeron.cluster.client.ClusterException;
import io.aeron.exceptions.RegistrationException;
import org.agrona.ErrorHandler;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The forked JVM of {@link ClientInputErrorsProcessTest}: the member's own error handler and lifecycle, handed
 * {@code args[1]} errors with the same text, as a component that repeats one failure does. {@code args[0]} names the
 * failure, see {@link #error}. Exits 0 when the handler left it running.
 */
public final class ErrorHandlerMain {

    private ErrorHandlerMain() {
    }

    public static void main(final String[] args) {
        final EngineLifecycle lifecycle = EngineLifecycle.installMember("Match Engine node", System.out::println,
                System.out::println);
        final ErrorHandler handler = AeronCluster.errorHandler(lifecycle, DriverMode.EMBEDDED);
        for (int i = 0; i < Integer.parseInt(args[1]); i++) {
            handler.onError(error(args[0]));
        }
        // the lifecycle ends the process from a thread of its own
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(10));
        System.out.println("still running after " + args[1]);
        Runtime.getRuntime().halt(0);
    }

    private static Throwable error(final String kind) {
        return switch (kind) {
            // the archive client's exception
            case "exception" -> new ArchiveException("replayPosition=64 does not point to a valid frame");
            // an archive's report of a recording it could not start: the type a refused request is reported with too
            case "event" -> new ArchiveEvent("max concurrent recordings reached at 1");
            // a fault in the work a well-formed request started
            case "work" -> raisedIn(new ArchiveException("could not write the catalog"),
                    "io.aeron.archive.Catalog.addNewRecording", "io.aeron.archive.ArchiveConductor.startRecording",
                    "io.aeron.archive.ControlSession.onStartRecording",
                    "io.aeron.archive.ControlSessionAdapter.onFragment");
            // the driver out of space for a response channel
            case "storage" -> raisedIn(new RegistrationException(1, ErrorCode.STORAGE_SPACE.value(),
                            ErrorCode.STORAGE_SPACE, "no space"),
                    "io.aeron.ClientConductor.resourceOrThrow", "io.aeron.Aeron.getPublication",
                    "io.aeron.cluster.ClusterSession.isResponsePublicationConnected");
            // a channel of the member's own that the driver refuses
            case "channel" -> raisedIn(new RegistrationException(1, ErrorCode.INVALID_CHANNEL.value(),
                            ErrorCode.INVALID_CHANNEL, "no such interface"),
                    "io.aeron.ClientConductor.awaitResponse", "io.aeron.Aeron.addPublication",
                    "io.aeron.cluster.ConsensusModuleAgent.joinAsLeader");
            // the cluster log holds a frame that is not one
            case "log" -> raisedIn(new ClusterException("expected schemaId=111, actual=0"),
                    "io.aeron.cluster.service.BoundedLogAdapter.onMessage");
            // an agent that throws an Error is gone, whatever the frame was
            case "memory" -> raisedIn(new OutOfMemoryError("Java heap space"),
                    "io.aeron.cluster.IngressAdapter.onMessage");
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private static Throwable raisedIn(final Throwable t, final String... methods) {
        t.setStackTrace(Arrays.stream(methods).map(m -> new StackTraceElement(m.substring(0, m.lastIndexOf('.')),
                m.substring(m.lastIndexOf('.') + 1), null, -1)).toArray(StackTraceElement[]::new));
        return t;
    }
}

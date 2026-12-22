// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig.DriverMode;
import com.openexchange.cluster.EngineLifecycle;
import io.aeron.archive.client.ArchiveEvent;
import io.aeron.archive.client.ArchiveException;
import org.agrona.ErrorHandler;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The forked JVM of {@link RefusedArchiveRequestsProcessTest}: the member's own error handler and lifecycle, handed
 * {@code args[1]} errors with the same text, as a component that repeats one failure does. {@code args[0]} is
 * {@code exception} (the archive client's exception) or {@code event} (an archive's report of a recording it could
 * not start: the type a refused request is reported with too). Exits 0 when the handler left it running.
 */
public final class ErrorHandlerMain {

    private ErrorHandlerMain() {
    }

    public static void main(final String[] args) {
        final EngineLifecycle lifecycle = EngineLifecycle.installMember("Match Engine node", System.out::println,
                System.out::println);
        final ErrorHandler handler = AeronCluster.errorHandler(lifecycle, DriverMode.EMBEDDED);
        for (int i = 0; i < Integer.parseInt(args[1]); i++) {
            handler.onError("event".equals(args[0]) ? new ArchiveEvent("max concurrent recordings reached at 1")
                    : new ArchiveException("replayPosition=64 does not point to a valid frame"));
        }
        // the lifecycle ends the process from a thread of its own
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(10));
        System.out.println("still running after " + args[1]);
        Runtime.getRuntime().halt(0);
    }
}

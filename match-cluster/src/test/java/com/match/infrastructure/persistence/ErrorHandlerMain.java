// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig.DriverMode;
import com.openexchange.cluster.AgentExit;
import com.openexchange.cluster.EngineLifecycle;
import io.aeron.ErrorCode;
import io.aeron.archive.client.ArchiveEvent;
import io.aeron.archive.client.ArchiveException;
import io.aeron.cluster.client.ClusterException;
import io.aeron.exceptions.AeronException;
import io.aeron.exceptions.RegistrationException;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.SleepingMillisIdleStrategy;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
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

    public static void main(final String[] args) throws InterruptedException {
        final EngineLifecycle lifecycle = EngineLifecycle.installMember("Match Engine node", System.out::println,
                System.out::println);
        final AgentExit agentExit = new AgentExit("Match Engine node", lifecycle);
        final ErrorHandler handler = AeronCluster.errorHandler(lifecycle, DriverMode.EMBEDDED, agentExit);
        for (int i = 0; i < Integer.parseInt(args[1]); i++) {
            switch (args[0]) {
                case "no-heap" -> handler.onError(heapGone());
                // an agent whose thread is interrupted: Agrona ends it and reports nothing
                case "agent-ends" -> agent(agentExit, handler, () -> {
                    throw new InterruptedException();
                });
                // an agent whose Error cannot be reported
                case "agent-report-fails" -> agent(agentExit, t -> {
                    throw new OutOfMemoryError("no report");
                }, () -> {
                    throw new OutOfMemoryError("Java heap space");
                });
                // an agent the member closes itself
                case "agent-closed" -> agent(agentExit, handler, () -> 0).close();
                // the same at the moment the agent is busiest, so that it ends while the close is still under way
                case "agent-closed-at-once" -> {
                    final AgentRunner runner = new AgentRunner(new BusySpinIdleStrategy(), handler, null,
                            named("test-agent", () -> 0, () -> { }));
                    AgentRunner.startOnThread(runner, agentExit);
                    while (runner.thread() == null) {
                        Thread.onSpinWait();
                    }
                    runner.close();
                }
                // an agent that ends by itself while the thread that started it is closing another one
                case "agent-ends-in-a-close" -> {
                    final CountDownLatch closing = new CountDownLatch(1);
                    final AgentRunner other = new AgentRunner(new SleepingMillisIdleStrategy(1), handler, null,
                            named("other-agent", () -> 0, () -> {
                                closing.countDown();
                                LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1));
                            }));
                    AgentRunner.startOnThread(other, agentExit);
                    agent(agentExit, handler, () -> {
                        closing.await();
                        throw new InterruptedException();
                    });
                    other.close();
                }
                // a replay that fails again and again as the recorded one did, on a clock of its own
                case "replay-loop" -> {
                    final long[] nowNs = {0};
                    final ErrorHandler looping = AeronCluster.errorHandler(lifecycle, DriverMode.EMBEDDED, agentExit,
                            new RepeatedErrorLoop(() -> nowNs[0]));
                    for (int failure = 0; failure < RepeatedErrorLoopTest.RECORDED_FAILURES; failure++) {
                        looping.onError(RepeatedErrorLoopTest.archiveSays(failure));
                        looping.onError(RepeatedErrorLoopTest.consensusModuleSays(failure));
                        nowNs[0] += RepeatedErrorLoopTest.RECORDED_STEP_NS;
                    }
                }
                default -> handler.onError(error(args[0]));
            }
        }
        // the lifecycle ends the process from a thread of its own
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(10));
        System.out.println("still running after " + args[1]);
        Runtime.getRuntime().halt(0);
    }

    private static Throwable lowSpace;

    /**
     * The driver's own warning, from the driver's own code. It is made once: the free space of this disk moves, that of
     * a directory only the member uses is the same each time a stream was closed and opened again.
     */
    private static Throwable lowSpace() {
        if (lowSpace != null) {
            return lowSpace;
        }
        final Throwable[] said = new Throwable[1];
        final java.io.File dir = new java.io.File(org.agrona.IoUtil.tmpDirName(),
                "low-space-" + ProcessHandle.current().pid());
        new io.aeron.driver.buffer.FileStoreLogFactory(dir.getPath(), 4096, true, Long.MAX_VALUE, t -> said[0] = t,
                new org.agrona.concurrent.status.AtomicCounter(
                        new org.agrona.concurrent.UnsafeBuffer(new byte[1024]), 0))
                .newPublication(1, 64 * 1024, true).free();
        org.agrona.IoUtil.delete(dir, true);
        lowSpace = java.util.Objects.requireNonNull(said[0], "no warning");
        return lowSpace;
    }

    /** Every byte of the heap is taken when the error reaches the handler, and stays taken. */
    private static OutOfMemoryError heapGone() {
        for (int size = 1 << 18; ; size /= 2) {
            try {
                while (true) {
                    final Object[] more = new Object[size];
                    more[0] = kept;
                    kept = more;
                }
            } catch (final OutOfMemoryError e) {
                if (size == 1) {
                    return e;
                }
            }
        }
    }

    private static volatile Object[] kept;

    private static AgentRunner agent(final AgentExit agentExit, final ErrorHandler handler, final Work work)
            throws InterruptedException {
        final AgentRunner runner = new AgentRunner(new SleepingMillisIdleStrategy(1), handler, null,
                named("test-agent", work, () -> { }));
        AgentRunner.startOnThread(runner, agentExit);
        Thread.sleep(200);
        return runner;
    }

    private static Agent named(final String name, final Work work, final Runnable onClose) {
        return new Agent() {
            @Override
            public int doWork() throws Exception {
                return work.run();
            }

            @Override
            public void onClose() {
                onClose.run();
            }

            @Override
            public String roleName() {
                return name;
            }
        };
    }

    private interface Work {
        int run() throws Exception;
    }

    private static Throwable error(final String kind) {
        return switch (kind) {
            // the embedded driver opened a log and says that space is running low
            case "low-space" -> lowSpace();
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
            // no counter left for the session of a client
            case "counter" -> raisedIn(new RegistrationException(1, ErrorCode.GENERIC_ERROR.value(),
                            ErrorCode.GENERIC_ERROR, "unable to allocate counter"),
                    "io.aeron.ClientConductor.resourceOrThrow", "io.aeron.ClientConductor.getCounter",
                    "io.aeron.Aeron.getCounter", "io.aeron.archive.ControlSession.init");
            // the driver refuses the reason an archive gives for cutting a client's connection
            case "cut" -> raisedIn(new RegistrationException(1, 11, io.aeron.ErrorCode.GENERIC_ERROR, "reason too long"),
                    "io.aeron.ClientConductor.onError", "io.aeron.DriverEventsAdapter.onMessage",
                    "org.agrona.concurrent.broadcast.CopyBroadcastReceiver.receive",
                    "io.aeron.DriverEventsAdapter.receive", "io.aeron.ClientConductor.rejectImage",
                    "io.aeron.Subscription.rejectImage", "io.aeron.Image.reject",
                    "io.aeron.archive.ControlSessionAdapter.removeControlSession");
            // the member's Aeron client is gone while a connect request is read
            case "client-closed" -> raisedIn(new AeronException("Aeron client is closed"),
                    "io.aeron.ClientConductor.asyncAddCounter", "io.aeron.Aeron.asyncAddCounter",
                    "io.aeron.cluster.ClusterSession.addSessionCounter",
                    "io.aeron.cluster.ClusterSession.asyncConnect",
                    "io.aeron.cluster.SessionManager.onSessionConnect",
                    "io.aeron.cluster.ConsensusModuleAgent.onSessionConnect",
                    "io.aeron.cluster.IngressAdapter.onMessage");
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

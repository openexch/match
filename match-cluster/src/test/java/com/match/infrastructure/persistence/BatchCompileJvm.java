// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.junit.runner.JUnitCore;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Runs a zero-allocation test in a child JVM with {@code -Xbatch}, otherwise with this JVM's own arguments.
 *
 * <p>The first time a method is requested for the optimizing compiler, HotSpot creates the string constants of its
 * class on the requesting thread. With background compilation that moment depends on the machine's load, so a few
 * hundred bytes of it can fall into a measured window. With {@code -Xbatch} it depends on the call counts only, and a
 * test's warm-up brings every method of the path past its count. The code that waits for a full journal ring is not
 * on that path, and how often it runs depends on the thread that drains the ring: {@link #awaitRoom} keeps it out.
 */
final class BatchCompileJvm {

    private static final long TIMEOUT_MINUTES = 5;

    private BatchCompileJvm() {
    }

    /** True in a JVM that compiles in the foreground, which is the child. */
    static boolean active() {
        return "false".equals(ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                .getVMOption("BackgroundCompilation").getValue());
    }

    /** Between two frames, in the warm-up and in the window: the engine finds room in the ring and never waits for it. */
    static void awaitRoom(final OneToOneRingBuffer ring) {
        while (ring.size() > ring.capacity() / 2) {
            Thread.yield();
        }
    }

    /** Runs every test of {@code testClass} in the child; fails with the child's output when one fails. */
    static void run(final Class<?> testClass) throws Exception {
        final List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        cmd.addAll(List.of("-Xbatch", "-cp", System.getProperty("java.class.path"),
                JUnitCore.class.getName(), testClass.getName()));
        final Path log = Files.createTempFile(testClass.getSimpleName(), ".log");
        try {
            final Process child = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            final boolean ended;
            try {
                ended = child.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES);
            } finally {
                child.destroyForcibly().waitFor();
            }
            final String output = Files.readString(log);
            System.out.println(output);
            assertTrue(testClass.getSimpleName() + " did not end within " + TIMEOUT_MINUTES + " minutes", ended);
            assertEquals(testClass.getSimpleName() + " failed in the -Xbatch JVM:\n" + output, 0, child.exitValue());
            assertTrue("the child ran one test:\n" + output, output.contains("OK (1 test)"));
        } finally {
            Files.deleteIfExists(log);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import java.nio.file.Files;
import java.nio.file.Path;

/** The jar's own entry point, plus a thread that interrupts one agent of the member once a test names it in a file. */
public final class InterruptedAgentMain {

    static final String AGENT_FILE = "TEST_INTERRUPTED_AGENT_FILE";

    private InterruptedAgentMain() {
    }

    public static void main(final String[] args) throws Exception {
        final Path file = Path.of(System.getenv(AGENT_FILE));
        final Thread interrupter = new Thread(() -> {
            try {
                while (!Files.exists(file) || Files.readString(file).isEmpty()) {
                    Thread.sleep(50);
                }
                final String agent = Files.readString(file);
                Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith(agent))
                        .forEach(Thread::interrupt);
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });
        interrupter.setDaemon(true);
        interrupter.start();
        com.match.Main.main(args);
    }
}

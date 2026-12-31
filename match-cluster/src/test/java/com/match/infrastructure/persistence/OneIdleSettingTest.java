// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.infrastructure.TransportConfig;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * {@code TRANSPORT_IDLE_MODE} is one setting for the whole member: the archive waits as the consensus module and the
 * service do, and no agent carries an idle strategy of its own.
 */
public class OneIdleSettingTest {

    private static final String PROP = "transport.idle.mode";

    @Rule
    public final TemporaryFolder dir = new TemporaryFolder();

    @Before
    public void onlyTheProperty() {
        Assume.assumeTrue(System.getenv("TRANSPORT_IDLE_MODE") == null);
    }

    @After
    public void clear() {
        System.clearProperty(PROP);
    }

    private ClusterConfig member(final String mode) {
        System.setProperty(PROP, mode);
        final ClusterConfig cfg = ClusterConfig.create(com.match.infrastructure.persistence.TestAuth.memberEnv(), 0, 0, List.of("localhost"),
                List.of("localhost"), 27_100, new File(dir.getRoot(), "state"), new AppClusteredService());
        cfg.idleStrategySupplier(TransportConfig.idleStrategySupplier(), TransportConfig.archiveIdleStrategySupplier());
        return cfg;
    }

    @Test
    public void theArchiveWaitsAsTheOtherAgentsDo() {
        for (final String mode : List.of("busy_spin", "sleep", "backoff")) {
            final ClusterConfig cfg = member(mode);
            final Class<?> wanted = TransportConfig.idleStrategySupplier().get().getClass();
            assertSame(mode, wanted, cfg.consensusModuleContext().idleStrategy().getClass());
            assertSame(mode, wanted, cfg.archiveContext().idleStrategy().getClass());
            assertSame(mode, wanted, cfg.archiveContext().recorderIdleStrategy().getClass());
            assertSame(mode, wanted, cfg.archiveContext().replayerIdleStrategy().getClass());
        }
        assertTrue(member("busy_spin").archiveContext().idleStrategy() instanceof BusySpinIdleStrategy);
    }

    /** Backoff leaves the archive with the limits Aeron gives it when nothing is set. */
    @Test
    public void withBackoffTheArchiveKeepsAeronsLimits() throws Exception {
        final IdleStrategy ours = member("backoff").archiveContext().idleStrategy();
        final IdleStrategy aerons = io.aeron.archive.Archive.Configuration.idleStrategySupplier(null).get();
        for (final String limit : List.of("maxSpins", "maxYields", "minParkPeriodNs", "maxParkPeriodNs")) {
            assertEquals(limit, limit(aerons, limit), limit(ours, limit));
        }
    }

    private static long limit(final IdleStrategy strategy, final String name) throws Exception {
        for (Class<?> c = BackoffIdleStrategy.class; c != null; c = c.getSuperclass()) {
            for (final java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    f.setAccessible(true);
                    return f.getLong(strategy);
                }
            }
        }
        throw new AssertionError("no field " + name);
    }

    /** A thread that picks its own strategy does not follow the setting. JournalWait is no thread's idle: it is the wait on a full ring. */
    @Test
    public void noAgentPicksAStrategyOfItsOwn() throws Exception {
        final Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (final Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                final String text = Files.readString(f);
                if (text.contains("new AgentRunner(new ") || text.contains("dleStrategySupplier(BackoffIdleStrategy::new)")
                        || text.contains("new BackoffIdleStrategy(") && !text.contains("TransportConfig.idleStrategySupplier(() -> new BackoffIdleStrategy(")) {
                    found.add(f.getFileName().toString());
                }
            }
        }
        found.remove("TransportConfig.java");
        assertEquals(Set.of("JournalWait.java"), found);
    }
}

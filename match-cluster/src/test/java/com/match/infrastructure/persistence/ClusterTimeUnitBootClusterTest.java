// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import com.openexchange.cluster.time.ClusterTimeUnitSetting;
import io.aeron.cluster.NanosecondClusterClock;
import io.aeron.cluster.client.AeronCluster;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The cluster time unit at boot and from the log, on embedded drivers and on drivers launched apart (the external
 * shape).
 * <ul>
 *   <li>Members bind the unit the log reports: from the first term event on a fresh member, from the snapshot on a
 *       member restarted onto one; every later term event re-checks it. "Bound" is the unit read back from the
 *       service, never "config parsed".</li>
 *   <li>A log of another unit (here a nanosecond consensus clock under {@code CLUSTER_TIME_UNIT=us}) halts every
 *       member FATAL with the {@code [CLUSTER-TIME]} text, and nothing is applied.</li>
 *   <li>A member process with the setting absent, misspelled or {@code ms} (not supported: cluster time is
 *       microseconds) exits 78 naming it, before any Aeron component; the same member directory then boots with
 *       {@code us}.</li>
 * </ul>
 */
@RunWith(Parameterized.class)
public class ClusterTimeUnitBootClusterTest {

    private static final int CEILING = com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION;

    @Parameterized.Parameters(name = "{0}")
    public static Object[] modes() {
        return MemberProcess.Driver.values();
    }

    private final MemberProcess.Driver mode;

    public ClusterTimeUnitBootClusterTest(final MemberProcess.Driver mode) {
        this.mode = mode;
    }

    private int portBase(final int row) {
        return 11_000 + mode.ordinal() * 1_000 + row * 400;
    }

    private static void awaitBound(final MeClusterHarness.Member m, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (m.service.clusterTimeSource() == null) {
            assertTrue("member " + m.id + " did not bind the cluster time unit", System.nanoTime() < deadline);
            Thread.sleep(20);
        }
    }

    private static void assertBound(final MeClusterHarness.Member m, final String source) {
        assertEquals("member " + m.id + " source", source, m.service.clusterTimeSource().replaceAll("[0-9]+", "N"));
        assertEquals("member " + m.id + " binds the unit the log reports", TimeUnit.MICROSECONDS,
                m.service.clusterTime().unit());
        assertEquals("member " + m.id + " never halted", 0, m.failFast.get());
    }

    @Test
    public void membersBindTheLogsUnitAcrossTermsAndARestartFromASnapshot() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(portBase(0), "ctu-bind-" + mode)) {
            h.externalDriver = mode == MemberProcess.Driver.EXTERNAL;
            h.startAll();
            final MeClusterHarness.Member leader = h.awaitLeader(null, 30_000);
            for (final MeClusterHarness.Member m : h.members) {
                awaitBound(m, 20_000);
                assertBound(m, "term N event");
            }
            try (AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
                assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, CEILING, 1_000), 10_000) > 0);
                assertTrue(MeClusterHarness.await(admin,
                        () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
                h.snapshot(leader, admin);
                h.awaitSnapshotSeries(admin, -1, 30_000);
            }
            // a new term: the leader stops; the others re-check the unit at the new term event
            leader.close();
            final MeClusterHarness.Member next = h.awaitLeader(leader, 30_000);
            assertTrue("a new leader", next != leader);
            // the old leader restarts on its directories: it restores the snapshot and binds from it, then follows
            leader.start();
            awaitBound(leader, 30_000);
            assertBound(leader, "snapshot");
            h.awaitLeader(null, 30_000);
            for (final MeClusterHarness.Member m : h.members) {
                assertEquals("member " + m.id + " never halted", 0, m.failFast.get());
                assertEquals(TimeUnit.MICROSECONDS, m.service.clusterTime().unit());
            }
        }
    }

    @Test
    public void aLogOfAnotherUnitHaltsEveryMemberByName() throws Exception {
        final PrintStream prior = System.err;
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(new Tee(prior, err), true));
        try (MeClusterHarness h = new MeClusterHarness(portBase(1), "ctu-mismatch-" + mode)) {
            h.externalDriver = mode == MemberProcess.Driver.EXTERNAL;
            // the consensus modules run a nanosecond clock; the members are configured for us
            h.afterConfig = m -> m.cfg.consensusModuleContext().clusterClock(new NanosecondClusterClock());
            h.startAll();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            for (final MeClusterHarness.Member m : h.members) {
                while (m.failFast.get() == 0) {
                    assertTrue("member " + m.id + " did not halt on the unit mismatch", System.nanoTime() < deadline);
                    Thread.sleep(20);
                }
                assertNull("member " + m.id + " bound nothing", m.service.clusterTime());
            }
            final String text = err.toString(StandardCharsets.UTF_8);
            assertTrue(text, text.contains("FATAL [CLUSTER-TIME] log unit NANOSECONDS != configured MICROSECONDS"
                    + " (CLUSTER_TIME_UNIT=us) (term "));
        } finally {
            System.setErr(prior);
        }
    }

    @Test
    public void theAeronClockPropertyRefusesTheBoot() {
        Assume.assumeTrue("one row: it is decided before any driver", mode == MemberProcess.Driver.EMBEDDED);
        System.setProperty(ClusterTimeUnitSetting.AERON_CLOCK_PROP, NanosecondClusterClock.class.getName());
        try {
            final ClusterTimeUnitSetting.Refused refused = assertThrows(ClusterTimeUnitSetting.Refused.class,
                    () -> ClusterConfig.create(TestAuth.memberEnv(), 0, List.of("localhost"), portBase(2), new AppClusteredService()));
            assertEquals(78, refused.exitCode());
            assertTrue(refused.getMessage(), refused.getMessage().startsWith("[CLUSTER-TIME] REFUSED -D"
                    + ClusterTimeUnitSetting.AERON_CLOCK_PROP + "='io.aeron.cluster.NanosecondClusterClock' is set"));
        } finally {
            System.clearProperty(ClusterTimeUnitSetting.AERON_CLOCK_PROP);
        }
    }

    @Test
    public void aMemberProcessRefusesABadSettingWith78AndBootsTheSameDirectoryWithUs() throws Exception {
        final Path work = Files.createTempDirectory("ctu-process-" + mode + "-");
        final int probe = freePort();
        final Map<String, String> base = MemberProcess.standaloneEnv(work,
                probe - com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET);
        try {
            assertRefused(work, base, null, "[CLUSTER-TIME] REFUSED CLUSTER_TIME_UNIT is not set (nor"
                    + " -Dcluster.time.unit): set it to us; it has no default");
            assertRefused(work, base, "US", "[CLUSTER-TIME] REFUSED CLUSTER_TIME_UNIT='US' is not a cluster time"
                    + " unit: expected exactly us (lowercase, no whitespace)");
            assertRefused(work, base, "ms", "[CLUSTER-TIME] REFUSED CLUSTER_TIME_UNIT=ms is not supported by this"
                    + " build: cluster time is microseconds; set CLUSTER_TIME_UNIT=us");
            final Map<String, String> env = new HashMap<>(base);
            env.put("CLUSTER_TIME_UNIT", "us");
            try (MemberProcess p = MemberProcess.launch(work, mode, MatchMemberCompat.MEMBER_COMPAT, env, List.of())) {
                assertNotNull(p.awaitReady(probe, 90_000));
                assertTrue(p.log(), p.log().contains("[CLUSTER-TIME] bound MICROSECONDS from the term "));
            }
        } finally {
            org.agrona.IoUtil.delete(work.toFile(), true);
        }
    }

    private void assertRefused(final Path work, final Map<String, String> base, final String value, final String text)
            throws Exception {
        final Map<String, String> env = new HashMap<>(base);
        env.put("CLUSTER_TIME_UNIT", value); // null removes it from the child's environment
        try (MemberProcess p = MemberProcess.launch(work, mode, MatchMemberCompat.MEMBER_COMPAT, env, List.of())) {
            final MemberProcess.Exit exit = p.awaitExit(60_000);
            final String log = p.log();
            assertEquals(mode + " CLUSTER_TIME_UNIT=" + value + ": " + log, 78, exit.code());
            assertTrue(log, log.contains("Match Engine node FATAL (exit 78): " + text));
            assertFalse("refused before any Aeron component: " + log, log.contains("Driver mode"));
        }
    }

    /** A free port whose stride-0 member block (the child's port base is this minus the endpoint offset) is free too. */
    private static int freePort() {
        return com.match.TestPorts.base() + com.openexchange.cluster.ClusterPorts.NODE_ENDPOINT_OFFSET;
    }

    /** Writes to both streams (System.err is shared by every member's threads). */
    private static final class Tee extends OutputStream {
        private final OutputStream a;
        private final OutputStream b;

        Tee(final OutputStream a, final OutputStream b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public synchronized void write(final int c) throws java.io.IOException {
            a.write(c);
            b.write(c);
        }

        @Override
        public synchronized void write(final byte[] buf, final int off, final int len) throws java.io.IOException {
            a.write(buf, off, len);
            b.write(buf, off, len);
        }
    }
}

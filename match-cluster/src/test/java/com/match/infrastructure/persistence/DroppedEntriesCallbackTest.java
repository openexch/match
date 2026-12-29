// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.DroppedEntries;
import com.openexchange.cluster.MemberDroppedEntries;
import com.openexchange.cluster.NodeReadiness;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.cluster.service.Cluster;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Every callback of the service asks before it does anything: once the recording log says that a later term begins below
 * the position this member applied, no entry is applied, no snapshot is written and no role is taken.
 */
public class DroppedEntriesCallbackTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();
    private final List<String> ended = new CopyOnWriteArrayList<>();
    private final List<String> lines = new CopyOnWriteArrayList<>();

    /** A member that applied term 3 up to {@link #position}. */
    private final class Node {
        final MeStubCluster cluster = new MeStubCluster();
        final AppClusteredService service = new AppClusteredService();
        final MemberDroppedEntries member = service.watchDroppedEntries(DroppedEntriesCallbackTest.this::member);

        Node() {
            service.failFast = () -> { throw new AssertionError("failFast"); };
            inject("cluster", cluster);
            inject("metricsServer", new com.match.infrastructure.metrics.NodeMetricsServer(
                    new com.match.infrastructure.metrics.NodeMetrics()));
            term(3, 0);
            cluster.logPosition += 640;
            member.guard().entry(cluster.logPosition);
        }

        private void inject(final String field, final Object value) {
            try {
                final java.lang.reflect.Field f = AppClusteredService.class.getDeclaredField(field);
                f.setAccessible(true);
                f.set(service, value);
            } catch (final ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        void term(final long term, final long base) {
            service.onNewLeadershipTermEvent(term, cluster.nextPosition(), cluster.time, base, 0, 7,
                    TimeUnit.MICROSECONDS, 0);
        }

        long position() {
            return cluster.logPosition;
        }

        long now() {
            return cluster.time;
        }

        String metrics() {
            return service.renderMetrics();
        }
    }

    private Node cut() {
        final Node n = new Node();
        cutBelowTheState(n.member, n.position() - 32);
        return n;
    }

    private void assertStopped(final Node n, final org.junit.function.ThrowingRunnable callback) {
        assertThrows(DroppedEntries.Stop.class, callback);
        assertEquals(ended.toString(), 1, ended.size());
        assertTrue(lines.toString(), lines.stream().anyMatch(l -> l.startsWith("CRITICAL: member 0 holds dropped")));
        assertTrue("the error went on to the member's handler", lines.contains("next Truncating Cluster Log - leadershipTermId=4"));
        assertTrue(n.metrics(), n.metrics().contains("match_dropped_entries_open 1\n"));
        assertThrows("nor the next one", DroppedEntries.Stop.class, () -> n.service.onTimerEvent(1, n.now()));
        n.member.close();
    }

    @Test
    public void noSessionIsOpened() {
        final Node n = cut();
        assertStopped(n, () -> n.service.onSessionOpen(null, n.now()));
    }

    @Test
    public void noSessionIsClosed() {
        final Node n = cut();
        assertStopped(n, () -> n.service.onSessionClose(null, n.now(), CloseReason.CLIENT_ACTION));
    }

    @Test
    public void noMessageIsApplied() {
        final Node n = cut();
        assertStopped(n, () -> n.service.onSessionMessage(null, n.now(), null, 0, 0, null));
    }

    @Test
    public void noTimerIsApplied() {
        final Node n = cut();
        assertStopped(n, () -> n.service.onTimerEvent(1, n.now()));
    }

    @Test
    public void noSnapshotIsWritten() {
        final Node n = cut();
        assertStopped(n, () -> n.service.onTakeSnapshot(null));
    }

    @Test
    public void noRoleIsTaken() {
        final Node n = cut();
        assertStopped(n, () -> n.service.onRoleChange(Cluster.Role.LEADER));
    }

    @Test
    public void theTermThatBeginsBelowTheStateIsNotTaken() {
        final Node n = new Node();
        final long base = n.position() - 32;
        cutBelowTheState(n.member, base);
        assertStopped(n, () -> n.term(4, base));
    }

    /** The ordinary change of term: the next one begins where this member's state ends. */
    @Test
    public void aTermThatBeginsAtTheStateIsTaken() {
        final Node n = new Node();
        cutBelowTheState(n.member, n.position());
        n.term(4, n.position());
        n.member.guard().check();
        assertEquals(List.of(), ended);
        assertTrue(n.metrics(), n.metrics().contains("match_dropped_entries_open 0\n"));
        n.member.close();
    }

    /** After a finding of an earlier process, the event of the later term is where the log is cut: the mark says so. */
    @Test
    public void theEventOfTheLaterTermSaysThatTheLogIsCut() throws Exception {
        final java.nio.file.Path mark = tmp.getRoot().toPath().resolve("dropped-entries.mark");
        final String finding = "dropped/1 term=3 applied=5000 later_term=4 base=4000\n";
        java.nio.file.Files.writeString(mark, finding);
        final Node n = new Node();
        assertEquals("not at an earlier term", finding, java.nio.file.Files.readString(mark));
        n.term(4, n.position());
        assertEquals(finding + "cut/1\n", java.nio.file.Files.readString(mark));
        assertEquals(List.of(), ended);
        assertTrue("open until the member is ready", n.metrics().contains("_dropped_entries_open 1\n"));
        n.member.close();
    }

    /** The mark cannot say that the log is cut: neither the later term nor anything after it reaches the state. */
    @Test
    public void withoutTheLineOfTheCutNothingIsApplied() throws Exception {
        final java.io.File mark = new java.io.File(tmp.getRoot(), "dropped-entries.mark");
        java.nio.file.Files.writeString(mark.toPath(), "dropped/1 term=3 applied=5000 later_term=4 base=4000\n");
        final Node n = new Node();
        assertTrue(mark.setWritable(false));
        org.junit.Assume.assumeFalse("this user may write everywhere", java.nio.file.Files.isWritable(mark.toPath()));
        assertThrows(DroppedEntries.Stop.class, () -> n.term(4, n.position()));
        assertEquals(ended.toString(), 1, ended.size());
        assertThrows(DroppedEntries.Stop.class, () -> n.service.onSessionMessage(null, n.now(), null, 0, 0, null));
        assertThrows(DroppedEntries.Stop.class, () -> n.service.onTimerEvent(1, n.now()));
        assertThrows(DroppedEntries.Stop.class, () -> n.service.onTakeSnapshot(null));
        assertThrows(DroppedEntries.Stop.class, () -> n.service.onRoleChange(Cluster.Role.LEADER));
        assertEquals("one end", 1, ended.size());
        assertTrue(mark.setWritable(true));
        n.member.close();
    }

    /** The library reports that it cut the log, and names the later term. */
    private void cutBelowTheState(final MemberDroppedEntries member, final long base) {
        try (RecordingLog r = new RecordingLog(tmp.getRoot(), true)) {
            r.appendTerm(7, 4, base, 2);
        }
        member.errorHandler(t -> lines.add("next " + t.getMessage())).onError(
                new IllegalStateException("Truncating Cluster Log - leadershipTermId=4"));
    }

    private MemberDroppedEntries member(final NodeReadiness readiness) {
        try (RecordingLog r = new RecordingLog(tmp.getRoot(), true)) {
            r.appendTerm(7, 3, 0, 1);
        }
        return new MemberDroppedEntries(tmp.getRoot(), 0, ended::add, readiness, Map.of(), lines::add);
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.archive.client.ArchiveException;
import io.aeron.cluster.client.ClusterEvent;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The loop that ends a member, and what must not: a ready member, a network cut, a burst. */
public class RepeatedErrorLoopTest {

    private static final long MS = 1_000_000L;
    /** The recorded member failed its replay 2,504 times in 44.7 s and reported each failure twice. */
    static final int RECORDED_FAILURES = 2_504;
    static final long RECORDED_STEP_NS = 44_740 * MS / RECORDED_FAILURES;

    private long nowNs = 5_000 * MS;
    private final RepeatedErrorLoop loop = new RepeatedErrorLoop(() -> nowNs);

    /** The archive's report of the {@code i}th failed replay. */
    static ArchiveException archiveSays(final int i) {
        return new ArchiveException("replayPosition=20136928 (segmentFilePosition=0, segmentOffset=16777216,"
                + " termOffset=3359712, frameOffset=0) does not point to a valid frame, recordingId=2, replaySessionId="
                + (34_856_135_925L + i * 4_294_967_296L) + ", segmentFile=2-0.rec");
    }

    /** The consensus module's report of the same failure. */
    static ArchiveException consensusModuleSays(final int i) {
        return new ArchiveException("response for correlationId=" + (444 + 6 * i) + ", error: "
                + archiveSays(i).getMessage());
    }

    private static ClusterEvent heartbeatTimeout() {
        return new ClusterEvent("leader heartbeat timeout");
    }

    private void add(final List<RepeatedErrorLoop.Finding> found, final Throwable t) {
        final RepeatedErrorLoop.Finding finding = loop.onError(t);
        if (finding != null) {
            found.add(finding);
        }
    }

    @Test
    public void aFailingReplayWhoseReportsAlternateAndDifferEndsAMemberThatIsNotReady() {
        final List<RepeatedErrorLoop.Finding> found = new ArrayList<>();
        final long start = nowNs;
        long endedAfterMs = -1;
        for (int i = 0; i < RECORDED_FAILURES; i++) {
            add(found, archiveSays(i));
            add(found, consensusModuleSays(i));
            if (endedAfterMs < 0 && found.stream().anyMatch(RepeatedErrorLoop.Finding::endsMember)) {
                endedAfterMs = (nowNs - start) / MS;
            }
            nowNs += RECORDED_STEP_NS;
        }
        assertTrue("ended after " + endedAfterMs + " ms", endedAfterMs >= 29_900 && endedAfterMs <= 30_100);
        assertEquals("the member is ended once", 1, found.stream().filter(RepeatedErrorLoop.Finding::endsMember).count());
        final RepeatedErrorLoop.Finding last = found.stream().filter(RepeatedErrorLoop.Finding::endsMember).findFirst()
                .orElseThrow();
        assertTrue(last.line(), last.line().contains("replayPosition=# (segmentFilePosition=#"));
        assertTrue(last.line(), last.line().contains(last.count() + " Aeron errors of one kind") && last.count() > 1_500);
    }

    @Test
    public void aReadyMemberStaysAndSaysItOncePerLoop() {
        final List<RepeatedErrorLoop.Finding> found = new ArrayList<>();
        for (int round = 1; round <= 2; round++) {
            for (int i = 0; i < 10_000; i++) {
                loop.memberReady();
                add(found, consensusModuleSays(i));
                nowNs += 18 * MS;
            }
            assertEquals("one line for each loop", round, found.size());
            assertFalse(found.get(round - 1).endsMember());
            assertTrue(loop.active());
            assertTrue(loop.healthText(), loop.healthText().matches(
                    "aeron-error-loop: io\\.aeron\\.archive\\.client\\.ArchiveException \\d+ in 30 s"));
            nowNs += RepeatedErrorLoop.WINDOW_NS;
            assertFalse("the errors stopped", loop.active());
            assertNull(loop.healthText());
        }
    }

    /**
     * Of all recorded cuts of 0.5 to 5 s the run with the most errors of one kind, never ready and its errors ten times
     * as many: no loop.
     */
    @Test
    public void theErrorsOfNetworkCutsAreNoLoop() {
        final long start = nowNs;
        final double[] heartbeatTimeouts = {0, 8.5, 18.5, 38, 48, 66};
        final double[] others = {10.6, 48.7};
        for (int times = 0; times < 10; times++) {
            for (final double at : heartbeatTimeouts) {
                nowNs = start + (long) ((at + times * 0.05) * 1_000 * MS);
                assertNull(loop.onError(heartbeatTimeout()));
            }
        }
        for (final double at : others) {
            nowNs = Math.max(nowNs, start + (long) (at * 1_000 * MS));
            assertNull(loop.onError(new ClusterEvent("followerLogAwait - joinPosition=20855424 greater than logPosition="
                    + (long) at)));
        }
        assertFalse(loop.active());
    }

    @Test
    public void aMemberThatWasReadyInBetweenGetsTheWholeWindowAgain() {
        final List<RepeatedErrorLoop.Finding> found = new ArrayList<>();
        for (long ms = 0; ms < 29_000; ms += 18, nowNs += 18 * MS) {
            add(found, archiveSays((int) ms));
        }
        loop.memberReady();
        for (long ms = 0; ms < 29_900; ms += 18, nowNs += 18 * MS) {
            add(found, archiveSays((int) ms));
        }
        assertTrue(found.toString(), found.stream().noneMatch(RepeatedErrorLoop.Finding::endsMember));
        for (long ms = 0; ms < 200; ms += 18, nowNs += 18 * MS) {
            add(found, archiveSays((int) ms));
        }
        assertTrue(found.toString(), found.get(found.size() - 1).endsMember());
    }

    @Test
    public void aBurstIsNoLoop() {
        nowNs += 60_000 * MS;
        for (int i = 0; i < 10_000; i++) {
            assertNull(loop.onError(archiveSays(i)));
            nowNs += MS;
        }
        assertFalse(loop.active());
    }

    @Test
    public void textsThatDifferInMoreThanNumbersStayBoundedAndOnOneLine() {
        final List<RepeatedErrorLoop.Finding> found = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            loop.memberReady();
            final ArchiveException t = new ArchiveException("name " + (char) ('a' + i % 26) + (char) ('a' + i / 26 % 26)
                    + "\nforged line");
            // half from one place, half from more places than kinds are kept
            t.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("Place", "read", "Place.java", i % 2 == 0 ? 1 : i % 500)});
            add(found, t);
            nowNs += 9 * MS;
        }
        assertTrue(loop.kinds() + " kinds", loop.kinds() <= RepeatedErrorLoop.MAX_KINDS);
        assertEquals("the further texts of one place count together", 1, found.size());
        assertTrue(found.get(0).line(), found.get(0).line().contains("?forged line"));
        assertTrue(found.get(0).line(), found.get(0).line().indexOf('\n') < 0);
    }
}

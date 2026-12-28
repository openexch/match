// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.Publication;
import org.junit.Test;

import static org.junit.Assert.*;

/** The log line of a session that went dark: at its first skip, then at a bounded rate, for each session apart. */
public class EgressSessionMetricsTest {

    @Test
    public void theFirstSkipOfEachSessionIsLoggedThenEveryThousandth() {
        final EgressSessionMetrics m = new EgressSessionMetrics();
        int logged = 0;
        for (int i = 1; i <= 2_000; i++) {
            final long tally = m.recordSkip(42L);
            assertEquals(i, tally);
            logged += EgressSessionMetrics.shouldLog(tally) ? 1 : 0;
        }
        assertEquals("1, 1000, 2000", 3, logged);
        assertTrue("another session has its own tally", EgressSessionMetrics.shouldLog(m.recordSkip(43L)));
    }

    @Test
    public void aClosedSessionIsForgotten() {
        final EgressSessionMetrics m = new EgressSessionMetrics();
        m.recordSkip(1L);
        m.recordSkip(1L);
        m.recordSkip(2L);
        m.removeSession(1L);
        assertEquals(1L, m.recordSkip(1L));
        assertEquals(2L, m.recordSkip(2L));
    }

    @Test
    public void dispositionNamesAreHumanReadable() {
        assertEquals("NOT_CONNECTED", EgressSessionMetrics.dispositionName(Publication.NOT_CONNECTED));
        assertEquals("CLOSED", EgressSessionMetrics.dispositionName(Publication.CLOSED));
        assertEquals("MAX_POSITION_EXCEEDED", EgressSessionMetrics.dispositionName(Publication.MAX_POSITION_EXCEEDED));
        assertEquals("BACK_PRESSURED", EgressSessionMetrics.dispositionName(Publication.BACK_PRESSURED));
        assertTrue(EgressSessionMetrics.dispositionName(-99L).startsWith("OTHER"));
    }
}

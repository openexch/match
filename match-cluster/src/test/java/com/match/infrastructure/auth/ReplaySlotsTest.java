// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The count of taken replay slots: granted requests stand in for replays the archive has not counted yet. */
public class ReplaySlotsTest {

    private final ReplaySlots slots = new ReplaySlots();

    @Test
    public void aGrantedRequestCountsBeforeAndAfterItsReplayStarted() {
        slots.granted(0);
        slots.granted(1);
        assertEquals("neither replay is in the archive's count yet", 2, slots.taken(0, 2));
        assertEquals("one started", 2, slots.taken(1, 3));
        assertEquals("both started", 2, slots.taken(2, 4));
        assertEquals("one ended", 1, slots.taken(1, 5));
    }

    @Test
    public void aStartHiddenByAnEndIsCountedTwiceUntilTheTimeoutNeverTooLow() {
        slots.granted(0);
        assertEquals(1, slots.taken(1, 1));
        slots.granted(2);
        // the second replay started and the first ended between two looks: the count did not move
        assertEquals(2, slots.taken(1, 3));
        assertEquals(1, slots.taken(1, 2 + ReplaySlots.PENDING_NS));
    }

    @Test
    public void aRequestThatNeverBecameAReplayIsForgottenAfterTheTimeout() {
        slots.granted(100);
        assertEquals(1, slots.taken(0, 99 + ReplaySlots.PENDING_NS));
        assertEquals(0, slots.taken(0, 100 + ReplaySlots.PENDING_NS));
    }

    @Test
    public void moreRequestsThanTheMaximumKeepEveryOtherReaderOut() {
        for (int i = 0; i < 3 * ReplaySlots.MAX_REPLAYS; i++) {
            slots.granted(i);
            assertTrue(slots.taken(0, i) >= Math.min(i + 1, ReplaySlots.MAX_REPLAYS));
        }
    }

    @Test
    public void theReserveHoldsBothBridgesWithAnAbandonedReplayEachTwiceOver() {
        assertEquals(8, ReplaySlots.BRIDGE_RESERVE);
        assertEquals("two bridges with one abandoned replay each, four market data instances with two", 2 * 2 + 4 * 3,
                ReplaySlots.OTHER_READERS_LIMIT);
    }
}

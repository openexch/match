// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.application.engine.Engine;
import com.match.application.engine.EngineConfigState;
import com.match.application.engine.EngineConfigStateMachine.Decision;
import com.match.application.publisher.OrderStatusType;
import com.match.domain.FixedPoint;
import com.match.domain.commands.DurableOrderIntent;
import com.match.infrastructure.mejournal.generated.MessageHeaderDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.application.engine.BehaviourTwoHarness.journalSeqOf;
import static com.match.application.engine.BehaviourTwoHarness.meEpochOf;
import static com.match.application.engine.BehaviourTwoHarness.templateId;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static org.junit.Assert.*;

/**
 * Under behaviour 2 the ME journal is one dense
 * journalSeq sequence from FRESH = 1, in ring order, every frame stamped with meEpoch G; the
 * suppressed terminals and the egress-only statuses consume nothing.
 */
public class JournalSeqDenseTest {

    /**
     * Core-shaped, idHigh = omsOrderId, idLow = n << 2 | kind. An UPDATE names {@code qty} as the leg's remaining
     * (every amended leg here is unfilled and keeps its quantity), so the amend correction places {@code qty}.
     */
    private static DurableOrderIntent intent(long n, int kind, long userId, long omsOrderId, long oldOrderId,
                                             int side, double price, double qty) {
        return new DurableOrderIntent(omsOrderId, (n << 2) | kind, userId, omsOrderId, oldOrderId, FixedPoint.fromDouble(price),
                FixedPoint.fromDouble(qty), 0, BehaviourTwoHarness.MARKET, kind, 0, side, 0,
                kind == 2 ? FixedPoint.fromDouble(qty) : 0L);
    }

    private static List<Integer> templates(List<byte[]> frames) {
        final List<Integer> out = new ArrayList<>();
        for (byte[] f : frames) {
            out.add(templateId(f));
        }
        return out;
    }

    private static List<Long> seqs(List<byte[]> frames) {
        final List<Long> out = new ArrayList<>();
        for (byte[] f : frames) {
            out.add(journalSeqOf(f));
        }
        return out;
    }

    private static List<Long> range(long from, long toInclusive) {
        final List<Long> out = new ArrayList<>();
        for (long s = from; s <= toInclusive; s++) {
            out.add(s);
        }
        return out;
    }

    // ---- behaviour 2 ----

    @Test
    public void oneCommandIsConsecutiveFromFresh() {
        try (Replica r = new Replica()) {
            final List<byte[]> all = new ArrayList<>();
            final List<byte[]> fresh = r.apply(new Entry(engineConfig(1, 2, G, 15, 50_000), 64L, 1_000L));
            assertEquals(List.of(5), templates(fresh));
            assertEquals("FRESH is journalSeq 1", List.of(1L), seqs(fresh));
            all.addAll(fresh);

            final List<byte[]> makers = new ArrayList<>();
            makers.addAll(r.apply(new Entry(durableCreate(1, 100, 9001, 1, 59_000, 1), 192L, 1_001L)));
            makers.addAll(r.apply(new Entry(durableCreate(2, 101, 9002, 1, 59_001, 1), 320L, 1_002L)));
            assertEquals("two resting makers: one outcome each, NEW consumes none", List.of(3, 3), templates(makers));
            assertEquals(List.of(2L, 3L), seqs(makers));
            all.addAll(makers);

            final List<byte[]> cross = r.apply(new Entry(durableCreate(3, 200, 9003, 0, 59_001, 2), 448L, 1_003L));
            assertEquals("trade, maker FILLED, trade, maker FILLED, taker FILLED, outcome",
                    List.of(1, 2, 1, 2, 2, 3), templates(cross));
            assertEquals(range(4, 9), seqs(cross));
            all.addAll(cross);

            for (byte[] f : all) {
                assertEquals("every frame carries meEpoch G", G, meEpochOf(f));
            }
            assertSeqEpochInvariant(all);
            assertEquals("nextJournalSeq is one past the last frame", 10L, r.h.engine.meIdentity().nextJournalSeq());
            assertTrue("the identity is bound", r.h.engine.meIdentity().isBound());
        }
    }

    /** The oracle's books get one order per level below, so a replacement can be refused after its cancel. */
    private static EngineConfigState oneOrderPerLevel() {
        return EngineConfigState.of(1, EngineConfigState.IMPL_ARRAY, 4096, 100, 0,
                new EngineConfigState.MarketDef[]{new EngineConfigState.MarketDef(BehaviourTwoHarness.MARKET,
                        "BTC-USD", FixedPoint.fromDouble(50_000.0), FixedPoint.fromDouble(51_000.0),
                        FixedPoint.fromDouble(1.0))},
                2, 50_000, G, 15);
    }

    @Test
    public void suppressedTerminalsConsumeNone() {
        try (BehaviourTwoHarness h = BehaviourTwoHarness.configMode()) {
            assertEquals(Decision.FRESH, h.apply(oneOrderPerLevel(), 64L));
            com.match.application.orderbook.OracleBooks.install(h.engine, 1);
            assertEquals(List.of(1L), seqs(h.drain()));
            final Engine e = h.engine;

            // NEW: the outcome only.
            e.setCurrentLogPosition(192L);
            final var a = e.acceptDurable(intent(1, 0, 100, 9001, 0, 0, 50_500, 1), 1_001L);
            List<byte[]> f = h.drain();
            assertEquals(List.of(3), templates(f));
            assertEquals(List.of(2L), seqs(f));

            // Accepted replace: the old-leg CANCELLED is suppressed, the new leg rests NEW.
            e.setCurrentLogPosition(320L);
            final var replaced = e.acceptDurable(intent(2, 2, 100, 9001, a.orderId(), 0, 50_600, 1), 1_002L);
            assertTrue(replaced.oldCancelled());
            f = h.drain();
            assertEquals("old-leg CANCELLED not journaled", List.of(3), templates(f));
            assertEquals(List.of(3L), seqs(f));

            // Pre-cancel amend rejection (price out of range): suppressed, the outcome only.
            e.setCurrentLogPosition(448L);
            final var rejectedAmend = e.acceptDurable(intent(3, 2, 100, 9001, replaced.orderId(), 0, 60_000, 1), 1_003L);
            assertEquals(OrderStatusType.REJECTED, rejectedAmend.status());
            assertFalse(rejectedAmend.oldCancelled());
            f = h.drain();
            assertEquals("pre-cancel amend rejection not journaled", List.of(3), templates(f));
            assertEquals(List.of(4L), seqs(f));

            // A taker that fills the maker and rests PARTIALLY_FILLED: trade, maker FILLED, outcome.
            e.setCurrentLogPosition(576L);
            final var partial = e.acceptDurable(intent(4, 0, 200, 9002, 0, 1, 50_600, 2), 1_004L);
            assertEquals(OrderStatusType.PARTIALLY_FILLED, partial.status());
            f = h.drain();
            assertEquals("PARTIALLY_FILLED consumes none", List.of(1, 2, 3), templates(f));
            assertEquals(List.of(5L, 6L, 7L), seqs(f));

            // A replacement refused after its cancel (LEVEL_FULL) is a real terminal: it consumes one.
            e.setCurrentLogPosition(704L);
            final var d = e.acceptDurable(intent(5, 0, 100, 9003, 0, 0, 50_100, 1), 1_005L);
            e.setCurrentLogPosition(832L);
            e.acceptDurable(intent(6, 0, 101, 9004, 0, 0, 50_200, 1), 1_006L);
            assertEquals(List.of(8L, 9L), seqs(h.drain()));
            e.setCurrentLogPosition(960L);
            final var refused = e.acceptDurable(intent(7, 2, 100, 9003, d.orderId(), 0, 50_200, 1), 1_007L);
            assertTrue("the old leg was cancelled first", refused.oldCancelled());
            assertEquals(OrderStatusType.REJECTED, refused.status());
            f = h.drain();
            assertEquals("the new-leg REJECTED terminal, then the outcome", List.of(2, 3), templates(f));
            assertEquals(List.of(10L, 11L), seqs(f));
            final TerminalDecoder t = new TerminalDecoder().wrapAndApplyHeader(new UnsafeBuffer(f.get(0)), 0,
                    new MessageHeaderDecoder());
            assertEquals(OrderStatusType.REJECTED, t.status().value());
            assertEquals(12L, e.meIdentity().nextJournalSeq());
        }
    }
}

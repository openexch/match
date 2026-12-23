// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviourTwoHarness;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.infrastructure.generated.EngineConfigEncoder;
import com.match.infrastructure.generated.EngineImpl;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.mejournal.generated.CommandOutcomeDecoder;
import com.match.infrastructure.mejournal.generated.TerminalDecoder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.*;
import static com.match.infrastructure.persistence.TifFrames.*;
import static org.junit.Assert.*;

/**
 * The journal records of every behaviour-2 TIF, market and amend
 * outcome, in order (trade, maker FILLED when consumed, taker terminal, record 3), the terminal
 * status and reason, record 3 (result, status, orderId, reason, oldCancelled, ledgerSize) and the
 * dense journalSeq (+1 per record). The fence row is {@link FokDivergenceFenceTest}.
 */
public class TifJournalRecordTest {

    /** Expected record shapes: "T" a trade, "M" a maker FILLED, "S:r" the taker terminal status:reason. */
    private static void assertRow(String row, Run r, byte[] frame, List<String> records, int result, int status,
                                  int reason, int oldCancelled, Long orderId, boolean recorded) {
        final long seq0 = r.engine().meIdentity().nextJournalSeq();
        final int ledger0 = DurableLedgerProbe.ledgerSize(r.engine());
        final List<byte[]> f = r.send(frame);
        final List<String> actual = new ArrayList<>();
        final CommandOutcomeDecoder o = BehaviourTwoHarness.record3(f.get(f.size() - 1));
        for (int i = 0; i < f.size(); i++) {
            final byte[] b = f.get(i);
            assertEquals(row + ": dense journalSeq at frame " + i, seq0 + i, BehaviourTwoHarness.journalSeqOf(b));
            final int t = BehaviourTwoHarness.templateId(b);
            if (t == 1) {
                actual.add("T");
            } else if (t == 2) {
                final TerminalDecoder td = terminal(b);
                actual.add(td.orderId() == o.orderId() || o.orderId() == 0
                        ? td.statusRaw() + ":" + td.rejectReason() : "M" + (td.statusRaw() == FILLED ? "" : td.statusRaw()));
            } else {
                actual.add("O");
            }
        }
        final List<String> expected = new ArrayList<>(records);
        expected.add("O");
        assertEquals(row + ": records", expected, actual);
        assertEquals(row + ": seq consumed per record", seq0 + f.size(), r.engine().meIdentity().nextJournalSeq());
        assertEquals(row + ": result", result, o.result());
        assertEquals(row + ": status", status, o.status());
        assertEquals(row + ": reason", reason, o.reason());
        assertEquals(row + ": oldCancelled", oldCancelled, o.oldCancelled());
        if (orderId != null) {
            assertEquals(row + ": orderId", (long) orderId, o.orderId());
        }
        assertEquals(row + ": ledgerSize", recorded ? ledger0 + 1 : ledger0, o.ledgerSize());
    }

    private static long rest(Run r, long h, long user, int side, double price, double qty) {
        return appliedOrderId(r.send(limit(h, 0, user, side, price, qty, GTC)));
    }

    private static byte[] lowPriceMarket(boolean direct) {
        final UnsafeBuffer buffer = new UnsafeBuffer(new byte[512]);
        final EngineConfigEncoder config = new EngineConfigEncoder();
        config.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .configVersion(1).impl(direct ? EngineImpl.DIRECT : EngineImpl.ARRAY)
                .bookCapacity(direct ? 0 : 4096).maxOrdersPerLevel(direct ? 16 : 0).maxMatchesPerOrder(100)
                .behaviorVersion(2).commandLedgerCapacity(1000).genesisId(BehaviourTwoHarness.G).maxWireVersion(13);
        config.marketsCount(1).next().marketId(BehaviourTwoHarness.MARKET).symbol("LOW-USD")
                .minPrice(fp(0.01)).maxPrice(fp(0.10)).tickSize(fp(0.01));
        return Arrays.copyOf(buffer.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + config.encodedLength());
    }

    @Test
    public void quoteFloorTerminalsAndOutcomes() {
        final int applied = DurableCommandOutcome.APPLIED, rejected = DurableCommandOutcome.REJECTED;
        for (boolean direct : new boolean[]{false, true}) {
            try (Run r = freshWith(lowPriceMarket(direct))) {
                // At 0.01, 100 base atoms transfer exactly one quote atom.
                final double unit = 0.000001;
                final double half = unit / 2;
                assertRow("post only", r, limitMaker(1, 0, 100, ASK, 0.01, half, GTC), List.of("4:17"),
                        rejected, REJECTED, 17, 0, null, true);
                final long maker = rest(r, 2, 100, ASK, 0.01, 2 * unit);
                assertRow("amend", r, amendRaw(2, 1, 100, maker, ASK, 0.01, half, LIMIT, GTC, fp(2 * unit)),
                        List.of(), rejected, REJECTED, 17, 0, maker, true);
                assertRow("GTC", r, limit(3, 0, 200, BID, 0.02, half, GTC), List.of("4:17"),
                        rejected, REJECTED, 17, 0, null, true);
                assertRow("IOC", r, limit(4, 0, 200, BID, 0.02, half, IOC), List.of("3:17"),
                        applied, CANCELLED, 17, 0, null, true);
                assertRow("FOK", r, limit(5, 0, 200, BID, 0.02, 1.5 * unit, FOK), List.of("3:13"),
                        applied, CANCELLED, FOK_UNFILLABLE, 0, null, true);
                assertRow("market", r, market(6, 0, 200, BID, half, 1, GTC), List.of("4:17"),
                        rejected, REJECTED, 17, 0, null, true);
                assertEquals(200, remainingOf(book(r), maker));
                final long next = rest(r, 7, 100, ASK, 0.01, unit);
                assertRow("partial market", r, market(8, 0, 200, BID, 2.5 * unit, 1, GTC),
                        List.of("T", "M", "3:17"), applied, CANCELLED, 17, 0, null, true);
                assertEquals(100, remainingOf(book(r), next));
                assertRow("exact", r, limit(9, 0, 200, BID, 0.01, unit, FOK),
                        List.of("T", "M", "2:0"), applied, FILLED, 0, 0, null, true);
            }
        }
    }

    @Test
    public void snapshotReplayAndRetryKeepTheSameTradesAndTerminals() {
        for (boolean direct : new boolean[]{false, true}) {
            final byte[] partial = limit(3, 0, 200, BID, 0.02, 0.0000015, GTC);
            final List<Entry> log = positioned(List.of(lowPriceMarket(direct),
                    limit(1, 0, 100, ASK, 0.01, 0.000001, GTC),
                    limit(2, 0, 100, ASK, 0.01, 0.000002, GTC), partial, partial,
                    limit(4, 0, 200, BID, 0.01, 0.000002, FOK)));
            try (Replica original = new Replica()) {
                original.apply(log, 0, 3);
                try (Replica restored = Replica.restoredFrom(original.snapshot())) {
                    for (int i = 3; i < log.size(); i++) {
                        final List<byte[]> live = original.apply(log.get(i));
                        final List<byte[]> replay = restored.apply(log.get(i));
                        assertEquals(live.size(), replay.size());
                        for (int k = 0; k < live.size(); k++) assertArrayEquals(live.get(k), replay.get(k));
                        if (i == 3) {
                            assertEquals(100, tradedQuantity(live));
                            assertEquals(CANCELLED, outcome(live).status());
                            assertEquals(17, outcome(live).reason());
                        } else {
                            assertEquals(i == 4 ? 0 : 200, tradedQuantity(live));
                        }
                    }
                    assertArrayEquals(original.snapshot(), restored.snapshot());
                }
            }
        }
    }

    @Test
    public void everyRowOfSection6() {
        final int A = DurableCommandOutcome.APPLIED, R = DurableCommandOutcome.REJECTED, I = DurableCommandOutcome.INVALID;
        try (Run r = freshWith(TifFrames.config(false, 2, 0))) {
            long h = 1;
            // IOC, full fill (a consumed maker gets its FILLED after its trade).
            rest(r, h++, 100, ASK, 60_000, 1);
            long next = r.engine().getOrderIdGenerator();
            assertRow("IOC full", r, limit(h++, 0, 200, BID, 60_000, 1, IOC), List.of("T", "M", "2:0"), A, FILLED, 0, 0, next, true);
            // IOC, partial.
            rest(r, h++, 100, ASK, 60_000, 1);
            assertRow("IOC partial", r, limit(h++, 0, 200, BID, 60_000, 3, IOC), List.of("T", "M", "3:12"), A, CANCELLED,
                    IOC_REMAINDER, 0, null, true);
            // IOC, no match.
            assertRow("IOC no match", r, limit(h++, 0, 200, BID, 60_000, 3, IOC), List.of("3:12"), A, CANCELLED,
                    IOC_REMAINDER, 0, null, true);
            // IOC, cap fired (cap 2, three makers).
            for (int j = 0; j < 3; j++) rest(r, h++, 100, ASK, 60_000, 1);
            assertRow("IOC cap", r, limit(h++, 0, 200, BID, 60_000, 3, IOC), List.of("T", "M", "T", "M", "3:7"), A,
                    CANCELLED, MATCH_LIMIT, 0, null, true);
            // FOK infeasible by quantity (one maker of 1 left), by cap (three makers, cap 2).
            assertRow("FOK infeasible qty", r, limit(h++, 0, 200, BID, 60_000, 2, FOK), List.of("3:13"), A, CANCELLED,
                    FOK_UNFILLABLE, 0, null, true);
            rest(r, h++, 100, ASK, 60_000, 1);
            rest(r, h++, 100, ASK, 60_000, 1);
            assertRow("FOK infeasible cap", r, limit(h++, 0, 200, BID, 60_000, 3, FOK), List.of("3:13"), A, CANCELLED,
                    FOK_UNFILLABLE, 0, null, true);
            // FOK feasible (two makers of the three).
            assertRow("FOK feasible", r, limit(h++, 0, 200, BID, 60_000, 2, FOK), List.of("T", "M", "T", "M", "2:0"), A,
                    FILLED, 0, 0, null, true);
            // MARKET, bound filled (maker of 2 left with 1 after: no maker FILLED).
            rest(r, h++, 100, ASK, 60_000, 1);   // the third maker of above is still there: asks 1 + 1
            assertRow("MARKET bound", r, market(h++, 0, 200, BID, 1, 1_000_000, GTC), List.of("T", "M", "2:0"), A, FILLED,
                    0, 0, null, true);
            // MARKET BUY, budget first (one maker of 1 left; budget for half of it).
            assertRow("MARKET budget", r, market(h++, 0, 200, BID, 1, 30_000, GTC), List.of("T", "3:14"), A, CANCELLED,
                    BUDGET_EXHAUSTED, 0, null, true);
            // MARKET, book exhausted (the half unit left, then nothing).
            assertRow("MARKET exhausted", r, market(h++, 0, 200, BID, 1, 1_000_000, GTC), List.of("T", "M", "3:12"), A,
                    CANCELLED, IOC_REMAINDER, 0, null, true);
            // MARKET, no match: empty book (9), budget below one unit (14).
            assertRow("MARKET no liquidity", r, market(h++, 0, 200, BID, 1, 1_000_000, GTC), List.of("4:9"), R, REJECTED,
                    NO_LIQUIDITY, 0, null, true);
            rest(r, h++, 100, ASK, 60_000, 1);
            assertRow("MARKET no match budget", r, market(h++, 0, 200, BID, 1, 0.0001, GTC), List.of("4:14"), R,
                    REJECTED, BUDGET_EXHAUSTED, 0, null, true);
            // MARKET, no match: the one ask is beyond the worst price (18), also when the budget is short too.
            assertRow("MARKET no match bound", r, marketAt(h++, 0, 200, BID, fp(59_999), 1, 1_000_000, GTC), List.of("4:18"),
                    R, REJECTED, PROTECTION_PRICE, 0, null, true);
            // MARKET, quantity or budget <= 0.
            assertRow("MARKET qty 0", r, market(h++, 0, 200, BID, 0, 1_000, GTC), List.of("4:6"), R, REJECTED,
                    INVALID_QUANTITY, 0, null, true);
            assertRow("MARKET budget 0", r, market(h++, 0, 200, BID, 1, 0, GTC), List.of("4:6"), R, REJECTED,
                    INVALID_QUANTITY, 0, null, true);
            // UPDATE, reduced leg: leg 10, taker 3, amend to 8 with expected 10.
            final long lh = h++;
            final long leg = rest(r, lh, 300, BID, 59_000, 10);
            assertEquals(FILLED, outcome(r.send(market(h++, 0, 200, ASK, 3, 0, GTC))).status());
            assertRow("UPDATE reduced", r, amendRaw(lh, 1, 300, leg, BID, 59_001, 8, LIMIT, GTC, fp(10)), List.of(), A, NEW,
                    0, 1, null, true);
            final long leg2 = TifFrames.book(r).getBidOrders()[0];
            // UPDATE, no remainder: target 8, F0 = 3 at the mint (expected 8 - 3 = 5), the user amends to 4
            // (quantity 4 - 3 = 1); a taker fills 3 more in the window (leg 2): reduced 1 - 3 < 0.
            assertEquals(FILLED, outcome(r.send(market(h++, 0, 200, ASK, 3, 0, GTC))).status());
            assertRow("UPDATE no remainder", r, amendRaw(lh, 2, 300, leg2, BID, 59_001, 1, LIMIT, GTC, fp(5)), List.of(),
                    R, REJECTED, AMEND_NO_REMAINDER, 1, leg2, true);
            // UPDATE, mismatch.
            final long mh = h++;
            final long leg3 = rest(r, mh, 300, BID, 58_000, 10);
            assertRow("UPDATE mismatch", r, amendRaw(mh, 1, 300, leg3, BID, 58_001, 8, LIMIT, GTC, fp(4)), List.of(),
                    R, REJECTED, AMEND_REMAINING_MISMATCH, 0, leg3, true);
            // INVALID: a market create without a worst price, tif, amend reference, amend type.
            assertRow("INVALID market price", r, marketAt(h++, 0, 300, BID, 0, 1, 1_000, GTC), List.of(), I, -1, 0, 0, 0L, false);
            assertRow("INVALID tif", r, limitMaker(h++, 0, 300, BID, 57_000, 1, IOC), List.of(), I, -1, 0, 0, 0L, false);
            assertRow("INVALID reference", r, amendRaw(mh, 2, 300, leg3, BID, 58_001, 8, LIMIT, GTC, 0), List.of(), I, -1,
                    0, 0, 0L, false);
            assertRow("INVALID type", r, amendRaw(mh, 3, 300, leg3, BID, 58_001, 8, MARKET, GTC, fp(10)), List.of(), I, -1,
                    0, 0, 0L, false);
        }
        // UPDATE, reduced leg that could not rest (direct, a level of 1 already full): the new
        // leg's REJECTED terminal, then record 3 REJECTED oldCancelled 1.
        try (Run r = freshWith(TifFrames.config(true, 100, 1))) {
            rest(r, 1, 100, BID, 58_000, 1);
            final long leg = rest(r, 2, 101, BID, 57_000, 10);
            assertEquals(FILLED, outcome(r.send(market(3, 0, 200, ASK, 4, 0, GTC))).status()); // 1 @58000, 3 of leg
            rest(r, 4, 102, BID, 56_000, 1);
            final long next = r.engine().getOrderIdGenerator();
            assertRow("UPDATE reduced, could not rest", r, amendRaw(2, 1, 101, leg, BID, 56_000, 8, LIMIT, GTC, fp(10)),
                    List.of("4:3"), R, REJECTED, 3, 1, next, true);
        }
    }
}

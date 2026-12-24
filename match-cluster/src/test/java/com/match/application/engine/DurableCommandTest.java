// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.domain.FixedPoint;
import com.match.application.publisher.*;
import com.match.infrastructure.journal.SettlementJournal;
import com.match.infrastructure.persistence.*;
import org.agrona.ExpandableArrayBuffer;
import org.junit.*;
import static org.junit.Assert.*;
import java.nio.ByteOrder;

public class DurableCommandTest {
    private Engine engine;
    private MatchEventPublisher publisher;
    private SettlementJournal journal;
    private SbeDemuxer demux;
    private static final long PRICE = FixedPoint.fromDouble(59000);
    private static final long QTY = FixedPoint.fromDouble(1);
    @Before public void setup() {
        engine = com.match.application.engine.TestEngines.withCompiledMarkets("direct");
        journal = new SettlementJournal(1 << 16);
        publisher = new MatchEventPublisher();
        publisher.setSettlementJournal(journal);
        publisher.initMarket(1, new MarketEventHandler() {
            public int getMarketId() { return 1; }
            public void onEvent(PublishEvent e, long s, boolean end) {}
        });
        publisher.start(); engine.setEventPublisher(publisher); demux = new SbeDemuxer(engine);
    }
    @After public void close() { publisher.shutdown(); engine.close(); }
    // Core-shaped ids: idHigh = omsOrderId = OMS, idLow = id << 2 | kind.
    private static final long OMS = 9001;
    // Independent wire fixture: schema 1/v14, durable command template 9, fixed block 88.
    private void send(long id, int kind, long old, long price) {
        sendWire(id, kind, old, price, 0, kind == 2 ? QTY : 0);
    }
    private void restart(ExpandableArrayBuffer snapshot, int n) {
        engine.close(); engine=Engine.deferredUntilConfig(); engine.setEventPublisher(publisher);
        SnapshotCodec.deserialize(snapshot,0,n,engine); demux=new SbeDemuxer(engine);
    }
    @Test public void lostAckRetryCreatesOneOrder() {
        long before=engine.getOrderIdGenerator(); send(1,0,0,PRICE); send(1,0,0,PRICE);
        assertEquals(before+1, engine.getOrderIdGenerator());
        assertEquals(4, engine.getEngine(1).getBidOrders().length);
    }
    @Test public void sameIdentityDifferentPayloadCannotApply() {
        long before=engine.getOrderIdGenerator(); send(1,0,0,PRICE); send(1,0,0,PRICE+100000000);
        assertEquals(before+1, engine.getOrderIdGenerator());
        assertEquals(PRICE, engine.getEngine(1).getBestBid());
    }
    @Test public void distinctSliceCommandsMayShareParent() {
        long before=engine.getOrderIdGenerator(); send(1,0,0,PRICE); send(2,0,0,PRICE);
        assertEquals(before+2, engine.getOrderIdGenerator());
    }
    @Test public void snapshotRestartRetainsDedupe() {
        long before=engine.getOrderIdGenerator(); send(1,0,0,PRICE);
        var snapshot=new ExpandableArrayBuffer(); int n=SnapshotCodec.serialize(engine, java.util.concurrent.TimeUnit.MICROSECONDS, snapshot);
        restart(snapshot, n);
        send(1,0,0,PRICE); assertEquals(before+1, engine.getOrderIdGenerator());
        assertEquals(4, engine.getEngine(1).getBidOrders().length);
    }
    private com.match.domain.commands.DurableOrderIntent intent(long id,int kind,long old,long price,int side) {
        return new com.match.domain.commands.DurableOrderIntent(OMS,(id<<2)|kind,100,OMS,old,price,QTY,0,1,kind,0,side,
                0,kind==2?QTY:0);
    }
    private java.util.List<byte[]> entries() {
        var result=new java.util.ArrayList<byte[]>();
        journal.ringBuffer().read((t,b,i,n)->{ byte[] v=new byte[n]; b.getBytes(i,v); result.add(v); },1024);
        return result;
    }
    // Independent wire fixture: schema 1/v14, template 9, block 88 (timeInForce @71, expectedOldRemaining @72,
    // executeBeforeUs @80, 0 = no limit).
    private void sendWire(long id, int kind, long old, long price, int tif, long expectedOldRemaining) {
        var b = new ExpandableArrayBuffer();
        b.putShort(0, (short)88, ByteOrder.LITTLE_ENDIAN);
        b.putShort(2, (short)9, ByteOrder.LITTLE_ENDIAN);
        b.putShort(4, (short)1, ByteOrder.LITTLE_ENDIAN);
        b.putShort(6, (short)14, ByteOrder.LITTLE_ENDIAN);
        long[] values = {OMS, (id<<2)|kind, 100, OMS, old, price, QTY};
        for (int i=0; i<7; i++) b.putLong(8+i*8, values[i], ByteOrder.LITTLE_ENDIAN);
        b.putLong(64, 0, ByteOrder.LITTLE_ENDIAN);
        b.putInt(72, 1, ByteOrder.LITTLE_ENDIAN);
        b.putByte(76, (byte)kind); b.putByte(77, (byte)0); b.putByte(78, (byte)0);
        b.putByte(79, (byte)tif); b.putLong(80, expectedOldRemaining, ByteOrder.LITTLE_ENDIAN);
        b.putLong(88, 0, ByteOrder.LITTLE_ENDIAN);
        demux.dispatchTrusted(b, 0, 96, 1000 + id);
    }
    @Test public void rejectedAmendHasDurableOutcomeButNoFinancialTerminal() {
        var created=engine.acceptDurable(intent(1,0,0,PRICE,0),1000); entries();
        var amended=engine.acceptDurable(intent(2,2,created.orderId(),0,0),2000);
        assertEquals(1,amended.result()); assertEquals(4,amended.status()); assertFalse(amended.oldCancelled());
        assertEquals(created.orderId(),amended.orderId()); assertEquals(PRICE,engine.getEngine(1).getBestBid());
        assertEquals(1,entries().size()); assertEquals(0,journal.appendedTerminals());
    }
    @Test public void replaceOutcomePreservesBothLegsAndRetryDoesNotReplaceAgain() {
        var created=engine.acceptDurable(intent(1,0,0,PRICE,0),1000);
        var change=intent(2,2,created.orderId(),PRICE+100000000,0);
        var replaced=engine.acceptDurable(change,2000);
        assertTrue(replaced.oldCancelled()); assertNotEquals(created.orderId(),replaced.orderId());
        assertEquals(created.orderId(),replaced.intent().oldOrderId());
        assertEquals(replaced,engine.acceptDurable(change,3000));
        assertEquals(4,engine.getEngine(1).getBidOrders().length); assertEquals(0,journal.appendedTerminals());
    }
    @Test public void cancelRetryEmitsOneFinancialTerminal() {
        var created=engine.acceptDurable(intent(1,0,0,PRICE,0),1000);
        var c=intent(2,1,created.orderId(),0,0);
        var cancelled=engine.acceptDurable(c,2000);
        assertEquals(3,cancelled.status()); assertEquals(cancelled,engine.acceptDurable(c,3000));
        assertEquals(1,journal.appendedTerminals()); assertTrue(engine.getEngine(1).isBidEmpty());
    }
    @Test public void wrongOwnerCannotCancelLiveLeg() {
        var created=engine.acceptDurable(intent(1,0,0,PRICE,0),1000);
        var c=new com.match.domain.commands.DurableOrderIntent(OMS,(2<<2)|1,101,OMS,created.orderId(),0,0,0,1,1,0,0);
        assertEquals(5,engine.acceptDurable(c,2000).result());
        assertEquals(PRICE,engine.getEngine(1).getBestBid()); assertEquals(0,journal.appendedTerminals());
    }
    @Test public void absentLegIsNotFinancialClosureEvidence() {
        assertEquals(4,engine.acceptDurable(intent(1,1,777,0,0),1000).result());
        assertEquals(0,journal.appendedTerminals());
    }
    @Test public void journalTurnedOffLaterStillAppliesAndCountsDarkOutcome() {
        publisher.setSettlementJournal(null);
        long before=engine.getOrderIdGenerator();
        engine.acceptDurable(intent(1,0,0,PRICE,0),1000);
        assertEquals(before+1,engine.getOrderIdGenerator()); assertFalse(engine.getEngine(1).isBidEmpty());
        assertEquals(1,publisher.getDarkCommandOutcomeCount()); assertTrue(entries().isEmpty());
    }
    @Test public void truncatedOrCorruptSnapshotCannotDiscardDedupe() {
        send(1,0,0,PRICE); var b=new ExpandableArrayBuffer(); int n=SnapshotCodec.serialize(engine, java.util.concurrent.TimeUnit.MICROSECONDS, b);
        // Each cut is restored into a fresh engine (a restore needs one), so only the cut decides.
        for(int cut=20;cut<n;cut++) {
            final int len=cut;
            assertThrows(IllegalStateException.class,()->SnapshotCodec.deserialize(b,0,len,Engine.deferredUntilConfig()));
        }
        b.putByte(n-1,(byte)(b.getByte(n-1)^1));
        assertThrows(IllegalStateException.class,()->SnapshotCodec.deserialize(b,0,n,Engine.deferredUntilConfig()));
        // Positive control: the whole image restores and keeps the identity.
        b.putByte(n-1,(byte)(b.getByte(n-1)^1));
        final Engine restored=Engine.deferredUntilConfig();
        SnapshotCodec.deserialize(b,0,n,restored);
        assertEquals(1,restored.ledgerV2().size());
    }
    @Test public void restartRetainsReplaceOwnershipAndOutcomes() {
        var created=engine.acceptDurable(intent(1,0,0,PRICE,0),1000);
        var change=intent(2,2,created.orderId(),PRICE+100000000,0);
        var replaced=engine.acceptDurable(change,2000);
        var b=new ExpandableArrayBuffer(); int n=SnapshotCodec.serialize(engine, java.util.concurrent.TimeUnit.MICROSECONDS, b);
        engine.close(); engine=Engine.deferredUntilConfig(); engine.setEventPublisher(publisher);
        assertEquals(n,SnapshotCodec.deserialize(b,0,n,engine).bytesConsumed);
        assertEquals(replaced,engine.acceptDurable(change,3000));
        assertEquals(3,engine.acceptDurable(intent(3,1,replaced.orderId(),0,0),4000).status());
    }

    @Test public void fullLedgerFencesNewCommandsWithoutForgettingOldIdentity() {
        var c=intent(1,0,0,PRICE,0); var original=engine.acceptDurable(c,1000); entries();
        final int capacity=engine.ledgerV2().capacity();
        for(int i=2;engine.ledgerV2().size()<capacity;i++)
            engine.ledgerV2().record(new com.match.domain.commands.DurableCommandOutcome(
                intent(i,1,999,0,0),0,1000,0,-1,0,false,4));
        long before=engine.getOrderIdGenerator();
        assertEquals(3,engine.acceptDurable(intent(capacity+1,0,0,PRICE,0),2000).result());
        assertEquals(before,engine.getOrderIdGenerator());
        assertEquals(original,engine.acceptDurable(c,3000));
        assertEquals(capacity,engine.ledgerV2().size());
    }


    /** Journal presence is node env, not replicated state: it must not change what the log applies. */
    @Test public void journalDarkNodeAppliesAndDedupesWithoutHalting() {
        publisher.shutdown();
        publisher = new MatchEventPublisher(); // SETTLEMENT_JOURNAL_ENABLED unset on this node
        publisher.initMarket(1, new MarketEventHandler() {
            public int getMarketId() { return 1; }
            public void onEvent(PublishEvent e, long s, boolean end) {}
        });
        publisher.start(); engine.setEventPublisher(publisher);
        long before=engine.getOrderIdGenerator();
        send(1,0,0,PRICE); send(1,0,0,PRICE);
        assertEquals(before+1, engine.getOrderIdGenerator());
        assertEquals(PRICE, engine.getEngine(1).getBestBid());
        assertEquals(1, engine.ledgerV2().size());
        // The equal retry is suppressed: one outcome reached the (dark) sink.
        assertEquals(1, publisher.getDarkCommandOutcomeCount());
    }

    @Test public void journalDarkAndJournaledReplicasReachTheSameState() {
        var dark = com.match.application.engine.TestEngines.withCompiledMarkets("direct");
        var darkPublisher = new MatchEventPublisher();
        darkPublisher.initMarket(1, new MarketEventHandler() {
            public int getMarketId() { return 1; }
            public void onEvent(PublishEvent e, long s, boolean end) {}
        });
        darkPublisher.start(); dark.setEventPublisher(darkPublisher);
        try {
            var c = intent(1,0,0,PRICE,0);
            engine.setCurrentLogPosition(128); dark.setCurrentLogPosition(128);
            assertEquals(engine.acceptDurable(c,1000), dark.acceptDurable(c,1000));
            engine.setCurrentLogPosition(256); dark.setCurrentLogPosition(256);
            assertEquals(engine.acceptDurable(c,2000), dark.acceptDurable(c,2000));
            // The tradeId generator is engine state now; compare it, never zero it.
            assertEquals(engine.getTradeIdGenerator(), dark.getTradeIdGenerator());
            var a = new ExpandableArrayBuffer(); int n = SnapshotCodec.serialize(engine, java.util.concurrent.TimeUnit.MICROSECONDS, a);
            var b = new ExpandableArrayBuffer(); int m = SnapshotCodec.serialize(dark, java.util.concurrent.TimeUnit.MICROSECONDS, b);
            assertEquals(n, m);
            byte[] x = new byte[n], y = new byte[m]; a.getBytes(0,x); b.getBytes(0,y);
            assertArrayEquals(x, y);
        } finally { darkPublisher.shutdown(); dark.close(); }
    }
}

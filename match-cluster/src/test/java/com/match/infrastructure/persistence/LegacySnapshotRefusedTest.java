// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.application.engine.TestEngines;
import org.agrona.ExpandableArrayBuffer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * S4 T10 (R-C6): an image that carries order books and no engineConfig block (a legacy-mode image) is refused by
 * this build, which creates engines only from a recorded EngineConfig; it used to restore with an ERROR and the
 * orders dropped. An image before the genesis must be virgin; a virgin one (no books) still restores.
 */
public class LegacySnapshotRefusedTest {

    /** Hand-built: no writer of this build writes books without a config. */
    private static byte[] legacyImageWithOneOrder() {
        final ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        int p = 0;
        b.putLong(p, 2); p += 8;                          // orderIdGen
        b.putLong(p, 1); p += 8;                          // tradeIdGen
        b.putInt(p, 1); p += 4;                           // one market
        b.putInt(p, Engine.MARKET_BTC_USD); p += 4;
        b.putInt(p, 1); p += 4;                           // one bid
        b.putLong(p, 1); p += 8; b.putLong(p, 100); p += 8;
        b.putLong(p, 6_000_000_000_000L); p += 8; b.putLong(p, 100_000_000L); p += 8;
        b.putInt(p, 0); p += 4;                           // no asks
        b.putLong(p, 0); p += 8;                          // timer
        b.putInt(p, 1); p += 4;                           // omsMap: 1 -> 9001
        b.putLong(p, 1); p += 8; b.putLong(p, 9001); p += 8;
        return LaunchModeServices.envelopeV4(java.util.Arrays.copyOf(b.byteArray(), p));
    }

    @Test
    public void anImageWithBooksAndNoConfigBlockIsRefusedWithTheGenesisText() {
        final byte[] image = legacyImageWithOneOrder();
        final Engine node = Engine.deferredUntilConfig();
        final IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> SnapshotCodec.deserialize(new org.agrona.concurrent.UnsafeBuffer(image), 0, image.length, node));
        assertEquals("[SNAPSHOT] refused: an image without an engineConfig block must be virgin, this one holds"
                + " orderIdGenerator=2 tradeIdGenerator=1 markets=1 omsMap=1 bookClocks=0 (a clean genesis is required)",
                refused.getMessage());
        org.junit.Assert.assertTrue("nothing installed", node.isVirgin());
    }

    @Test
    public void theServiceStopsOnItAndNeverServes() {
        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        final String err = LaunchModeServices.stderrOf(() -> assertFalse("refused", node.load(legacyImageWithOneOrder())));
        assertEquals("one stop", 1, node.failFast.get());
        assertEquals("not the exit-78 seam: the recovery is a genesis, not a build", 0, node.failFastIncompatible.get());
        assertFalse(err.contains("orders dropped"));
        assertTrue(node.engine().getEngines().isEmpty());
    }

    @Test
    public void anEmptyImageWithoutAConfigBlockStillRestores() {
        final Engine source = Engine.deferredUntilConfig();
        final ExpandableArrayBuffer b = new ExpandableArrayBuffer();
        final int len = SnapshotCodec.serialize(source, 0L, b);
        final LaunchModeServices.Service node = new LaunchModeServices.Service(true);
        assertEquals(true, node.load(java.util.Arrays.copyOf(b.byteArray(), len)));
        assertEquals(0, node.failFast.get());
        assertTrue(node.engine().getEngines().isEmpty());
    }
}

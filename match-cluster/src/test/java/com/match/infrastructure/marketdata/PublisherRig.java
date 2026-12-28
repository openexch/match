// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.engine.Engine;
import com.match.application.publisher.MarketDataAudience;
import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.ArrayList;
import java.util.List;

/**
 * Test scope: the market publishers of an engine, one per market, without their threads: {@link #flushAll()} is one
 * tick of every one, so "within two flushes" is counted in calls, never in wall time.
 */
public final class PublisherRig {

    private final List<MarketPublisher> publishers = new ArrayList<>();

    public PublisherRig(final Engine engine, final MarketDataAudience audience, final int... marketIds) {
        for (int m : marketIds) {
            final MarketPublisher p = new MarketPublisher(m, engine.getEngine(m), engine.versions(), audience);
            NegativeControlSeams.apply(p);
            publishers.add(p);
        }
    }

    /** One publisher interval on every market (the scheduler's tick). */
    public void flushAll() {
        for (MarketPublisher p : publishers) {
            flush(p);
        }
    }

    /** One round of one publisher, with this thread as the service thread too. */
    static void flush(final MarketPublisher p) {
        if (p.ask()) {
            p.view().fill();
            p.send();
        }
    }

    /** The market of a frame of the market data stream; every one of its templates starts with term, epoch, market. */
    public static int marketOf(final byte[] frame) {
        return new UnsafeBuffer(frame).getInt(MessageHeaderDecoder.ENCODED_LENGTH
                + BookSnapshotDecoder.marketIdEncodingOffset(), java.nio.ByteOrder.LITTLE_ENDIAN);
    }

    /** A decoded BookSnapshot (22) or BookDelta (25). */
    public static final class BookFrame {
        public final int templateId;
        public final int marketId;
        public final long bookVersion;
        public final long fromVersion; // -1 for a snapshot
        public final int bids;          // snapshot: bid levels; delta: changes
        public final int asks;          // snapshot: ask levels; delta: 0
        public final List<Integer> updateTypes = new ArrayList<>(); // delta: raw update type per change
        public long clusterTimeUs;      // the book's cluster time (v13)
        public long term;
        public long meEpoch;

        BookFrame(final int templateId, final int marketId, final long bookVersion, final long fromVersion,
                  final int bids, final int asks) {
            this.templateId = templateId;
            this.marketId = marketId;
            this.bookVersion = bookVersion;
            this.fromVersion = fromVersion;
            this.bids = bids;
            this.asks = asks;
        }

        public boolean isSnapshot() {
            return templateId == BookSnapshotDecoder.TEMPLATE_ID;
        }

        @Override
        public String toString() {
            return (isSnapshot() ? "BookSnapshot" : "BookDelta") + "{market=" + marketId + " bookVersion=" + bookVersion
                    + " clusterTimeUs=" + clusterTimeUs
                    + (isSnapshot() ? " bids=" + bids + " asks=" + asks : " from=" + fromVersion + " changes=" + bids)
                    + "}";
        }
    }

    /** The book frames among {@code frames}, in order; every other template is skipped. */
    public static List<BookFrame> bookFrames(final List<byte[]> frames) {
        final List<BookFrame> out = new ArrayList<>();
        final MessageHeaderDecoder h = new MessageHeaderDecoder();
        for (byte[] frame : frames) {
            final UnsafeBuffer b = new UnsafeBuffer(frame);
            h.wrap(b, 0);
            if (h.templateId() == BookSnapshotDecoder.TEMPLATE_ID) {
                final BookSnapshotDecoder d = new BookSnapshotDecoder();
                d.wrap(b, h.encodedLength(), h.blockLength(), h.version());
                final int market = d.marketId();
                final long version = d.bookVersion();
                int bids = 0;
                for (BookSnapshotDecoder.BidsDecoder ignored : d.bids()) {
                    bids++; // a group is read in order: walk the bids before the asks
                }
                int asks = 0;
                for (BookSnapshotDecoder.AsksDecoder ignored : d.asks()) {
                    asks++;
                }
                final BookFrame f = new BookFrame(BookSnapshotDecoder.TEMPLATE_ID, market, version, -1, bids, asks);
                f.clusterTimeUs = d.clusterTimeUs();
                f.term = d.leadershipTermId();
                f.meEpoch = d.meEpoch();
                out.add(f);
            } else if (h.templateId() == BookDeltaDecoder.TEMPLATE_ID) {
                final BookDeltaDecoder d = new BookDeltaDecoder();
                d.wrap(b, h.encodedLength(), h.blockLength(), h.version());
                final int market = d.marketId();
                final long version = d.bookVersion();
                final long from = d.fromVersion();
                final long clusterTimeUs = d.clusterTimeUs();
                final List<Integer> types = new ArrayList<>();
                for (BookDeltaDecoder.ChangesDecoder c : d.changes()) {
                    types.add((int) c.updateTypeRaw());
                }
                final BookFrame f = new BookFrame(BookDeltaDecoder.TEMPLATE_ID, market, version, from, types.size(), 0);
                f.updateTypes.addAll(types);
                f.clusterTimeUs = clusterTimeUs;
                f.term = d.leadershipTermId();
                f.meEpoch = d.meEpoch();
                out.add(f);
            }
        }
        return out;
    }

    /** The book frames of one market. */
    public static List<BookFrame> bookFrames(final List<byte[]> frames, final int marketId) {
        final List<BookFrame> out = new ArrayList<>();
        for (BookFrame f : bookFrames(frames)) {
            if (f.marketId == marketId) {
                out.add(f);
            }
        }
        return out;
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.TestPorts;
import com.match.infrastructure.generated.BookDeltaDecoder;
import com.match.infrastructure.generated.BookSnapshotDecoder;
import com.match.infrastructure.generated.LastTradeDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.marketdata.MarketDataStreams;
import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Test scope: a client's side of the market data stream. It listens on {@link #channel}, which is also the egress
 * channel of the client's cluster session: a fixed port, so the media driver gives both the same socket.
 */
final class MarketDataReader implements AutoCloseable {

    /** One received frame. */
    record Frame(int template, int version, long term, long meEpoch, int market, long bookVersion, long fromVersion,
                 long tradeId, long price, long receivedNs) { }

    final String channel;
    final List<Frame> frames = new ArrayList<>();
    private final Aeron aeron;
    private final Subscription subscription;
    private final FragmentAssembler assembler = new FragmentAssembler((b, offset, length, h) -> take(b, offset, length));

    MarketDataReader(final String aeronDirectory) {
        this(aeronDirectory, "aeron:udp?endpoint=localhost:" + TestPorts.port());
    }

    MarketDataReader(final String aeronDirectory, final String channel) {
        this(aeronDirectory, channel, "");
    }

    /** {@code own}: parameters of the subscription alone, such as a small receive window; Match never sees them. */
    MarketDataReader(final String aeronDirectory, final String channel, final String own) {
        this.channel = channel;
        this.aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDirectory));
        this.subscription = aeron.addSubscription(channel + own, MarketDataStreams.STREAM_ID);
    }

    int poll() {
        return subscription.poll(assembler, 64);
    }

    boolean isConnected() {
        return subscription.isConnected();
    }

    private void take(final org.agrona.DirectBuffer buffer, final int offset, final int length) {
        final byte[] copy = new byte[length];
        buffer.getBytes(offset, copy);
        final UnsafeBuffer b = new UnsafeBuffer(copy);
        final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(b, 0);
        final long now = System.nanoTime();
        switch (h.templateId()) {
            case BookSnapshotDecoder.TEMPLATE_ID -> {
                final BookSnapshotDecoder d = new BookSnapshotDecoder().wrapAndApplyHeader(b, 0, h);
                frames.add(new Frame(h.templateId(), h.version(), d.leadershipTermId(), d.meEpoch(), d.marketId(),
                        d.bookVersion(), -1, 0, 0, now));
            }
            case BookDeltaDecoder.TEMPLATE_ID -> {
                final BookDeltaDecoder d = new BookDeltaDecoder().wrapAndApplyHeader(b, 0, h);
                frames.add(new Frame(h.templateId(), h.version(), d.leadershipTermId(), d.meEpoch(), d.marketId(),
                        d.bookVersion(), d.fromVersion(), 0, 0, now));
            }
            case LastTradeDecoder.TEMPLATE_ID -> {
                final LastTradeDecoder d = new LastTradeDecoder().wrapAndApplyHeader(b, 0, h);
                frames.add(new Frame(h.templateId(), h.version(), d.leadershipTermId(), d.meEpoch(), d.marketId(), 0, -1,
                        d.tradeId(), d.price(), now));
            }
            default -> throw new AssertionError("template " + h.templateId() + " on the market data stream");
        }
    }

    /** The frames of {@code template} for {@code market}. */
    List<Frame> of(final int template, final int market) {
        return frames.stream().filter(f -> f.template() == template && f.market() == market).toList();
    }

    /** The newest book version received for {@code market}, -1 before its first snapshot. */
    long bookVersion(final int market) {
        long version = -1;
        for (final Frame f : frames) {
            if (f.market() == market && f.template() != LastTradeDecoder.TEMPLATE_ID) {
                version = f.bookVersion();
            }
        }
        return version;
    }

    /** What a strict reader would call a broken ladder: a delta that does not extend the frame before it. */
    static List<String> breaks(final List<Frame> frames) {
        final List<String> out = new ArrayList<>();
        final TreeMap<Integer, Frame> last = new TreeMap<>();
        for (final Frame f : frames) {
            if (f.template() == LastTradeDecoder.TEMPLATE_ID) {
                continue;
            }
            final Frame before = last.put(f.market(), f);
            if (f.template() == BookDeltaDecoder.TEMPLATE_ID
                    && (before == null || before.bookVersion() != f.fromVersion() || before.term() != f.term())) {
                out.add(f + " after " + before);
            }
        }
        return out;
    }

    @Override
    public void close() {
        aeron.close();
    }
}

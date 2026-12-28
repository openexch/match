// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.publisher.MarketDataAudience;
import com.match.application.publisher.MarketDataCounters;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/** Test scope: readers that keep what they were offered, under a leadership the test sets. */
public final class RecordingAudience implements MarketDataAudience {

    public static final long EPOCH = 77;

    /** One reader. Not connected, or with refusals left, it takes nothing. */
    public static final class RecordingReader implements Reader {
        public final List<byte[]> frames = new ArrayList<>();
        public boolean connected = true;
        public int refusals;
        public int offers;
        private final int market; // 0 = every market

        public RecordingReader() {
            this(0);
        }

        /** Refuses the frames of {@code market} only. */
        public RecordingReader(final int market) {
            this.market = market;
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public boolean offer(final DirectBuffer buffer, final int offset, final int length) {
            offers++;
            final byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            if (!connected) {
                return false;
            }
            if (refusals > 0 && (market == 0 || PublisherRig.marketOf(copy) == market)) {
                refusals--;
                return false;
            }
            frames.add(copy);
            return true;
        }

        public List<byte[]> of(final int... templates) {
            final List<byte[]> out = new ArrayList<>();
            for (final byte[] f : frames) {
                final int t = new MessageHeaderDecoder().wrap(new UnsafeBuffer(f), 0).templateId();
                if (Arrays.stream(templates).anyMatch(want -> want == t)) {
                    out.add(f);
                }
            }
            return out;
        }

        public List<PublisherRig.BookFrame> books() {
            return PublisherRig.bookFrames(frames);
        }
    }

    private final MarketDataCounters counters = new MarketDataCounters();
    private final Supplier<Lead> lead;
    private Lead own = new Lead(1, EPOCH);
    private Reader[] readers;

    /** Leading term 1 with {@code readers}. */
    public RecordingAudience(final Reader... readers) {
        this.lead = () -> own;
        this.readers = readers;
    }

    /** The leadership is somebody else's to say (a service under test). */
    public RecordingAudience(final Supplier<Lead> lead, final Reader... readers) {
        this.lead = lead;
        this.readers = readers;
    }

    public void lead(final Lead lead) {
        own = lead;
    }

    public void readers(final Reader... readers) {
        this.readers = readers;
    }

    @Override
    public Lead lead() {
        return lead.get();
    }

    @Override
    public Reader[] readers() {
        return readers;
    }

    @Override
    public MarketDataCounters counters() {
        return counters;
    }
}

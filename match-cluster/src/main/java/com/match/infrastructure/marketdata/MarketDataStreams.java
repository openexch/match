// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.marketdata;

import com.match.application.publisher.MarketDataAudience;
import com.match.application.publisher.MarketDataCounters;
import com.match.infrastructure.TransportConfig;
import com.match.infrastructure.persistence.LineBudget;
import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.ExclusivePublication;
import io.aeron.logbuffer.LogBufferDescriptor;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.collections.LongHashSet;
import org.agrona.SystemUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/**
 * The market data streams of the leader: one Aeron publication for each session entitled to market data, on stream id
 * {@link #STREAM_ID} of the address the session receives its cluster egress at. A slow reader therefore holds back
 * nobody else, and a reader needs no port, key or setting beyond its session.
 *
 * <p>The service thread says what is wanted ({@link #lead(Lead)}, {@link #sessions}) with one volatile write; a thread
 * of this class opens and closes the publications; the market data publisher reads the result and offers. Nothing here is
 * replicated: no log entry, no journal record, nothing in a snapshot.</p>
 *
 * <p>The publications belong to an Aeron client of their own. The container's client is not used, so an error or a
 * timeout of a market data stream never reaches the thread that applies the log.</p>
 *
 * <p><b>The media driver's directory is memory the member lives on.</b> The driver has the pages of a publication
 * allocated when it opens it (not sparse), so a page that is not there any more is never found by the driver's sender
 * or by an offer: that fault would end the member. And the driver is asked only while the directory has room for the
 * publication and {@link #reserveBytes} beside it. An embedded driver reports each refusal for want of space to the
 * member, which ends itself when the same error keeps coming.</p>
 */
public final class MarketDataStreams implements MarketDataAudience, AutoCloseable {

    /** Away from Aeron's own default stream ids (100 to 108). */
    public static final int STREAM_ID = 1103;
    /** Of each publication: three terms of this size in the media driver, on both sides. */
    public static final int TERM_LENGTH = 4 * 1024 * 1024;
    /**
     * How far a stream may run ahead of its reader: room for a full book of every market a member can hold, twice. A
     * reader that falls further behind gets full books, not a long backlog of old changes.
     */
    public static final int WINDOW_LENGTH = 256 * 1024;
    /** Fits an Ethernet frame of 1500 bytes: a reader may be on a network without jumbo frames. */
    public static final int MTU_LENGTH = 1408;

    /** Between two looks at what is wanted, and the first pause after a failure. It doubles with each one in a row. */
    static final long RETRY_NS = 1_000_000_000L;
    static final long LONGEST_RETRY_NS = 60_000_000_000L;
    /** What the driver allocates for one publication. */
    static final long LOG_LENGTH = logLength(TERM_LENGTH);
    /** Of {@link #reserveBytes}: the driver's and the archives' own files that are allocated as they are used. */
    private static final long SPARSE_FILES_BYTES = 16 * 1024 * 1024;
    /** The service thread waits for this thread no longer than that when the member stops. */
    private static final long CLOSE_WAIT_MS = 250;
    private static final Reader[] NO_READERS = {};
    private static final Session[] NO_SESSIONS = {};

    /** An open session entitled to market data. */
    public record Session(long id, String responseChannel) { }

    /**
     * One reader's publication. It is an exclusive one because only that kind can be revoked, and an exclusive
     * publication takes one caller at a time: the publisher's thread offers, the thread of this class ends it.
     */
    private static final class Stream implements Reader {
        private final long sessionId;
        private final String endpoint;
        private final ExclusivePublication publication;

        private Stream(final long sessionId, final String endpoint, final ExclusivePublication publication) {
            this.sessionId = sessionId;
            this.endpoint = endpoint;
            this.publication = publication;
        }

        @Override
        public boolean isConnected() {
            return publication.isConnected();
        }

        @Override
        public synchronized boolean offer(final DirectBuffer buffer, final int offset, final int length) {
            return publication.offer(buffer, offset, length) > 0;
        }

        /**
         * End the stream and drop what the reader has not received. After a plain close the media driver still
         * delivers the backlog: to the next process on this address, beside and after the frames of its own stream.
         */
        private synchronized void end() {
            publication.revoke();
        }
    }

    private final MarketDataCounters counters = new MarketDataCounters();
    private final AtomicLong openFailures = new AtomicLong();
    private volatile Lead lead;
    private volatile Session[] sessions = NO_SESSIONS;
    private volatile Reader[] readers = NO_READERS;
    private volatile boolean closed;

    // Written before the thread starts.
    private String aeronDirectory;
    private long reserveBytes;
    // Test seam: package-private, never written by main code. The driver's directory can be a small one.
    LongSupplier freeBytes = () -> new File(aeronDirectory).getUsableSpace(); // 0 when it is not there
    private Thread thread;

    // The thread of this class only.
    private Aeron aeron;
    private final List<Stream> open = new ArrayList<>();
    // Sessions whose publication could not be opened, and those never to be tried again.
    private final Long2ObjectHashMap<Pause> pauses = new Long2ObjectHashMap<>();
    // The driver's directory has too little room: one pause for all sessions.
    private Pause noRoom;
    private final LongHashSet unusable = new LongHashSet();
    // A client that connects in a loop writes a bounded number of lines.
    private final LineBudget streamLines = new LineBudget();

    /**
     * Start opening publications in the media driver at {@code aeronDirectory}, while {@code reserveBytes} stay free
     * there ({@link #reserveBytes(boolean)}).
     */
    public void start(final String aeronDirectory, final long reserveBytes) {
        in(aeronDirectory, reserveBytes);
        thread = new Thread(this::run, "market-data-streams");
        thread.setDaemon(true);
        thread.start();
    }

    /** {@link #start} without its thread, for a test that calls {@link #reconcile} itself. */
    void in(final String aeronDirectory, final long reserveBytes) {
        this.aeronDirectory = java.util.Objects.requireNonNull(aeronDirectory, "aeronDirectory");
        this.reserveBytes = reserveBytes;
    }

    /** Service thread: this member leads {@code lead}, or null when it does not lead. */
    public void lead(final Lead lead) {
        this.lead = lead;
        LockSupport.unpark(thread);
    }

    /** Service thread: the open sessions entitled to market data, in the order they opened. */
    public void sessions(final Session[] sessions) {
        this.sessions = sessions;
        LockSupport.unpark(thread);
    }

    @Override
    public Lead lead() {
        return lead;
    }

    @Override
    public Reader[] readers() {
        return readers;
    }

    @Override
    public MarketDataCounters counters() {
        return counters;
    }

    /** Streams somebody receives now. */
    public int readersConnected() {
        int n = 0;
        for (final Reader reader : readers) {
            n += reader.isConnected() ? 1 : 0;
        }
        return n;
    }

    /** Attempts to open a publication that failed; a session whose channel has no usable address counts once. */
    public long openFailures() {
        return openFailures.get();
    }

    @Override
    public void close() {
        closed = true;
        lead = null;
        final Thread t = thread;
        if (t == null) {
            return;
        }
        LockSupport.unpark(t);
        try {
            t.join(CLOSE_WAIT_MS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        while (!closed) {
            try {
                reconcile(System.nanoTime());
            } catch (final Throwable failure) { // market data must never take the member down, nor stop for good
                failed("market data streams", failure);
                LockSupport.parkNanos(this, RETRY_NS);
            }
            LockSupport.parkNanos(this, RETRY_NS);
        }
        readers = NO_READERS;
        open.forEach(Stream::end);
        CloseHelper.quietCloseAll(aeron);
    }

    /** Make the open publications the wanted ones. */
    void reconcile(final long nowNs) {
        if (aeron != null && aeron.isClosed()) { // the driver or this client timed out
            open.clear();
            publish();
            aeron = null;
        }
        final Session[] wanted = lead == null ? NO_SESSIONS : sessions;
        final List<Stream> gone = new ArrayList<>();
        for (final Stream stream : open) {
            if (stream.publication.isClosed() || !isWanted(wanted, stream)) {
                gone.add(stream);
            }
        }
        if (!gone.isEmpty()) {
            open.removeAll(gone);
            publish(); // no publisher finds it any more
            for (final Stream stream : gone) {
                stream.end();
                streamLine("closed", stream.sessionId, nowNs);
            }
        }
        pauses.keySet().removeIf(id -> !contains(wanted, id));
        unusable.removeIfLong(id -> !contains(wanted, id));
        for (int i = 0; i < wanted.length && !closed; i++) {
            final Session session = wanted[i];
            if (!isOpen(session.id()) && !replaced(wanted, i) && mayTry(session.id(), nowNs)) {
                open(session, nowNs);
            }
        }
    }

    private void streamLine(final String what, final long sessionId, final long nowNs) {
        if (streamLines.take(nowNs, TimeUnit.MILLISECONDS.toNanos(LineBudget.WINDOW_MS))) {
            System.out.println("MARKET-DATA: " + what + " the stream of session " + sessionId + streamLines.leftOut());
        }
    }

    private void open(final Session session, final long nowNs) {
        final String endpoint = endpointOf(session.responseChannel());
        if (endpoint == null) {
            unusable.add(session.id());
            failed("session " + session.id() + " has no usable address in its response channel", null);
            return;
        }
        if (!hasRoom(nowNs)) {
            return;
        }
        try {
            if (aeron == null) {
                aeron = Aeron.connect(new Aeron.Context()
                        .aeronDirectoryName(aeronDirectory)
                        .clientName("match-market-data")
                        .errorHandler(t -> failed("Aeron client", t)));
            }
            open.add(new Stream(session.id(), endpoint, aeron.addExclusivePublication(channelTo(endpoint), STREAM_ID)));
            pauses.remove(session.id());
            publish();
            streamLine("opened", session.id(), nowNs);
        } catch (final RuntimeException failure) {
            final Pause before = pauses.get(session.id());
            pauses.put(session.id(), Pause.after(before, nowNs));
            if (before == null) {
                failed("stream of session " + session.id() + ", tried again after 1 s, then more and more seldom, at"
                        + " most every 60 s", failure);
            } else {
                openFailures.incrementAndGet();
            }
        }
    }

    /**
     * Whether the driver may be asked for one more publication. The publications that are open have their memory
     * already, so what is free has to hold the new one and the reserve.
     */
    private boolean hasRoom(final long nowNs) {
        if (noRoom != null && !noRoom.isOver(nowNs)) {
            return false;
        }
        final long free = freeBytes.getAsLong();
        final long needed = LOG_LENGTH + reserveBytes;
        if (free >= needed) {
            if (noRoom != null) {
                noRoom = null;
                System.out.println("MARKET-DATA: room again in " + aeronDirectory + " (" + free + " bytes free)");
            }
            return true;
        }
        openFailures.incrementAndGet();
        if (noRoom == null) {
            System.err.println("CRITICAL: no market data stream is opened: " + aeronDirectory + " has " + free
                    + " bytes free, one more stream needs " + needed + " (" + LOG_LENGTH + " and a reserve of "
                    + reserveBytes + " for the member itself). Orders go on; the open streams too. It is looked at"
                    + " again after 1 s, then more and more seldom, at most every 60 s");
        }
        noRoom = Pause.after(noRoom, nowNs);
        return false;
    }

    /** Not again before {@code untilNs}; {@code lengthNs} is how long that was. */
    private record Pause(long lengthNs, long untilNs) {
        static Pause after(final Pause before, final long nowNs) {
            final long length = before == null ? RETRY_NS : Math.min(2 * before.lengthNs, LONGEST_RETRY_NS);
            return new Pause(length, nowNs + length);
        }

        boolean isOver(final long nowNs) {
            return nowNs - untilNs >= 0;
        }
    }

    /**
     * What must stay free in the driver's directory after a stream was opened: room for the largest log the member
     * itself opens later, and for the files that are allocated as they are used. The member opens such logs while it
     * runs, one after the other: the snapshot's, the replay of the log to a member that catches up, the replay of the
     * settlement journal to a reader, the egress of a new session. Market data must not be what one of them has no
     * room for.
     */
    public static long reserveBytes(final boolean journal) {
        long term = Math.max(bytes("TRANSPORT_LOG_TERM_LENGTH", TransportConfig.logTermLength()),
                Math.max(bytes("TRANSPORT_SNAPSHOT_TERM_LENGTH", TransportConfig.snapshotTermLength()),
                        bytes("TRANSPORT_TERM_LENGTH", TransportConfig.termLength())));
        if (journal) {
            term = Math.max(term, bytes("TRANSPORT_JOURNAL_TERM_LENGTH", TransportConfig.journalTermLength()));
        }
        return logLength(term) + SPARSE_FILES_BYTES;
    }

    private static long bytes(final String name, final String size) {
        return SystemUtil.parseSize(name, size.trim());
    }

    private static long logLength(final long termLength) {
        return LogBufferDescriptor.PARTITION_COUNT * termLength + LogBufferDescriptor.LOG_META_DATA_LENGTH;
    }

    private void failed(final String what, final Throwable failure) {
        final long n = openFailures.incrementAndGet();
        if (n <= 10 || n % 1_000 == 0) {
            System.err.println("CRITICAL: market data stream not open: " + what
                    + (failure == null ? "" : ": " + failure) + " (failures=" + n + ")");
        }
    }

    private void publish() {
        readers = open.toArray(new Reader[0]);
    }

    /**
     * The channel of a publication: the address of the session's response channel and nothing else of it. A tag or
     * any other parameter a client put there would act on this member's media driver.
     */
    static String channelTo(final String endpoint) {
        return "aeron:udp?endpoint=" + endpoint + "|term-length=" + TERM_LENGTH + "|sparse=false|mtu=" + MTU_LENGTH
                + "|pub-wnd=" + WINDOW_LENGTH + "|alias=match-market-data";
    }

    /** The {@code host:port} of a UDP response channel, or null when there is none to send to. */
    static String endpointOf(final String responseChannel) {
        try {
            final ChannelUri uri = ChannelUri.parse(responseChannel);
            final String endpoint = uri.isUdp() ? uri.get(CommonContext.ENDPOINT_PARAM_NAME) : null;
            return endpoint == null || endpoint.isEmpty() || endpoint.endsWith(":0") ? null : endpoint;
        } catch (final RuntimeException malformed) {
            return null;
        }
    }

    /**
     * Whether a session after index {@code i} has the same address. The same process then came back, and its former
     * session has not timed out yet: two streams to one address would reach it as one stream sent twice.
     */
    private static boolean replaced(final Session[] sessions, final int i) {
        final String endpoint = endpointOf(sessions[i].responseChannel());
        for (int j = i + 1; j < sessions.length; j++) {
            if (endpoint != null && endpoint.equals(endpointOf(sessions[j].responseChannel()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWanted(final Session[] sessions, final Stream stream) {
        for (int i = 0; i < sessions.length; i++) {
            if (sessions[i].id() == stream.sessionId) {
                return !replaced(sessions, i);
            }
        }
        return false;
    }

    private boolean isOpen(final long sessionId) {
        for (final Stream stream : open) {
            if (stream.sessionId == sessionId) {
                return true;
            }
        }
        return false;
    }

    private boolean mayTry(final long sessionId, final long nowNs) {
        final Pause pause = pauses.get(sessionId);
        return !unusable.contains(sessionId) && (pause == null || pause.isOver(nowNs));
    }

    private static boolean contains(final Session[] sessions, final long sessionId) {
        for (final Session session : sessions) {
            if (session.id() == sessionId) {
                return true;
            }
        }
        return false;
    }
}

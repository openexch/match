// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.infrastructure.generated.JournalHeadDecoder;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import com.match.infrastructure.generated.MessageHeaderEncoder;
import com.match.infrastructure.generated.RequestJournalHeadEncoder;
import io.aeron.Publication;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.Header;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static com.match.infrastructure.persistence.MeSessionAuthorityTest.*;
import static org.junit.Assert.*;

/**
 * RequestJournalHead: a question of a FORWARDER or an ADMIN session through the log. The leader answers the session that asked with the
 * journal head at the question's own position; nothing else sees it and no state moves.
 */
public class JournalHeadRequestTest {

    static byte[] headRequest(final long checkTerm, final long checkTimeUs) {
        final UnsafeBuffer b = new UnsafeBuffer(new byte[64]);
        final RequestJournalHeadEncoder e = new RequestJournalHeadEncoder()
                .wrapAndApplyHeader(b, 0, new MessageHeaderEncoder()).checkTerm(checkTerm).checkTimeUs(checkTimeUs);
        return Arrays.copyOf(b.byteArray(), MessageHeaderEncoder.ENCODED_LENGTH + e.encodedLength());
    }

    /** {checkTerm, checkTimeUs, journalHead} of every JournalHead among {@code frames}. */
    static List<List<Long>> heads(final List<byte[]> frames) {
        final List<List<Long>> out = new ArrayList<>();
        for (final byte[] f : frames) {
            final UnsafeBuffer b = new UnsafeBuffer(f);
            final MessageHeaderDecoder h = new MessageHeaderDecoder().wrap(b, 0);
            if (h.templateId() == JournalHeadDecoder.TEMPLATE_ID) {
                assertEquals("order wire of behaviour 2", 15, h.version());
                assertEquals(MessageHeaderDecoder.ENCODED_LENGTH + JournalHeadDecoder.BLOCK_LENGTH, f.length);
                final JournalHeadDecoder d = new JournalHeadDecoder().wrapAndApplyHeader(b, 0, h);
                out.add(List.of(d.checkTerm(), d.checkTimeUs(), d.journalHead()));
            }
        }
        return out;
    }

    // ---- the demuxer ----

    @Test
    public void onlyAForwarderAndAnAdminMayAsk() {
        try (Replica r = new Replica()) {
            final List<List<Long>> asked = new ArrayList<>();
            r.demuxer.setJournalHeadRequestHandler((session, term, time) -> asked.add(List.of(session, term, time)));
            applyAs(r, ADMIN, new Entry(engineConfig(1, 2, G, 15, 1_000), 64L, 1_000L));
            final byte[] before = r.snapshot();
            long p = 192;
            for (final int other : new int[] {0, GATEWAY, 3, 5, 6, REPLICA, 8}) {
                assertTrue(applyAs(r, other, new Entry(headRequest(1, 2), p += 128, 1_000L)).isEmpty());
            }
            assertEquals(List.of(), asked);
            assertEquals(7, r.demuxer.unauthorizedRejectCount());
            assertTrue(applyAs(r, FORWARDER, new Entry(headRequest(7, 8), p += 128, 1_000L)).isEmpty());
            assertTrue(applyAs(r, ADMIN, new Entry(headRequest(17, 18), p += 128, 1_000L)).isEmpty());
            assertEquals("the asking session and its own words", List.of(List.of(9L, 7L, 8L), List.of(9L, 17L, 18L)),
                    asked);
            assertEquals("both were served", 7, r.demuxer.unauthorizedRejectCount());
            assertArrayEquals("no state moved", before, r.snapshot());
            assertEquals(0, r.demuxer.unknownTemplateDropCount());
        }
    }

    @Test
    public void anotherLayoutOfTheQuestionIsRefused() {
        try (Replica r = new Replica()) {
            final List<Long> asked = new ArrayList<>();
            r.demuxer.setJournalHeadRequestHandler((session, term, time) -> asked.add(term));
            final byte[] good = headRequest(1, 2);
            final byte[] shorter = Arrays.copyOf(good, good.length - 1);
            final byte[] longer = Arrays.copyOf(good, good.length + 1);
            final byte[] block = good.clone();
            new UnsafeBuffer(block).putShort(0, (short) (RequestJournalHeadEncoder.BLOCK_LENGTH - 8));
            long p = 64;
            for (final byte[] bad : List.of(shorter, longer, block, withHeaderVersion(good, 13),
                    withHeaderVersion(good, 16))) {
                applyAs(r, FORWARDER, new Entry(bad, p += 128, 1_000L));
            }
            assertEquals(List.of(), asked);
            applyAs(r, FORWARDER, new Entry(good, p += 128, 1_000L));
            assertEquals(List.of(1L), asked);
        }
    }

    // ---- the service ----

    /** A session, FORWARDER unless named, that takes every frame, but not the next {@code refuse} journal heads. */
    static final class Client implements io.aeron.cluster.service.ClientSession {
        final long id;
        final com.openexchange.cluster.auth.ClusterSessionClass sessionClass;
        final List<byte[]> offered = new ArrayList<>();
        int refuse;

        Client(final long id) {
            this(id, com.openexchange.cluster.auth.ClusterSessionClass.FORWARDER);
        }

        Client(final long id, final com.openexchange.cluster.auth.ClusterSessionClass sessionClass) {
            this.id = id;
            this.sessionClass = sessionClass;
        }

        public long id() { return id; }
        public int responseStreamId() { return 0; }
        public String responseChannel() { return "aeron:ipc"; }
        public byte[] encodedPrincipal() {
            return TestAuth.principal(sessionClass);
        }
        public void close() { }
        public boolean isClosing() { return false; }

        public long offer(final org.agrona.DirectBuffer buffer, final int offset, final int length) {
            final byte[] b = new byte[length];
            buffer.getBytes(offset, b);
            if (refuse > 0 && new UnsafeBuffer(b).getShort(2, java.nio.ByteOrder.LITTLE_ENDIAN)
                    == JournalHeadDecoder.TEMPLATE_ID) {
                refuse--;
                return Publication.BACK_PRESSURED;
            }
            offered.add(b);
            return 1;
        }

        public long offer(final io.aeron.DirectBufferVector[] vectors) { throw new UnsupportedOperationException(); }

        public long tryClaim(final int length, final io.aeron.logbuffer.BufferClaim claim) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class Node implements AutoCloseable {
        final MeStubCluster cluster = new MeStubCluster();
        final LaunchModeServices.Service svc = new LaunchModeServices.Service(true);
        final AppClusteredService s = svc.service;
        final Client asker = new Client(21);
        final Client other = new Client(22);

        Node(final Cluster.Role role) {
            cluster.role = role;
            s.onStart(cluster, null);
            s.onRoleChange(role);
            s.onNewLeadershipTermEvent(1, cluster.nextPosition(), cluster.time, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
            for (final Client c : List.of(asker, other)) {
                cluster.sessions.add(c);
                s.onSessionOpen(c, cluster.time);
            }
        }

        @Override
        public void close() {
            s.onTerminate(cluster);
        }

        Engine engine() {
            return svc.engine();
        }

        void send(final io.aeron.cluster.service.ClientSession session, final byte[] frame) {
            s.onSessionMessage(session, cluster.time, new UnsafeBuffer(frame), 0, frame.length,
                    header(cluster.nextPosition()));
        }

        void genesisAndOrders(final int orders) {
            send(TestAuth.session(5, com.openexchange.cluster.auth.ClusterSessionClass.ADMIN),
                    engineConfig(1, 2, G, 15, 1_000));
            for (int i = 0; i < orders; i++) {
                send(asker, create(100 + i, 0, 100, 0, 59_000, 1));
            }
            asker.offered.clear();
            other.offered.clear();
        }

        void flush() {
            s.onTimerEvent(s.currentFlushTimerId(), cluster.time);
        }

        byte[] state() {
            final org.agrona.ExpandableArrayBuffer b = new org.agrona.ExpandableArrayBuffer();
            final int length = SnapshotCodec.serialize(engine(), TimeUnit.MICROSECONDS, b);
            return Arrays.copyOf(b.byteArray(), length);
        }
    }

    static Header header(final long position) {
        final Header header = new Header(0, 16);
        final UnsafeBuffer b = new UnsafeBuffer(new byte[32]);
        b.putInt(io.aeron.protocol.DataHeaderFlyweight.TERM_OFFSET_FIELD_OFFSET, (int) position - 32);
        b.putInt(io.aeron.protocol.DataHeaderFlyweight.FRAME_LENGTH_FIELD_OFFSET, 32);
        header.buffer(b);
        header.offset(0);
        return header;
    }

    private final List<Node> nodes = new ArrayList<>();

    private Node node(final Cluster.Role role) {
        final Node n = new Node(role);
        nodes.add(n);
        return n;
    }

    @org.junit.After
    public void stop() {
        nodes.forEach(Node::close);
    }

    @Test
    public void theLeaderAnswersTheAskingSessionWithTheHeadAtTheQuestion() {
        final Node n = node(Cluster.Role.LEADER);
        n.genesisAndOrders(3);
        final long head = n.engine().meIdentity().nextJournalSeq() - 1;
        assertTrue("records were assigned", head >= 4);
        final byte[] before = n.state();
        n.send(n.asker, headRequest(41, 5_000_001));
        assertEquals(List.of(List.of(41L, 5_000_001L, head)), heads(n.asker.offered));
        assertEquals("nobody else", List.of(), heads(n.other.offered));
        assertArrayEquals("no state moved", before, n.state());

        n.send(n.asker, create(200, 0, 100, 0, 59_000, 1));
        n.send(n.asker, headRequest(42, 5_000_002));
        assertEquals("the next question sees the new record", List.of(42L, 5_000_002L, head + 1),
                heads(n.asker.offered).get(1));
    }

    /** The same log on a leader and on a follower, with an ADMIN's questions in it and without them: one state. */
    @Test
    public void anAdminIsAnsweredByTheLeaderAloneAndEveryMemberHoldsTheSameState() {
        final List<byte[]> states = new ArrayList<>();
        for (final Cluster.Role role : new Cluster.Role[] {Cluster.Role.LEADER, Cluster.Role.FOLLOWER}) {
            final Node n = node(role);
            final Client admin = new Client(23, com.openexchange.cluster.auth.ClusterSessionClass.ADMIN);
            n.cluster.sessions.add(admin);
            n.s.onSessionOpen(admin, n.cluster.time);
            n.genesisAndOrders(3);
            final long head = n.engine().meIdentity().journalHead();
            final byte[] before = n.state();
            n.send(admin, headRequest(51, 6_000_001));
            assertArrayEquals(role + ": no state moved", before, n.state());
            assertEquals("no journalSeq consumed", head, n.engine().meIdentity().journalHead());
            assertEquals(role == Cluster.Role.LEADER ? List.of(List.of(51L, 6_000_001L, head)) : List.of(),
                    heads(admin.offered));
            assertEquals("nobody else", List.of(), heads(n.asker.offered));
            n.send(n.asker, create(200, 0, 100, 0, 59_000, 1));
            states.add(n.state());
        }
        assertArrayEquals("leader == follower", states.get(0), states.get(1));
    }

    @Test
    public void beforeTheGenesisTheHeadIsZero() {
        final Node n = node(Cluster.Role.LEADER);
        n.send(n.asker, headRequest(1, 2));
        assertEquals(List.of(List.of(1L, 2L, 0L)), heads(n.asker.offered));
        assertTrue(n.engine().isVirgin());
    }

    /** A follower, and so a member in replay, says nothing, then or after it becomes the leader. */
    @Test
    public void aFollowerNeverAnswers() {
        final Node n = node(Cluster.Role.FOLLOWER);
        n.genesisAndOrders(2);
        n.send(n.asker, headRequest(1, 2));
        n.cluster.role = Cluster.Role.LEADER;
        n.s.onRoleChange(Cluster.Role.LEADER);
        n.s.onNewLeadershipTermEvent(2, n.cluster.nextPosition(), n.cluster.time, 0, 0, 7, TimeUnit.MICROSECONDS, 0);
        n.flush();
        assertEquals(List.of(), heads(n.asker.offered));
        n.send(n.asker, headRequest(3, 4));
        assertEquals("a question of its own term is answered", 1, heads(n.asker.offered).size());
    }

    /** An answer the session does not take waits, with the head of its own position, and goes out once. */
    @Test
    public void aRefusedOfferIsRepeatedWithTheHeadOfTheQuestion() {
        final Node n = node(Cluster.Role.LEADER);
        n.genesisAndOrders(2);
        final long head = n.engine().meIdentity().journalHead();
        n.asker.refuse = 2;
        n.send(n.asker, headRequest(1, 2)); // refused at the question and at the end of its entry
        assertEquals(List.of(), heads(n.asker.offered));
        n.send(n.other, create(300, 0, 100, 0, 59_000, 1));
        assertEquals("the head at the question, not the one now", List.of(List.of(1L, 2L, head)),
                heads(n.asker.offered));
        assertTrue(n.engine().meIdentity().journalHead() > head);
        n.flush();
        assertEquals("once", 1, heads(n.asker.offered).size());
    }

    @Test
    public void aWaitingAnswerEndsWithTheLeadershipOrTheSession() {
        for (final boolean demote : new boolean[] {true, false}) {
            final Node n = node(Cluster.Role.LEADER);
            n.genesisAndOrders(1);
            n.asker.refuse = 2;
            n.send(n.asker, headRequest(1, 2));
            if (demote) {
                n.cluster.role = Cluster.Role.FOLLOWER;
                n.s.onRoleChange(Cluster.Role.FOLLOWER);
                n.cluster.role = Cluster.Role.LEADER;
                n.s.onRoleChange(Cluster.Role.LEADER);
            } else {
                n.s.onSessionClose(n.asker, n.cluster.time, io.aeron.cluster.codecs.CloseReason.CLIENT_ACTION);
            }
            n.send(n.other, create(300, 0, 100, 0, 59_000, 1));
            assertEquals(demote ? "a former term's answer" : "a closed session", List.of(), heads(n.asker.offered));
        }
    }
}

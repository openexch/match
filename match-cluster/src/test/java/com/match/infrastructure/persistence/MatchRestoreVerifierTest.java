// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterPrincipal;
import com.openexchange.cluster.auth.ClusterSessionClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

import static com.match.infrastructure.persistence.BehaviourTwoLog.*;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static org.junit.Assert.*;

public class MatchRestoreVerifierTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    // Generate once on the writer build and pass identical files to each candidate reader.
    public static void main(String[] args) throws Exception {
        writeExport(Path.of(args[0]), args.length == 2 && args[1].equals("genesis"));
    }

    static void writeExport(Path dir, boolean genesis) throws Exception {
        writeExport(dir, genesis, appVersion(8, 0));
    }

    private static byte[] appVersion(int generation, int level) {
        return java.nio.ByteBuffer.allocate(4)
                .putInt(com.openexchange.cluster.MemberCompat.of(generation, level).appVersion()).array();
    }

    static void writeExport(Path dir, boolean genesis, byte[] term) throws Exception {
        try (Replica writer = new Replica()) {
            writer.apply(new Entry(engineConfig(1, 2, genesis ? 24301 : 42, 15, genesis ? 4096 : 50), 64, 1000));
            if (!genesis) writer.apply(new Entry(create(11, 0, 100, 0, 59000, 2), 192, 1001));
            Files.write(dir.resolve("snapshot.bin"), writer.snapshot());
            // a leader change after the snapshot: the term's position and its leader's member version are state
            writer.h.engine.onLeadershipTerm(384, com.openexchange.cluster.MemberCompat.of(8, 0));
            byte[] take = create(12, 0, 101, 1, 59000, 1);
            if (genesis) writer.h.engine.advanceLogTime(1003);
            else writer.apply(new Entry(take, 448, 1003));
            try (var out = new DataOutputStream(Files.newOutputStream(dir.resolve("replay.bin")))) {
                out.writeInt(0x4f455231);
                out.writeLong(genesis ? 64 : 192);
                out.writeLong(448);
                out.writeByte(2);
                out.writeInt(3);
                out.write(MessageDigest.getInstance("SHA-256").digest(writer.snapshot()));
                callback(out, 1, 320, 1002, ClusterPrincipal.anyUser(ClusterSessionClass.FORWARDER, 1).encode());
                callback(out, 5, 384, 1002, term);
                if (genesis) callback(out, 4, 448, 1003, new byte[0]);
                else callback(out, 3, 448, 1003, take);
            }
        }
    }

    private static void callback(DataOutputStream out, int kind, long position, long time, byte[] payload)
            throws IOException {
        out.writeByte(kind);
        out.writeLong(position);
        out.writeLong(time);
        out.writeLong(7);
        out.writeInt(payload.length);
        out.write(payload);
    }

    @Test public void replaysPartialFillAgainstRestoredMaker() throws Exception {
        Path dir = temp.newFolder().toPath();
        writeExport(dir, false);
        String json = MatchRestoreVerifier.verify(dir);
        assertTrue(json, json.contains("\"meEpoch\":42,\"journalSeq\":5,\"tradeId\":1,\"liveOrders\":1"));
    }

    @Test public void replaysDrainedGenesisCut() throws Exception {
        Path dir = temp.newFolder().toPath();
        writeExport(dir, true);
        String json = MatchRestoreVerifier.verify(dir);
        assertTrue(json, json.contains("\"meEpoch\":24301,\"journalSeq\":1,\"tradeId\":0,\"liveOrders\":0"));
    }

    /** A listing in the tail is applied by the offline reader as by the member that wrote the export. */
    @Test public void replaysAListing() throws Exception {
        final byte[] start;
        final byte[] live;
        final byte[] listing = addMarket(42, 1, 2, "NEW");
        final byte[] order = DurableLedgerV2Test.createOn(2, 11, 0, 100, 0, 59000, 2);
        try (Replica writer = new Replica()) {
            writer.apply(new Entry(engineConfig(1, 2, 42, 15, 50), 64, 1000));
            start = writer.snapshot();
            writer.apply(new Entry(listing, 192, 1001));
            writer.apply(new Entry(order, 320, 1002));
            live = writer.snapshot();
        }
        final MatchRestoreVerifier reader = reader(start);
        reader.onSessionOpen(1, 64, 1000, ClusterPrincipal.anyUser(ClusterSessionClass.ADMIN, 1).encode());
        reader.onSessionOpen(2, 64, 1000, ClusterPrincipal.anyUser(ClusterSessionClass.FORWARDER, 1).encode());
        reader.onSessionMessage(1, 192, 1001, new org.agrona.concurrent.UnsafeBuffer(listing), 0, listing.length);
        reader.onSessionMessage(2, 320, 1002, new org.agrona.concurrent.UnsafeBuffer(order), 0, order.length);
        assertArrayEquals(live, image(reader));
    }

    /** The leader's member version is part of the state: an export without it, or with another one, does not verify. */
    @Test public void aTermNeedsItsLeadersVersion() throws Exception {
        for (byte[] term : new byte[][]{new byte[0], new byte[3], new byte[8], appVersion(8, 1)}) {
            Path dir = temp.newFolder().toPath();
            writeExport(dir, false, term);
            assertThrows("term payload of " + term.length, Exception.class, () -> MatchRestoreVerifier.verify(dir));
        }
    }

    /** The same term event again, or an older one, changes nothing: on the reader that applied it and on a restored one. */
    @Test public void aRepeatedTermEventChangesNothing() throws Exception {
        final byte[] start;
        try (Replica writer = new Replica()) {
            writer.apply(new Entry(engineConfig(1, 2, 42, 15, 50), 64, 1000));
            start = writer.snapshot();
        }
        final int older = com.openexchange.cluster.MemberCompat.of(8, 0).appVersion();
        final int newer = com.openexchange.cluster.MemberCompat.of(8, 1).appVersion();
        final MatchRestoreVerifier live = reader(start);
        live.onNewLeadershipTermEvent(1, 192, 1001, java.util.concurrent.TimeUnit.MICROSECONDS, older);
        final byte[] first = image(live);
        live.onNewLeadershipTermEvent(2, 320, 1002, java.util.concurrent.TimeUnit.MICROSECONDS, newer);
        final byte[] held = image(live);
        assertFalse("the control: a new term is state", java.util.Arrays.equals(first, held));
        for (MatchRestoreVerifier engine : new MatchRestoreVerifier[]{live, reader(held)}) {
            engine.onNewLeadershipTermEvent(2, 320, 1002, java.util.concurrent.TimeUnit.MICROSECONDS, newer);
            assertArrayEquals("the same event", held, image(engine));
            engine.onNewLeadershipTermEvent(1, 192, 9_999, java.util.concurrent.TimeUnit.MICROSECONDS, older);
            assertArrayEquals("an older event", held, image(engine));
        }
    }

    private static MatchRestoreVerifier reader(byte[] image) {
        final MatchRestoreVerifier reader = new MatchRestoreVerifier();
        reader.clock = java.util.concurrent.TimeUnit.MICROSECONDS;
        reader.restore(new org.agrona.concurrent.UnsafeBuffer(image), image.length);
        return reader;
    }

    private static byte[] image(MatchRestoreVerifier reader) {
        final org.agrona.ExpandableArrayBuffer out = new org.agrona.ExpandableArrayBuffer();
        final int length = reader.serialize(out);
        return java.util.Arrays.copyOf(out.byteArray(), length);
    }

    @Test public void refusesInvalidExports() throws Exception {
        Path dir = temp.newFolder().toPath();
        writeExport(dir, false);
        Path replay = dir.resolve("replay.bin");
        byte[] original = Files.readAllBytes(replay);
        // Magic, target, clock, expected digest, callback kind, principal version, session id.
        for (int offset : new int[]{0, 19, 20, 25, 57, 86, 153}) {
            byte[] changed = original.clone();
            changed[offset] ^= 1;
            Files.write(replay, changed);
            assertThrows("offset " + offset, Exception.class, () -> MatchRestoreVerifier.verify(dir));
        }
        Files.write(replay, java.util.Arrays.copyOf(original, original.length - 1));
        assertThrows(IOException.class, () -> MatchRestoreVerifier.verify(dir));
        Files.write(replay, java.util.Arrays.copyOf(original, original.length + 1));
        assertThrows(IOException.class, () -> MatchRestoreVerifier.verify(dir));
        Files.write(replay, original);
        Path snapshot = dir.resolve("snapshot.bin");
        byte[] broken = Files.readAllBytes(snapshot);
        broken[24] ^= 1;
        Files.write(snapshot, broken);
        assertThrows(Exception.class, () -> MatchRestoreVerifier.verify(dir));
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.EngineConfigState;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The config status file writer on its own: the JSON it renders from a replicated config, the atomic replace, the
 * latest-value-wins hand-over, and a failing disk that is counted and changes nothing else.
 */
public class ConfigStatusWriterTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    /** Two markets handed in out of order (the config sorts them) and a genesis id above 2^53. */
    static EngineConfigState config(final long configVersion) {
        return EngineConfigState.of(configVersion, EngineConfigState.IMPL_ARRAY, 4096, 100, 0,
                new EngineConfigState.MarketDef[]{
                        new EngineConfigState.MarketDef(42, "ZZZ-USD", 1_000_000_000L, 2_000_000_000L, 1_000_000L),
                        new EngineConfigState.MarketDef(7, "AAA-USD", 500_000_000L, 1_500_000_000L, 500_000L)},
                2, 50_000, 0x1234_5678_9ABC_DEF1L, 13);
    }

    private static String withoutWrittenAt(final String json) {
        return json.replaceFirst("\"writtenAt\":[0-9]+,", "");
    }

    @Test
    public void rendersEveryReplicatedFieldByNameMarketsByIdAndLargeIntegersAsStrings() {
        final String json = new String(new ConfigStatusWriter.Status(2, "abc123", config(3), 1_700_000_000_000_000L,
                12_345L).toJson(1_765_000_000_000_000L), StandardCharsets.UTF_8);
        assertEquals("{\"format\":\"oe-config-status/1\",\"engine\":\"match\",\"member\":2,\"build\":\"abc123\","
                + "\"genesisId\":\"1311768467463790321\",\"configVersion\":3,\"appliedAt\":1700000000000000,"
                + "\"logPosition\":12345,\"writtenAt\":1765000000000000,\"impl\":\"array\",\"bookCapacity\":4096,"
                + "\"maxMatchesPerOrder\":100,\"maxOrdersPerLevel\":0,\"behaviorVersion\":2,"
                + "\"commandLedgerCapacity\":50000,\"maxWireVersion\":13,\"markets\":["
                + "{\"marketId\":7,\"symbol\":\"AAA-USD\",\"tickSize\":500000,\"minPrice\":500000000,"
                + "\"maxPrice\":1500000000},"
                + "{\"marketId\":42,\"symbol\":\"ZZZ-USD\",\"tickSize\":1000000,\"minPrice\":1000000000,"
                + "\"maxPrice\":2000000000}]}\n", json);
    }

    @Test
    public void aSnapshotLoadWritesNullForTheEntryItDoesNotCarry() {
        final String json = new String(new ConfigStatusWriter.Status(0, "b", config(1), null, null).toJson(1),
                StandardCharsets.UTF_8);
        assertTrue(json, json.contains("\"appliedAt\":null,\"logPosition\":null,"));
    }

    @Test
    public void escapesStringsAndKeepsTheFileAscii() {
        final String json = new String(new ConfigStatusWriter.Status(0, "a\"b\\cé\n", config(1), 1L, 2L)
                .toJson(1), StandardCharsets.UTF_8);
        assertTrue(json, json.contains("\"build\":\"a\\\"b\\\\c\\u00e9\\u000a\""));
    }

    @Test
    public void writesTheFileWithMode0644AndLeavesNoTmp() throws Exception {
        final Path dir = tmp.newFolder().toPath();
        final ConfigStatusWriter writer = new ConfigStatusWriter(dir, ConfigStatusWriter.ATOMIC_FILE);
        final ConfigStatusWriter.Status status = new ConfigStatusWriter.Status(1, "b", config(1), 10L, 20L);
        writer.submit(status);
        assertEquals(1, writer.doWork());
        final Path file = dir.resolve(ConfigStatusWriter.FILE_NAME);
        assertEquals(withoutWrittenAt(new String(status.toJson(0), StandardCharsets.UTF_8)),
                withoutWrittenAt(Files.readString(file)));
        assertFalse("no tmp left behind", Files.exists(dir.resolve(ConfigStatusWriter.TMP_NAME)));
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals(1, writer.writeCount());
        assertEquals(0, writer.failureCount());
        assertEquals("nothing pending", 0, writer.doWork());
    }

    /**
     * A reader that opened the previous file keeps reading it whole while the new one is written: the file is
     * replaced by a rename, never rewritten in place. A stale tmp from an interrupted write is overwritten.
     */
    @Test
    public void replacesTheFileAtomically() throws Exception {
        assertReplacedAtomically(ConfigStatusWriter.ATOMIC_FILE);
    }

    /** Control: an in-place write fails the same assertion, so the test above can catch a non-atomic writer. */
    @Test
    public void controlAnInPlaceWriteFailsTheAtomicReplaceTest() {
        final AssertionError failure = assertThrows(AssertionError.class, () -> assertReplacedAtomically(
                (dir, bytes) -> Files.write(dir.resolve(ConfigStatusWriter.FILE_NAME), bytes)));
        System.out.println("control failure: " + failure.getMessage());
    }

    private void assertReplacedAtomically(final ConfigStatusWriter.Sink sink) throws Exception {
        final Path dir = tmp.newFolder().toPath();
        final Path file = dir.resolve(ConfigStatusWriter.FILE_NAME);
        final ConfigStatusWriter writer = new ConfigStatusWriter(dir, sink);
        writer.submit(new ConfigStatusWriter.Status(0, "b", config(1), 10L, 20L));
        writer.doWork();
        final byte[] first = Files.readAllBytes(file);
        Files.write(dir.resolve(ConfigStatusWriter.TMP_NAME), "{\"partial".getBytes(StandardCharsets.UTF_8));
        try (FileChannel open = FileChannel.open(file, StandardOpenOption.READ)) {
            writer.submit(new ConfigStatusWriter.Status(0, "b", config(2), 30L, 40L));
            writer.doWork();
            final ByteBuffer seen = ByteBuffer.allocate(first.length + 4096);
            while (open.read(seen) > 0) {
                // read the open file to its end
            }
            assertEquals("a reader of the previous file still reads it whole",
                    new String(first, StandardCharsets.UTF_8),
                    new String(seen.array(), 0, seen.position(), StandardCharsets.UTF_8));
        }
        final String now = Files.readString(file);
        assertTrue(now, now.contains("\"configVersion\":2,") && now.endsWith("]}\n"));
    }

    @Test
    public void theLatestSubmittedValueWins() throws Exception {
        final Path dir = tmp.newFolder().toPath();
        final ConfigStatusWriter writer = new ConfigStatusWriter(dir, ConfigStatusWriter.ATOMIC_FILE);
        writer.submit(new ConfigStatusWriter.Status(0, "b", config(1), 10L, 20L));
        writer.submit(new ConfigStatusWriter.Status(0, "b", config(2), 30L, 40L));
        assertEquals(1, writer.doWork());
        assertEquals(0, writer.doWork());
        assertEquals(1, writer.writeCount());
        assertTrue(Files.readString(dir.resolve(ConfigStatusWriter.FILE_NAME)).contains("\"configVersion\":2,"));
    }

    /** A failing disk: counted, logged, nothing thrown to the submitter, and the next value is written as usual. */
    @Test
    public void aFailingWriteIsCountedAndTheNextOneIsWritten() throws Exception {
        final Path dir = tmp.newFolder().toPath();
        final AtomicInteger calls = new AtomicInteger();
        final ConfigStatusWriter writer = new ConfigStatusWriter(dir, (d, bytes) -> {
            if (calls.incrementAndGet() == 1) {
                throw new IOException("No space left on device (injected)");
            }
            ConfigStatusWriter.atomicWrite(d, bytes);
        });
        writer.submit(new ConfigStatusWriter.Status(0, "b", config(1), 10L, 20L));
        writer.doWork();
        assertEquals(1, writer.failureCount());
        assertEquals(0, writer.writeCount());
        assertTrue(writer.lastError(), writer.lastError().contains("injected"));
        assertFalse(Files.exists(dir.resolve(ConfigStatusWriter.FILE_NAME)));

        writer.submit(new ConfigStatusWriter.Status(0, "b", config(2), 30L, 40L));
        writer.doWork();
        assertEquals(1, writer.failureCount());
        assertEquals(1, writer.writeCount());
        assertTrue(Files.readString(dir.resolve(ConfigStatusWriter.FILE_NAME)).contains("\"configVersion\":2,"));
    }

    /** Even a sink that throws an Error stays on the writer thread. */
    @Test
    public void anErrorInTheSinkIsCountedToo() throws Exception {
        final ConfigStatusWriter writer = new ConfigStatusWriter(tmp.newFolder().toPath(), (d, bytes) -> {
            throw new OutOfMemoryError("injected");
        });
        writer.submit(new ConfigStatusWriter.Status(0, "b", config(1), 10L, 20L));
        writer.doWork();
        assertEquals(1, writer.failureCount());
    }

    /** 2^53 and above are strings (2^53 + 1 does not survive a double); 2^53 - 1 is a number. */
    @Test
    public void integersFromTwoToThe53AreStrings() {
        assertEquals("\"9007199254740992\"", genesisIdOf(1L << 53));
        assertEquals("9007199254740991", genesisIdOf((1L << 53) - 1));
    }

    private static String genesisIdOf(final long genesisId) {
        final EngineConfigState c = EngineConfigState.of(1, EngineConfigState.IMPL_ARRAY, 4096, 100, 0,
                config(1).markets, 2, 50_000, genesisId, 13);
        final String json = new String(new ConfigStatusWriter.Status(0, "b", c, 1L, 2L).toJson(1),
                StandardCharsets.UTF_8);
        final java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"genesisId\":(\"?[0-9]+\"?),")
                .matcher(json);
        assertTrue(json, m.find());
        return m.group(1);
    }

    /**
     * A write stuck on the disk never holds the caller of close: it returns after the bounded wait, counts the
     * failure and leaves the daemon thread behind.
     */
    @Test(timeout = 10_000)
    public void closeDoesNotWaitForAStuckWrite() throws Exception {
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final ConfigStatusWriter writer = new ConfigStatusWriter(tmp.newFolder().toPath(), (d, bytes) -> {
            entered.countDown();
            try {
                release.await();
            } catch (final InterruptedException e) {
                throw new IOException(e);
            }
        });
        writer.start();
        try {
            final Thread t = writerThread();
            assertTrue("the writer thread is a daemon", t.isDaemon());
            writer.submit(new ConfigStatusWriter.Status(0, "b", config(1), 10L, 20L));
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            final long start = System.nanoTime();
            writer.close();
            final long tookMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue("close returned after " + tookMs + " ms",
                    tookMs < ConfigStatusWriter.CLOSE_WAIT_MS + 2_000);
            assertEquals("the stuck writer is counted", 1, writer.failureCount());
            assertTrue("left behind, still stuck", t.isAlive());
        } finally {
            release.countDown();
        }
    }

    private static Thread writerThread() {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals("match-config-status-writer") && t.isAlive()) {
                return t;
            }
        }
        throw new AssertionError("no writer thread");
    }

    /** The writer's own thread writes what the service submits, and the last value is written at close. */
    @Test
    public void theWriterThreadWritesAndFlushesAtClose() throws Exception {
        final Path dir = tmp.newFolder().toPath();
        final Path file = dir.resolve(ConfigStatusWriter.FILE_NAME);
        try (ConfigStatusWriter writer = new ConfigStatusWriter(dir, ConfigStatusWriter.ATOMIC_FILE).start()) {
            writer.submit(new ConfigStatusWriter.Status(0, "b", config(1), 10L, 20L));
            final long deadline = System.currentTimeMillis() + 10_000;
            while (writer.writeCount() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(1, writer.writeCount());
            assertNull(writer.lastError());
            writer.submit(new ConfigStatusWriter.Status(0, "b", config(5), 10L, 20L));
        }
        assertTrue(Files.readString(file).contains("\"configVersion\":5,"));
    }
}

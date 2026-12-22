// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.archive.Archive;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The cluster backup's own archive takes control over IPC only: no UDP control channel, so no remote process can
 * purge, truncate or stop its recordings. Its own clients are in-process and reach it over the local control channel.
 */
public class BackupArchiveIpcOnlyTest {

    /** No helper falls back to a session without a key: each refuses, naming the missing setting. */
    @Test
    public void everyBackupContextRefusesMissingCredentials() {
        final String refused = "ME_AUTH_CREDENTIAL is required: the members admit no backup without a REPLICA key";
        assertEquals(refused, assertThrows(NullPointerException.class,
                () -> ClusterBackupApp.replicationClientContext(null)).getMessage());
        assertEquals(refused, assertThrows(NullPointerException.class, () -> ClusterBackupApp.backupArchiveContext(
                "unused", new File("unused"), "localhost", null)).getMessage());
        assertEquals(refused, assertThrows(NullPointerException.class, () -> ClusterBackupApp.backupContext("unused",
                new File("unused"), new AeronArchive.Context(), new AeronArchive.Context(), 1, "unused", "unused",
                "localhost", "unused", null, null)).getMessage());
    }

    @Test
    public void theBackupArchiveOpensNoNetworkControlChannelAndAnswersOverIpc() throws Exception {
        final Path dir = Files.createTempDirectory("backup-archive-ipc");
        final String aeronDir = new File(dir.toFile(), "driver").getAbsolutePath();
        MediaDriver driver = null;
        Archive archive = null;
        try {
            driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(aeronDir)
                    .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
            final Archive.Context ctx = ClusterBackupApp.backupArchiveContext(aeronDir,
                    new File(dir.toFile(), ClusterConfig.ARCHIVE_SUB_DIR), "localhost",
                    TestAuth.credentialsOf(ClusterSessionClass.REPLICA));
            assertFalse("no UDP control channel", ctx.controlChannelEnabled());
            archive = Archive.launch(ctx);
            assertFalse("the launched archive opened no UDP control channel",
                    archive.context().controlChannelEnabled());
            try (AeronArchive local = AeronArchive.connect(new AeronArchive.Context()
                    .aeronDirectoryName(aeronDir)
                    .controlRequestChannel(ctx.localControlChannel())
                    .controlRequestStreamId(ctx.localControlStreamId())
                    .controlResponseChannel(ctx.localControlChannel()))) {
                assertTrue("the in-process client is answered over IPC", local.archiveId() != 0
                        || local.controlSessionId() >= 0);
            }
        } finally {
            CloseHelper.quietCloseAll(archive, driver);
            IoUtil.delete(dir.toFile(), true);
        }
    }
}

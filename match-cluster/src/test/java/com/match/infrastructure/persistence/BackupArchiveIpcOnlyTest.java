// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The cluster backup's own archive takes control over IPC only: no UDP control channel, so no remote process can
 * purge, truncate or stop its recordings. Its own clients are in-process and reach it over the local control channel.
 */
public class BackupArchiveIpcOnlyTest {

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
                    new File(dir.toFile(), ClusterConfig.ARCHIVE_SUB_DIR), "localhost", null);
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

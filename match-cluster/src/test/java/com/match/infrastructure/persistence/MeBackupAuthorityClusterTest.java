// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClassAuthorisationService;
import com.openexchange.cluster.auth.ClusterCredentials;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterBackup;
import io.aeron.cluster.ClusterBackupEventsListener;
import io.aeron.cluster.ClusterMember;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.junit.Test;

import java.io.File;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.match.application.engine.BehaviourTwoHarness.G;
import static com.match.infrastructure.persistence.BehaviourTwoLog.engineConfig;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.create;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.order;
import static com.match.infrastructure.persistence.DurableLedgerV2Test.releaseFrame;
import static org.junit.Assert.*;

/**
 * REPLICA may do BackupQuery and nothing else. Three members plus an in-JVM {@link ClusterBackup}:
 * (a) no credential, then a REPLICA key id with
 * another secret: no response, rejected at the authenticator; (b) FORWARDER: authenticated, BackupQuery denied;
 * (c) REPLICA: responses and live-log progress; (d) an ingress client holding the REPLICA key sends templates
 * 7, 8, 9, 10 at behaviour 2 (8 pre-config): every frame refused on every member.
 */
public class MeBackupAuthorityClusterTest {

    private static final int PORT_BASE = 25_700;
    /** Session timeout 4 s + the kit's 1 s margin + 1 s slack. */
    private static final long WINDOW_GAP_MS = 6_000;

    /** Counts what the backup saw. */
    private static final class Events implements ClusterBackupEventsListener {
        final AtomicInteger queries = new AtomicInteger();
        final AtomicInteger responses = new AtomicInteger();
        final AtomicLong liveLogPosition = new AtomicLong(-1);
        final AtomicInteger failures = new AtomicInteger();

        public void onBackupQuery() { queries.incrementAndGet(); }
        public void onPossibleFailure(final Exception ex) {
            failures.incrementAndGet();
            System.out.println("[BACKUP] possible failure: " + ex);
        }

        public void onBackupResponse(final ClusterMember[] clusterMembers, final ClusterMember logSourceMember,
                                     final List<RecordingLog.Snapshot> snapshotsToRetrieve) {
            responses.incrementAndGet();
        }

        public void onUpdatedRecordingLog(final RecordingLog recordingLog,
                                          final List<RecordingLog.Snapshot> snapshotsRetrieved) { }

        public void onLiveLogProgress(final long recordingId, final long recordingPosCounterId, final long logPosition) {
            liveLogPosition.set(logPosition);
        }
    }

    /** A cluster backup in this JVM; null credentials send none at all. */
    private static final class Backup implements AutoCloseable {
        final Events events = new Events();
        final MediaDriver driver;
        final Archive archive;
        final ClusterBackup backup;
        final File dir;

        Backup(final MeClusterHarness h, final String name, final ClusterCredentials credentials, final int consensusPort) {
            this(h, name, credentials, consensusPort, TimeUnit.SECONDS.toNanos(1));
        }

        Backup(final MeClusterHarness h, final String name, final ClusterCredentials given, final int consensusPort,
               final long intervalNs) {
            // without a credential: the contexts take one, and the query is sent with none below
            final ClusterCredentials credentials = given == null
                    ? TestAuth.credentialsOf(ClusterSessionClass.REPLICA) : given;
            dir = new File(h.root, "backup-" + name);
            IoUtil.delete(dir, true);
            final String aeronDir = new File(dir, "driver").getAbsolutePath();
            driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(aeronDir)
                    .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true)
                    .mtuLength(8192)); // the harness members publish with an 8 KiB MTU
            // the backup's own archive: control over IPC only, and it replicates from the member's as a REPLICA reader
            final Archive.Context archiveContext = new Archive.Context()
                    .aeronDirectoryName(aeronDir)
                    .archiveDir(new File(dir, ClusterConfig.ARCHIVE_SUB_DIR))
                    .controlChannelEnabled(false)
                    .localControlChannel("aeron:ipc?term-length=1m")
                    .replicationChannel("aeron:udp?endpoint=localhost:0")
                    .archiveClientContext(new AeronArchive.Context()
                            .credentialsSupplier(credentials.archiveSupplier())
                            .controlResponseChannel("aeron:udp?endpoint=localhost:0"))
                    .recordingEventsEnabled(false)
                    .threadingMode(ArchiveThreadingMode.SHARED);
            archive = Archive.launch(archiveContext);
            final AeronArchive.Context local = new AeronArchive.Context()
                    .controlRequestChannel(archiveContext.localControlChannel())
                    .controlResponseChannel(archiveContext.localControlChannel())
                    .aeronDirectoryName(aeronDir);
            final AeronArchive.Context clusterArchive = new AeronArchive.Context()
                    .controlRequestChannel("aeron:udp?endpoint=localhost:"
                            + ClusterConfig.calculatePort(0, h.portBase, ClusterConfig.ARCHIVE_CONTROL_PORT_OFFSET))
                    .controlResponseChannel("aeron:udp?endpoint=localhost:0")
                    .aeronDirectoryName(aeronDir);
            final StringBuilder consensus = new StringBuilder();
            for (int i = 0; i < MeClusterHarness.MEMBERS; i++) {
                consensus.append(i == 0 ? "" : ",").append("localhost:")
                        .append(ClusterConfig.calculatePort(i, h.portBase, ClusterConfig.MEMBER_FACING_PORT_OFFSET));
            }
            final ClusterBackup.Context ctx = new ClusterBackup.Context()
                    .aeronDirectoryName(aeronDir)
                    .clusterDirectoryName(new File(dir, ClusterConfig.CLUSTER_SUB_DIR).getAbsolutePath())
                    .archiveContext(local)
                    .clusterArchiveContext(clusterArchive.credentialsSupplier(credentials.archiveSupplier()))
                    .clusterBackupIntervalNs(intervalNs)
                    .clusterConsensusEndpoints(consensus.toString())
                    .consensusChannel("aeron:udp?endpoint=localhost:" + consensusPort)
                    .catchupEndpoint("localhost:0")
                    .catchupChannel("aeron:udp?endpoint=localhost:0")
                    .sourceType(ClusterBackup.SourceType.LEADER)
                    .eventsListener(events)
                    .credentialsSupplier(credentials.backupSupplier())
                    .deleteDirOnStart(true);
            // A query answered by a follower resets the backup (SourceType.LEADER) for the cool-down, 30 s by
            // default; 1 s keeps the test inside its windows without changing what is judged.
            ctx.clusterBackupCoolDownIntervalNs(TimeUnit.SECONDS.toNanos(1));
            if (given == null) {
                ctx.credentialsSupplier(new io.aeron.security.NullCredentialsSupplier());
            }
            backup = ClusterBackup.launch(ctx.errorHandler(t -> System.out.println("[BACKUP] " + name + " error: " + t)));
        }

        @Override
        public void close() {
            CloseHelper.quietCloseAll(backup, archive, driver);
            IoUtil.delete(dir, true);
        }
    }

    /** The value of one unlabelled series in the member's /metrics body; fails when the series is absent. */
    private static long scraped(final MeClusterHarness.Member m, final String name) {
        for (final String line : m.service.renderMetrics().split("\n")) {
            if (line.startsWith(name + " ")) {
                return Long.parseLong(line.substring(name.length() + 1).trim());
            }
        }
        throw new AssertionError("member " + m.id + " /metrics has no " + name);
    }

    private static long sum(final MeClusterHarness h, final java.util.function.ToLongFunction<MeClusterHarness.Member> f) {
        long n = 0;
        for (MeClusterHarness.Member m : h.members) {
            if (m.live) {
                n += f.applyAsLong(m);
            }
        }
        return n;
    }

    @Test
    public void onlyReplicaMayQueryBackupsAndReplicaSendsNoIngress() throws Exception {
        try (MeClusterHarness h = new MeClusterHarness(PORT_BASE, "backup-authority")) {
            // A short session timeout keeps the phases of this test apart: each phase starts once the previous
            // phase's requests aged out, so the counters it reads are its own.
            h.sessionTimeoutMs = 4_000;
            h.startAll();
            h.awaitLeader(null, 30_000);
            try (AeronCluster idle = h.connect(ClusterSessionClass.ADMIN)) {
                // (a) no credential
                final long rejected0 = sum(h, m -> m.authRejected());
                try (Backup none = new Backup(h, "none", null, 26_701)) {
                    MeClusterHarness.await(idle, () -> false, 10_000);
                    assertEquals("(a) no backup response within 10 s", 0, none.events.responses.get());
                    System.out.println("[BACKUP] (a) re-queries=" + none.events.queries.get()
                            + " possibleFailures=" + none.events.failures.get());
                }
                assertTrue("(a) the authenticator rejected the credential-less query",
                        sum(h, m -> m.authRejected()) > rejected0);

                MeClusterHarness.await(idle, () -> false, WINDOW_GAP_MS); // (a)'s requests age out
                // the replica's key id and class with a secret the members do not hold
                final long rejected1 = sum(h, m -> m.authRejected());
                final long acceptedBefore = sum(h, m -> m.authAccepted());
                final ClusterCredentials wrong = ClusterCredentials.fromSpec(
                        TestAuth.credentialsOf(ClusterSessionClass.REPLICA).keyId() + ":REPLICA:" + "ab".repeat(32));
                try (Backup wrongSecret = new Backup(h, "wrong-secret", wrong, 26_704)) {
                    MeClusterHarness.await(idle, () -> false, 10_000);
                    assertEquals("(a) a wrong secret got a backup response", 0, wrongSecret.events.responses.get());
                }
                assertTrue("(a) the wrong secret's query was rejected", sum(h, m -> m.authRejected()) > rejected1);
                assertEquals("(a) the wrong secret was accepted", acceptedBefore, sum(h, m -> m.authAccepted()));

                MeClusterHarness.await(idle, () -> false, WINDOW_GAP_MS); // the wrong secret's requests age out
                // (b) FORWARDER: authenticated, BackupQuery denied by the class table
                final long accepted0 = sum(h, m -> m.authAccepted());
                final long denied0 = sum(h, m -> m.backupQueriesDenied());
                try (Backup forwarder = new Backup(h, "forwarder", TestAuth.credentialsOf(ClusterSessionClass.FORWARDER), 26_702)) {
                    MeClusterHarness.await(idle, () -> false, 10_000);
                    assertEquals("(b) no backup response within 10 s", 0, forwarder.events.responses.get());
                }
                assertTrue("(b) authenticated", sum(h, m -> m.authAccepted()) > accepted0);
                assertTrue("(b) BackupQuery denied",
                        sum(h, m -> m.backupQueriesDenied()) > denied0);
                // the service's /metrics carries the authority's counters, rendered outside the service
                assertTrue("(b) /metrics shows the denial and the accepted connect",
                        sum(h, m -> scraped(m, "match_backup_queries_denied_total")) > denied0
                                && sum(h, m -> scraped(m, "match_auth_sessions_accepted_total")) > accepted0);

                MeClusterHarness.await(idle, () -> false, WINDOW_GAP_MS); // (b)'s requests age out
                // (c) REPLICA: the working backup, with authentication on. One query answers it.
                try (Backup replica = new Backup(h, "replica", TestAuth.credentialsOf(ClusterSessionClass.REPLICA), 26_703,
                        TimeUnit.SECONDS.toNanos(30))) {
                    final boolean responded = MeClusterHarness.await(idle,
                            () -> replica.events.responses.get() > 0, 20_000);
                    System.out.println("[BACKUP] (c) responses=" + replica.events.responses.get()
                            + " granted=" + sum(h, m -> m.authorisationsGranted())
                            + " deniedBackup=" + sum(h, m -> m.backupQueriesDenied())
                            + " accepted=" + sum(h, m -> m.authAccepted())
                            + " rejected=" + sum(h, m -> m.authRejected()));
                    assertTrue("(c) backup response", responded);
                    final long p0 = replica.events.liveLogPosition.get();
                    assertTrue("(c) live-log recording progresses", MeClusterHarness.await(idle,
                            () -> replica.events.liveLogPosition.get() > Math.max(0, p0), 20_000));
                }
            }

            // (d) an ingress client holding the REPLICA key: pre-config 8; then at behaviour 2
            try (AeronCluster replica = h.connect(ClusterSessionClass.REPLICA);
                 AeronCluster admin = h.connect(ClusterSessionClass.ADMIN)) {
                assertTrue(MeClusterHarness.offer(replica, engineConfig(1, 2, G, 15, 1_000), 10_000) > 0);
                assertTrue("(d) pre-config template 8 refused on every member", awaitRefusedOnAll(h, replica, 1));
                assertEquals("(d) no config recorded", 0, h.engineConfigRecords.get());

                assertTrue(MeClusterHarness.offer(admin, engineConfig(1, 2, G, 15, 1_000), 10_000) > 0);
                assertTrue(MeClusterHarness.await(admin, () -> h.engineConfigRecords.get() >= MeClusterHarness.MEMBERS, 20_000));
                final int records = h.union.size();
                for (byte[] f : List.of(JournalHeadRequestTest.headRequest(3, 4), engineConfig(2, 2, G, 15, 2_000),
                        create(961, 0, 100, 0, 59_000, 1), releaseFrame(1, order(961)))) {
                    assertTrue(MeClusterHarness.offer(replica, f, 10_000) > 0);
                }
                assertTrue("(d) behaviour 2: templates 11, 8, 9, 10 refused on every member",
                        awaitRefusedOnAll(h, replica, 5));
                assertTrue(h.awaitQuiescence(admin, 10_000));
                assertEquals("(d) journals unchanged", records, h.union.size());
                assertEquals(0, h.unionMismatches.get());
                assertEquals(1, h.engineConfigRecords.get() / MeClusterHarness.MEMBERS);
            }
        }
    }

    private static boolean awaitRefusedOnAll(final MeClusterHarness h, final AeronCluster client, final long n) {
        return MeClusterHarness.await(client, () -> {
            for (MeClusterHarness.Member m : h.members) {
                if (m.live && m.unauthorized() < n) {
                    return false;
                }
            }
            return true;
        }, 20_000);
    }
}

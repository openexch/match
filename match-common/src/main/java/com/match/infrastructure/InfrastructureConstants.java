// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure;

/**
 * Centralized infrastructure configuration constants.
 * Groups related timing, port, and cluster configuration values.
 */
public final class InfrastructureConstants {
    private InfrastructureConstants() {}

    // ==================== CLUSTER TIMEOUTS (nanoseconds) ====================
    /** Session timeout - close stale sessions to allow reconnection (10s) */
    public static final long SESSION_TIMEOUT_NS = 10_000_000_000L;

    // ==================== SETTLEMENT JOURNAL ====================
    // The settlement journal is a per-node, disk-backed second Aeron archive: a recorded
    // publication carrying every trade + every terminal order status, written from the
    // deterministic service thread (me-journal-schema.xml, schema id=4). It is a
    // money-loss surface (consumers release residual holds off it) so it is designed to be
    // lossless by construction: separate stream/archive from the consensus log, so journal
    // durability is never entangled with cluster replication/snapshotting.
    /** Aeron stream id the settlement journal is recorded/replayed on. */
    public static final int SETTLEMENT_JOURNAL_STREAM_ID = 4001;
    /**
     * Aeron IPC channel the settlement journal is published on. The term length comes from
     * {@link TransportConfig#journalTermLength()}: every Archive replay of the recording maps a
     * 3-term publication on the recording host, so the term sizes the ME node's /dev/shm cost
     * per journal reader.
     */
    public static String settlementJournalChannel() {
        return "aeron:ipc?term-length=" + TransportConfig.journalTermLength();
    }
    /**
     * Port offset for the settlement journal's archive control channel, distinct from the
     * consensus archive's {@code ARCHIVE_CONTROL_PORT_OFFSET} (=1) so the two archives never
     * share a control port. Combined with the standard portBase + nodeId*100 scheme this
     * yields 9010/9110/9210 for nodes 0/1/2 on the default portBase 9000.
     */
    public static final int JOURNAL_ARCHIVE_CONTROL_PORT_OFFSET = 10;
    /**
     * Control stream ids for the journal archive, distinct from the consensus archive's
     * defaults (10/11): both archives are clients of the SAME media driver, and the
     * local-control IPC channel is shared driver-wide, so identical stream ids would collide.
     */
    public static final int JOURNAL_ARCHIVE_CONTROL_STREAM_ID = 4010;
    public static final int JOURNAL_ARCHIVE_LOCAL_CONTROL_STREAM_ID = 4011;
    /**
     * Response stream id of the journal archive's in-process (owner) clients, which talk to it over IPC on the
     * local control channel: distinct from Aeron's default response stream (20), which the member archive's own
     * in-process clients use on the same driver.
     */
    public static final int JOURNAL_ARCHIVE_OWNER_RESPONSE_STREAM_ID = 4012;
}

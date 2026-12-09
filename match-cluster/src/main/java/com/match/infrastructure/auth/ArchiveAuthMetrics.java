// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.auth;

import java.util.Objects;

/**
 * The /metrics text of a member's archive authorities, rendered outside the clustered service: ClusterConfig builds it
 * with the member archive's authority, the journal runtime adds the journal archive's when the journal is on, and the
 * service gets only {@link #render} as a {@code Supplier<String>}. The service never holds an authority (or the owner
 * credential behind it).
 */
public final class ArchiveAuthMetrics {

    private final ArchiveAuthority member;
    private volatile ArchiveAuthority journal;

    public ArchiveAuthMetrics(final ArchiveAuthority member) {
        this.member = Objects.requireNonNull(member, "member");
    }

    /** Wired at bootstrap with the journal archive's authority when the journal is on. */
    public void journal(final ArchiveAuthority authority) {
        this.journal = Objects.requireNonNull(authority, "authority");
    }

    /** The four counter series of both archives, labelled {@code archive}. */
    public String render() {
        return ArchiveAuthority.renderMetrics(member, journal);
    }
}

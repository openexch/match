// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

/**
 * Test-scope factory for a STANDALONE {@link MeIdentity} (a journal stamped without an engine).
 * {@link MeIdentity#restore} is package-private so that an engine's identity can only be bound
 * through {@link Engine#restoreIdentity} or the genesis.
 */
public final class MeIdentityTestAccess {

    private MeIdentityTestAccess() {
    }

    public static MeIdentity restored(final long meEpoch, final long nextJournalSeq, final long behaviorVersion) {
        final MeIdentity identity = new MeIdentity();
        identity.restore(meEpoch, nextJournalSeq, behaviorVersion);
        return identity;
    }
}

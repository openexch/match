// SPDX-License-Identifier: Apache-2.0
package com.match;

import com.match.infrastructure.persistence.ClusterConfig;

import java.util.List;
import java.util.Set;

/**
 * The settings {@code match-cluster.jar} reads under the prefixes it owns: the environment prefixes {@code MATCH_} and
 * {@code ME_} and the system property prefix {@code match.}. Any other name under them refuses the boot with exit 78
 * before a setting is read (the kit's {@code UnknownSettings}). Adding a setting under these prefixes means adding it
 * here; {@code MatchSettingNamesTest} scans the module sources and fails on a name it finds that is neither accepted
 * nor listed as a non-setting.
 *
 * <p>Names under other prefixes ({@code CLUSTER_}, {@code SETTLEMENT_JOURNAL_}, {@code TRANSPORT_}, the kit's and
 * Aeron's) are not judged here. The launch script's own {@code MATCH_JAR} never reaches the JVM: {@code match-launch}
 * unsets it.</p>
 */
public final class MatchSettingNames {

    /** The environment prefixes {@code match-cluster.jar} owns. */
    public static final List<String> ENV_PREFIXES = List.of("MATCH_", "ME_");
    /** The system property prefixes {@code match-cluster.jar} owns. */
    public static final List<String> PROPERTY_PREFIXES = List.of("match.");

    private MatchSettingNames() {
    }

    /** Every environment variable and system property under the prefixes that the member reads. */
    public static Set<String> accepted() {
        return Set.of(
                // the removed launch settings: read so that their own refusal names them
                ClusterConfig.ENGINE_FROM_CONFIG_ENV, ClusterConfig.ENGINE_FROM_CONFIG_PROP,
                ClusterConfig.ENGINE_IMPL_ENV, ClusterConfig.ENGINE_IMPL_PROP,
                ClusterConfig.BOOK_CAPACITY_ENV, ClusterConfig.BOOK_CAPACITY_PROP,
                "MATCH_EGRESS_DRAIN_MAX", "match.egress.drain.max", "match.egress.buffer.max",
                // the key table and the member's credential (MatchAuth.POLICY)
                "ME_AUTH_KEYS", "match.auth.keys", "ME_AUTH_CREDENTIAL", "match.auth.credential");
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.match;

import com.match.infrastructure.persistence.AeronCluster;

/**
 * The member's entry point. It takes no argument: every setting comes from the environment or a system property, so
 * an argument (a flag of an earlier build, a stray word) refuses the boot with exit 78. So does a {@code MATCH_*} or
 * {@code ME_*} environment variable or {@code match.*} system property the jar does not read
 * ({@link MatchSettingNames}). Both refusals come before any setting is read and before anything starts.
 */
public class Main {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            // the arguments themselves are not printed: one could be a misplaced secret
            System.err.println("FATAL: match-cluster.jar refused to start: it takes no argument, got " + args.length
                    + "; every setting is an environment variable or a system property");
            System.exit(com.openexchange.cluster.EngineLifecycle.EXIT_CONFIG);
        }
        com.openexchange.cluster.UnknownSettings.refuseUnknown("match-cluster.jar", MatchSettingNames.ENV_PREFIXES,
                MatchSettingNames.PROPERTY_PREFIXES, MatchSettingNames.accepted());
        new AeronCluster();
    }
}

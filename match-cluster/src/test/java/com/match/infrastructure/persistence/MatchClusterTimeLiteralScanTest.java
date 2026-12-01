// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.openexchange.cluster.testkit.ClusterTimeLiteralScan;
import com.openexchange.cluster.testkit.ClusterTimeLiteralScan.Finding;
import com.openexchange.cluster.testkit.ClusterTimeLiteralScan.Rule;
import org.junit.Test;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The build fails when a duration is mixed into cluster time without {@code ClusterTime} in the matching engine's
 * replicated packages: {@code application} (match-cluster) and {@code domain} (match-common). The scan is a regex
 * over the sources (literals that are multiples of 1000, {@code TimeUnit.} calls, {@code *_MS}-style constants next to
 * a cluster-time name); camelCase {@code *Ms} names are not caught, so sites outside its reach are converted by
 * reading (the service's flush interval binds through {@code ClusterTime}).
 */
public class MatchClusterTimeLiteralScanTest {

    private static final Path ALLOWLIST = Path.of("src", "test", "resources", "cluster-time-allowlist.txt");

    @Test
    public void theEnginesReplicatedPackagesAreClean() {
        ClusterTimeLiteralScan.assertClean(Path.of("src", "main", "java"), List.of("com/match/application"),
                ALLOWLIST);
    }

    @Test
    public void theDomainPackageIsClean() {
        ClusterTimeLiteralScan.assertClean(Path.of("..", "match-common", "src", "main", "java"),
                List.of("com/match/domain"), ALLOWLIST);
    }

    /** Control: a raw duration added to cluster time is reported by path and line; the converted one is not. */
    @Test
    public void controlARawDurationIsReportedByPathAndLine() {
        final List<Finding> found = ClusterTimeLiteralScan.scan(Path.of("src", "test", "resources", "cluster-time-scan"),
                List.of("MatchScanFixture.java"), EnumSet.allOf(Rule.class));
        assertEquals(found.toString(), 1, found.size());
        assertEquals("MatchScanFixture.java", found.get(0).path());
        assertEquals(4, found.get(0).line());
        assertEquals(Rule.LITERAL, found.get(0).rule());
        assertTrue(found.get(0).toString(), found.get(0).toString().startsWith("MatchScanFixture.java:4 LITERAL"));
    }

    /** Control of the control: with the literal rule off the same fixture passes, so the finding above is the rule's. */
    @Test
    public void controlWithTheLiteralRuleOffTheFixturePasses() {
        final List<Finding> found = ClusterTimeLiteralScan.scan(Path.of("src", "test", "resources", "cluster-time-scan"),
                List.of("MatchScanFixture.java"), EnumSet.of(Rule.TIME_UNIT, Rule.UNIT_CONSTANT));
        assertEquals(List.of(), found);
    }
}

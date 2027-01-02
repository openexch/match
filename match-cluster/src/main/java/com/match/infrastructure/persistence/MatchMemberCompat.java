// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.application.engine.BehaviorVersions;
import com.openexchange.cluster.MemberCompat;

/**
 * The matching engine's member version and capability manifest (S4). {@link #MEMBER_COMPAT} is the Aeron app version
 * every match member, and every process that replays the match log, carries; the kit's validator lets one generation
 * run levels N and N-1 together and stops any other member: exit 1 when
 * another member sent the version, 78 when it is in the member's own log or snapshot.
 *
 * <p><b>When to bump.</b> The level rises by exactly one in every release whose {@link #manifest()} changes
 * ({@code MemberCompatManifestTest} fails with "capability manifest changed without a level bump" otherwise; commit
 * {@code src/test/resources/compat/manifest-g<g>.<level>.txt} and keep the previous level's file). The generation
 * changes only with a clean genesis. Core and match levels are independent numbers.</p>
 */
public final class MatchMemberCompat {

    /**
     * g8.1 also runs behaviour 3, which lists up to 500 markets where behaviour 2 stops at 64. Until the switch is in the
     * log it does what a g8.0 member does, so the two share a cluster during a rolling update. Wire, journal and snapshot
     * layouts are unchanged.
     * g8.0 starts from a clean genesis. Order schema 15 only: a g7 member drops the order-schema 15 frames this build
     * applies, and the other way round, so the same order log can give other trades. Market data is no longer cluster
     * egress. A MARKET, IOC or FOK create applied after its time limit is refused (TOO_LATE), and AddMarket appends a
     * market to a running engine and writes record 6 of ME journal 3. Snapshot layout 6 and behaviour 2 are unchanged.
     * g7.0 starts from a clean genesis. Order schema 14 only: a g6 member applies an order-schema 13 frame that this
     * build drops, so the same order log can give other trades. The leader's member level (from the log's term events)
     * is replicated state and decides a behaviour switch; it is in snapshot layout 6, the only layout.
     * g6.0 starts from a clean genesis. The price of a MARKET create is the worst level the order may take, and 0 is
     * refused as invalid; a g5 member ignores that price and sweeps past it, so the same order log can give other trades
     * and terminals. Wire and snapshot layouts are unchanged.
     * g5.0 starts from a clean genesis. A limit price below the market's minimum is refused as out of range however low
     * it is; a g4 member computes its distance in 64 bits and can take such a price as inside the band, so the same order
     * log can give other trades and terminals. Wire and snapshot layouts are unchanged.
     * g4.0 starts from a clean genesis. The quote floor can change trade, terminal and book state for the
     * same order log. A g4 member must refuse earlier peers, log terms and snapshots. Wire layouts are unchanged.
     * g3.0: the ingress gate takes exactly one layout per version (root block, group entry and frame end exact; a
     * longer block or a trailing byte is refused). The gate runs where every member applies the log, so a g2 build,
     * which accepts a longer block and applies the command, and a g3 build, which refuses it, would apply the same log
     * differently: they can never share a cluster, and g3 starts from a clean genesis (a g3 member refuses a g2 peer,
     * log term or snapshot). Order schema 13 only, ME journal 2, cluster time in microseconds, behaviour 2 only and
     * snapshot layout 5, as g2.0. g2.0 was those at a clean genesis; g1.1 the first build after the S4 genesis.
     */
    public static final MemberCompat MEMBER_COMPAT = MemberCompat.of(8, BehaviorVersions.LEVEL);

    /** The lowest order-schema version this build decodes (the wire floor). */
    public static final int WIRE_FLOOR = SbeDemuxer.MIN_SUPPORTED_SCHEMA_VERSION;
    /** The highest order-schema version this build decodes (the wire top). */
    public static final int WIRE_TOP = BehaviorVersions.PRODUCTION.maxOrderWire();

    private MatchMemberCompat() {
    }

    /** The version this process runs: {@link #MEMBER_COMPAT} outside the process tests (the kit's test seam). */
    static MemberCompat current() {
        return MemberCompat.effective(MEMBER_COMPAT);
    }

    /** The behaviour versions this jar runs, ascending, from {@link BehaviorVersions#PRODUCTION}. */
    public static int[] behaviors() {
        return BehaviorVersions.PRODUCTION.behaviors();
    }

    /** The snapshot layout versions this build reads, ascending. */
    public static int[] layouts() {
        final var l = SnapshotCodec.LAYOUTS;
        return l.previous() == null ? new int[] {l.current().version()}
                : new int[] {l.previous().version(), l.current().version()};
    }

    /** The canonical capability manifest of this build. */
    public static MemberCompat.Manifest manifest() {
        return MemberCompat.Manifest.builder()
                .wire(WIRE_FLOOR, WIRE_TOP)
                .behaviors(behaviors())
                .layouts(SnapshotCodec.LAYOUTS)
                .journal("me-journal", com.match.infrastructure.mejournal.generated.MessageHeaderEncoder.SCHEMA_ID,
                        BehaviorVersions.PRODUCTION.newest().meJournal())
                .build();
    }

    /** The /health and /ready capability tokens for a member at {@code compat}. */
    public static MemberCompat.Capabilities capabilities(final MemberCompat compat, final String driver) {
        return new MemberCompat.Capabilities(compat, WIRE_FLOOR, WIRE_TOP, behaviors(), layouts(), driver);
    }
}

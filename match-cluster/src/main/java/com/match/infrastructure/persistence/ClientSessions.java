// SPDX-License-Identifier: Apache-2.0
/*
 * Copyright 2023 Adaptive Financial Consulting
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.match.infrastructure.persistence;

import com.openexchange.cluster.auth.ClusterPrincipal;
import com.openexchange.cluster.auth.ClusterSessionClass;
import io.aeron.cluster.service.ClientSession;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages client sessions within the cluster.
 * Thread-safe to allow MarketPublisher flush thread to check hasSubscribers().
 *
 * <p>Every session receives the market data. The settlement egress (order status, trade executions with both
 * parties, open-orders snapshots) carries user and order ids and goes only to the sessions whose authenticated class
 * consumes it: FORWARDER (the durable lane) and ADMIN (the open-orders reconciliation it may request). A GATEWAY
 * session (market data on an internet-facing host) and any other class never receive it. The class is read once,
 * here, from the principal Aeron hands with the session: at session open on every member and, after a restart, from
 * the container's own session snapshot before onStart, so the split holds on whichever member leads. The egress
 * path then reads a precomputed list and does no per-message lookup.</p>
 */
public class ClientSessions
{
    // CopyOnWriteArrayList is thread-safe for concurrent reads
    // Session add/remove is infrequent, so copy-on-write overhead is acceptable
    private final List<ClientSession> allSessions = new CopyOnWriteArrayList<>();
    private final List<ClientSession> settlementSessions = new CopyOnWriteArrayList<>();

    /**
     * Whether a session of {@code classCode} (a {@link ClusterSessionClass} code) receives the settlement egress.
     * An unknown or absent class receives nothing.
     */
    static boolean receivesSettlement(final int classCode)
    {
        return classCode == ClusterSessionClass.FORWARDER.code() || classCode == ClusterSessionClass.ADMIN.code();
    }

    /**
     * Adds a client session; its class is taken from its encoded principal.
     * @param session the session to add
     */
    public void addSession(final ClientSession session)
    {
        allSessions.add(session);
        if (receivesSettlement(ClusterPrincipal.classCodeOf(session.encodedPrincipal())))
        {
            settlementSessions.add(session);
        }
    }

    /**
     * Removes a client session
     * @param session the session to remove
     */
    public void removeSession(final ClientSession session)
    {
        allSessions.remove(session);
        settlementSessions.remove(session);
    }

    /**
     * Gets all client sessions known: the market data audience.
     * @return the list of client sessions
     */
    public List<ClientSession> getAllSessions()
    {
        return allSessions;
    }

    /**
     * The sessions entitled to the settlement egress (FORWARDER and ADMIN), a subset of {@link #getAllSessions()}.
     * @return the list of settlement sessions
     */
    public List<ClientSession> getSettlementSessions()
    {
        return settlementSessions;
    }
}

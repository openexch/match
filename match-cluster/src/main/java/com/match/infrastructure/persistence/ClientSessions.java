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
 * Thread-safe: the metrics endpoint reads the lists.
 *
 * <p>Market data goes to the sessions of the two classes that consume it, GATEWAY and FORWARDER, each on a stream of
 * its own. The class is read once, here, from the principal Aeron hands with the session: at session open on every
 * member and, after a restart, from the container's own session snapshot before onStart, so the same sessions are
 * entitled on whichever member leads.</p>
 */
public class ClientSessions
{
    // CopyOnWriteArrayList is thread-safe for concurrent reads
    // Session add/remove is infrequent, so copy-on-write overhead is acceptable
    private final List<ClientSession> allSessions = new CopyOnWriteArrayList<>();
    private final List<ClientSession> marketDataSessions = new CopyOnWriteArrayList<>();

    /** Whether a session of {@code classCode} gets a market data stream. Every other class gets none. */
    static boolean receivesMarketData(final int classCode)
    {
        return classCode == ClusterSessionClass.GATEWAY.code() || classCode == ClusterSessionClass.FORWARDER.code();
    }

    /**
     * Adds a client session; its class is taken from its encoded principal.
     * @param session the session to add
     */
    public void addSession(final ClientSession session)
    {
        allSessions.add(session);
        final int classCode = ClusterPrincipal.classCodeOf(session.encodedPrincipal());
        if (receivesMarketData(classCode))
        {
            marketDataSessions.add(session);
        }
    }

    /**
     * Removes a client session
     * @param session the session to remove
     */
    public void removeSession(final ClientSession session)
    {
        allSessions.remove(session);
        marketDataSessions.remove(session);
    }

    /**
     * Gets all client sessions known.
     * @return the list of client sessions
     */
    public List<ClientSession> getAllSessions()
    {
        return allSessions;
    }

    /**
     * The sessions entitled to a market data stream (GATEWAY and FORWARDER), in the order they opened.
     * @return the list of market data sessions
     */
    public List<ClientSession> getMarketDataSessions()
    {
        return marketDataSessions;
    }
}

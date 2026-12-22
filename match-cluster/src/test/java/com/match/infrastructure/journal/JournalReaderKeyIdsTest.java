// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.journal;

import com.match.infrastructure.persistence.ClusterConfig;
import com.match.infrastructure.persistence.TestAuth;
import com.openexchange.cluster.auth.AuthKeyTable;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * SETTLEMENT_JOURNAL_READER_KEY_IDS names GATEWAY keys only. A REPLICA key id (a member's own peer key, which must
 * never read the money journal as a reader) is a refused setting: {@link ClusterConfig.SettingRefusedException}, which
 * the member turns into exit 78 before anything is created. So is an unknown id, a malformed entry or no value.
 */
public class JournalReaderKeyIdsTest {

    private static final AuthKeyTable KEYS = TestAuth.keyTable();

    @Test
    public void aReplicaKeyIdIsARefusedSetting() {
        for (final String value : new String[] {"7", "1,7", "7,1"}) {
            final ClusterConfig.SettingRefusedException e = assertThrows(value,
                    ClusterConfig.SettingRefusedException.class, () -> SettlementJournalRuntime.readerKeyIds(value, KEYS));
            assertEquals(value, "SETTLEMENT_JOURNAL_READER_KEY_IDS names key id 7 of class REPLICA; a journal reader key"
                    + " is of class GATEWAY", e.getMessage());
        }
    }

    @Test
    public void unknownMalformedAndMissingAreRefusedSettingsToo() {
        for (final String value : new String[] {"9", "1,x", "", " ", null}) {
            assertThrows(String.valueOf(value), ClusterConfig.SettingRefusedException.class,
                    () -> SettlementJournalRuntime.readerKeyIds(value, KEYS));
        }
    }

    @Test
    public void namedGatewayKeysAreAccepted() {
        assertArrayEquals(new int[] {1, 3}, SettlementJournalRuntime.readerKeyIds("1, 3", KEYS));
    }

    @Test
    public void bridgeKeyIdsAreReaderKeyIdsNamedOnce() {
        final int[] readers = {1, 3};
        assertArrayEquals(new int[] {3}, SettlementJournalRuntime.bridgeKeyIds(" 3", readers));
        assertArrayEquals(new int[] {3, 1}, SettlementJournalRuntime.bridgeKeyIds("3,1", readers));
        final String[][] refused = {
            {null, "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS is required"},
            {" ", "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS is required"},
            {"1,", "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS entry 2 ('') is not a key id"},
            {"1,x", "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS entry 2 ('x') is not a key id"},
            {"1,7", "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS names key id 7, which is not in"
                    + " SETTLEMENT_JOURNAL_READER_KEY_IDS"},
            {"1,3,1", "SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS names key id 1 twice"},
        };
        for (final String[] row : refused) {
            final String message = assertThrows(String.valueOf(row[0]), ClusterConfig.SettingRefusedException.class,
                    () -> SettlementJournalRuntime.bridgeKeyIds(row[0], readers)).getMessage();
            assertEquals(row[1], message.substring(0, Math.min(message.length(), row[1].length())));
        }
    }
}

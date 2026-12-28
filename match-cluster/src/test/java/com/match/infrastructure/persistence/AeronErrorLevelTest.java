// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import io.aeron.archive.client.ArchiveEvent;
import io.aeron.archive.client.ArchiveException;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The level of the line an Aeron error gets: what Aeron calls a warning is one, everything else is an error. */
public class AeronErrorLevelTest {

    private static String logged(final Throwable t) {
        final PrintStream out = System.out;
        final PrintStream err = System.err;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final PrintStream both = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        System.setOut(both);
        System.setErr(both);
        try {
            AeronCluster.errorLog().onError(7, t);
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    public void aWarningOfAeronIsLoggedAtWarn() {
        final String line = logged(new ArchiveEvent("controlSessionId=1 terminated: 100% idle"));
        assertTrue(line, line.contains("[WARN ] AeronCluster - Aeron error #7: "));
        assertTrue(line, line.contains("WARN - controlSessionId=1 terminated: 100% idle"));
        assertFalse(line, line.contains("[ERROR]"));
    }

    @Test
    public void everyOtherErrorIsLoggedAtError() {
        final String archive = logged(new ArchiveException("could not write"));
        assertTrue(archive, archive.contains("[ERROR] AeronCluster - Aeron error #7: "));
        final String other = logged(new IllegalStateException("broken"));
        assertTrue(other, other.contains("[ERROR] AeronCluster - Aeron error #7: "));
    }
}

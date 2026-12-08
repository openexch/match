// SPDX-License-Identifier: Apache-2.0
package com.match;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;

/** The surefire configuration and {@link KitTestSettings} carry the same kit settings, so in-JVM and child agree. */
public class KitTestSettingsTest {

    @Test
    public void theSurefirePropertiesAreTheFixture() {
        for (final Map.Entry<String, String> e : KitTestSettings.properties().entrySet()) {
            assertEquals("-D" + e.getKey() + " from the surefire configuration", e.getValue(),
                    System.getProperty(e.getKey()));
        }
    }
}

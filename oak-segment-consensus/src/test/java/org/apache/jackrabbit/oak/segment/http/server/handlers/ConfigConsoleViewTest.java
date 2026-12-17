/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.jackrabbit.oak.segment.http.server.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.config.RuntimeUiTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.TokenAuthTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.junit.Test;

public class ConfigConsoleViewTest {

    @Test
    public void listsEveryPidWithItsPropertiesAndChangedCount() {
        ValidatorConfiguration config = ValidatorConfiguration.of(Map.of(
            RuntimeUiTuningConfig.class, Map.of("browser.ui.enabled", false)));

        Map<String, String> tokens = new ConfigConsoleView(config).tokens();

        String rows = tokens.get("{{CONFIG_ROWS}}");
        assertEquals(ValidatorConfiguration.TYPES.size(), count(rows, "class=\"config-row "));
        for (Class<?> type : ValidatorConfiguration.TYPES) {
            assertTrue(type.getName(), rows.contains("<span class=\"symName\">" + type.getName() + "</span>"));
        }
        assertTrue(rows.contains("<span class=\"flag source-file\">file</span><span class=\"flag changed\">"));
        assertTrue(rows.contains("<td class=\"num hl\">1</td>"));
        assertTrue(tokens.get("{{CONFIG_STATLINE}}").contains("1 changed from default"));
        assertTrue(tokens.get("{{CONFIG_DIR_STATLINE}}").contains("every property is at its default"));
        assertTrue(tokens.get("{{JVM_ROWS}}").contains("JVM arguments"));
    }

    @Test
    public void neverRendersCredentials() {
        ValidatorConfiguration config = ValidatorConfiguration.of(Map.of(
            TokenAuthTuningConfig.class, Map.of("auth.token", "s3cr3t-token-value")));

        String rows = new ConfigConsoleView(config).tokens().get("{{CONFIG_ROWS}}");

        assertFalse(rows.contains("s3cr3t-token-value"));
        assertTrue(rows.contains("set (not shown)"));
    }

    @Test
    public void escapesValues() {
        ValidatorConfiguration config = ValidatorConfiguration.of(Map.of(
            RuntimeUiTuningConfig.class, Map.of("external.dashboard.url", "<script>alert('x')</script>")));

        String rows = new ConfigConsoleView(config).tokens().get("{{CONFIG_ROWS}}");

        assertFalse(rows.contains("<script>"));
        assertTrue(rows.contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;"));
    }

    @Test
    public void formatsListsAsCommaSeparatedValues() {
        assertEquals("TLSv1.2, TLSv1.3", ConfigConsoleView.format(new String[] {"TLSv1.2", "TLSv1.3"}));
        assertEquals("7", ConfigConsoleView.format(7));
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
            count++;
        }
        return count;
    }
}

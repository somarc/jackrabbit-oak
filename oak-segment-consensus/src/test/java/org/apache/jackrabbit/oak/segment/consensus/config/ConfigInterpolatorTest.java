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
package org.apache.jackrabbit.oak.segment.consensus.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ConfigInterpolatorTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final ConfigInterpolator env = new ConfigInterpolator(Map.of("HOST", "a.example", "PORT", "8090")::get, null);

    @Test
    public void leavesPlainValuesAlone() {
        ConfigInterpolator.Result result = env.interpolate("plain $ [env:HOST] value");

        assertEquals("plain $ [env:HOST] value", result.value());
        assertTrue(result.references().isEmpty());
    }

    @Test
    public void replacesEnvironmentVariablesInsideText() {
        ConfigInterpolator.Result result = env.interpolate("http://$[env:HOST]:$[env:PORT]/");

        assertEquals("http://a.example:8090/", result.value());
        assertEquals(EnumSet.of(ConfigInterpolator.Reference.ENV), result.references());
    }

    @Test
    public void usesTheDefaultOnlyWhenTheVariableIsMissing() {
        assertEquals("a.example", env.interpolate("$[env:HOST;default=b.example]").value());
        assertEquals("b.example", env.interpolate("$[env:MISSING;default=b.example]").value());
        assertEquals("", env.interpolate("$[env:MISSING;default=]").value());
        assertEquals("8090", env.interpolate("$[env:PORT;type=Integer]").value());
    }

    @Test
    public void failsOnAMissingVariableWithoutDefault() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> env.interpolate("$[env:OAK_VALIDATOR_AUTH_TOKEN]"));

        assertTrue(e.getMessage(), e.getMessage().contains("OAK_VALIDATOR_AUTH_TOKEN"));
    }

    @Test
    public void failsOnAnUnknownDirective() {
        assertThrows(IllegalArgumentException.class, () -> env.interpolate("$[env:HOST;delimiter=,]"));
    }

    @Test
    public void readsSecretsWithoutTheirTrailingNewline() throws Exception {
        Path secrets = folder.newFolder("secrets").toPath();
        Files.writeString(secrets.resolve("token"), "s3cr3t\n", StandardCharsets.UTF_8);
        Files.writeString(secrets.resolve("crlf"), "line\r\n", StandardCharsets.UTF_8);
        ConfigInterpolator interpolator = new ConfigInterpolator(Map.<String, String>of()::get, secrets);

        ConfigInterpolator.Result result = interpolator.interpolate("$[secret:token]");

        assertEquals("s3cr3t", result.value());
        assertEquals(Set.of(ConfigInterpolator.Reference.SECRET), result.references());
        assertEquals("line", interpolator.interpolate("$[secret:crlf]").value());
        assertEquals("none", interpolator.interpolate("$[secret:missing;default=none]").value());
        assertThrows(IllegalArgumentException.class, () -> interpolator.interpolate("$[secret:missing]"));
    }

    @Test
    public void refusesSecretNamesOutsideTheDirectory() throws Exception {
        ConfigInterpolator interpolator = new ConfigInterpolator(Map.<String, String>of()::get,
            folder.newFolder("secrets").toPath());

        assertThrows(IllegalArgumentException.class, () -> interpolator.interpolate("$[secret:../passwd]"));
        assertThrows(IllegalArgumentException.class, () -> interpolator.interpolate("$[secret:..]"));
    }

    @Test
    public void secretsNeedADirectory() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> env.interpolate("$[secret:token]"));

        assertTrue(e.getMessage(), e.getMessage().contains("--secrets"));
    }
}

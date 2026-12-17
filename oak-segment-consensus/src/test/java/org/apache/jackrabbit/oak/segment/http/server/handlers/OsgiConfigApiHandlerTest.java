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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.TokenAuthTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class OsgiConfigApiHandlerTest {

    private static final String TOKEN = "s3cr3t-token-value";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void servesEveryPidAsJson() throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        StringWriter body = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        new OsgiConfigApiHandler(ValidatorConfiguration::defaults).handleConfig(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        verify(response).setContentType("application/json; charset=UTF-8");
        String json = body.toString();
        assertTrue(json.contains("\"contractVersion\":\"config.v1\""));
        for (Class<?> type : ValidatorConfiguration.TYPES) {
            assertTrue(type.getName(), json.contains("\"pid\":\"" + type.getName() + "\""));
        }
    }

    @Test
    public void defaultsAreReportedAsDefaultAndUnchanged() {
        Map<String, Object> payload = new OsgiConfigApiHandler(ValidatorConfiguration::defaults).buildPayload();

        assertNull(payload.get("directory"));
        assertEquals("restart", payload.get("appliesOn"));
        for (Map<String, Object> pid : pids(payload)) {
            assertNull(pid.get("file"));
            assertEquals(0L, pid.get("changed"));
            for (Map<String, Object> attribute : attributes(pid)) {
                assertEquals(String.valueOf(attribute.get("id")), "default", attribute.get("source"));
                assertEquals(String.valueOf(attribute.get("id")), false, attribute.get("changed"));
            }
        }
    }

    @Test
    public void reportsFileAndEnvironmentSourcesAndChangedValues() throws Exception {
        write(AeronClusterConfig.class, "{\"nodeId\": 2, \"selfUrl\": \"$[env:SELF_URL]\", \"peerUrls\": [\"http://b:8090\"]}");
        ValidatorConfiguration loaded = ValidatorConfiguration.load(folder.getRoot().toPath(), true,
            Map.of("SELF_URL", "http://a:8090")::get, null);

        Map<String, Object> payload = new OsgiConfigApiHandler(() -> loaded).buildPayload();

        assertEquals(folder.getRoot().toPath().toString(), payload.get("directory"));
        Map<String, Object> aeron = pid(payload, AeronClusterConfig.class);
        assertTrue(String.valueOf(aeron.get("file")).endsWith(AeronClusterConfig.class.getName() + ".cfg.json"));
        assertEquals(3L, aeron.get("changed"));
        Map<String, Object> nodeId = attribute(aeron, "nodeId");
        assertEquals("Integer", nodeId.get("type"));
        assertEquals(0, nodeId.get("default"));
        assertEquals(2, nodeId.get("value"));
        assertEquals("file", nodeId.get("source"));
        assertEquals(true, nodeId.get("changed"));
        Map<String, Object> selfUrl = attribute(aeron, "selfUrl");
        assertEquals("http://a:8090", selfUrl.get("value"));
        assertEquals("env", selfUrl.get("source"));
        assertEquals("String[]", attribute(aeron, "peerUrls").get("type"));
        assertEquals("default", attribute(aeron, "basePort").get("source"));
    }

    @Test
    public void credentialsReportOnlyWhetherTheyAreSet() throws Exception {
        write(TokenAuthTuningConfig.class, "{\"auth.token\": \"$[env:TOKEN]\"}");
        ValidatorConfiguration loaded = ValidatorConfiguration.load(folder.getRoot().toPath(), true,
            Map.of("TOKEN", TOKEN)::get, null);

        Map<String, Object> payload = new OsgiConfigApiHandler(() -> loaded).buildPayload();

        Map<String, Object> token = attribute(pid(payload, TokenAuthTuningConfig.class), "auth.token");
        assertFalse(token.containsKey("value"));
        assertEquals(true, token.get("configured"));
        assertEquals("env", token.get("source"));
        assertEquals(true, token.get("changed"));
        assertEquals(false, attribute(pid(payload, TokenAuthTuningConfig.class), "auth.required").containsKey("configured"));
        assertFalse(JsonOutputUtil.toJson(payload).contains(TOKEN));
    }

    @Test
    public void attributesFollowTheirDeclarationOrder() {
        Map<String, Object> aeron = pid(new OsgiConfigApiHandler(ValidatorConfiguration::defaults).buildPayload(),
            AeronClusterConfig.class);

        List<Map<String, Object>> attributes = attributes(aeron);
        assertEquals("enabled", attributes.get(0).get("id"));
        assertEquals("nodeId", attributes.get(1).get("id"));
        assertEquals("Oak Chain - Aeron Cluster", aeron.get("name"));
        assertEquals("Enabled", attributes.get(0).get("name"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void jvmSectionListsLibrarySettingsAndRedactsCredentials() {
        Properties properties = new Properties();
        properties.setProperty("aeron.dir", "/tmp/aeron");
        properties.setProperty("oak.log.dir", "/tmp/logs");
        properties.setProperty("user.name", "someone");
        properties.setProperty("oak.validator.auth.token", TOKEN);

        Map<String, Object> jvm = OsgiConfigApiHandler.jvm(properties,
            List.of("-Xmx2g", "-Daeron.dir=/tmp/aeron", "-Dsome.password=" + TOKEN));

        Map<String, Object> listed = (Map<String, Object>) jvm.get("properties");
        assertEquals("/tmp/aeron", listed.get("aeron.dir"));
        assertEquals("/tmp/logs", listed.get("oak.log.dir"));
        assertFalse(listed.containsKey("user.name"));
        assertEquals("(redacted)", listed.get("oak.validator.auth.token"));
        assertEquals(List.of("-Xmx2g", "-Daeron.dir=/tmp/aeron", "-Dsome.password=(redacted)"), jvm.get("inputArguments"));
    }

    private void write(Class<?> type, String json) throws Exception {
        Path file = folder.getRoot().toPath().resolve(type.getName() + ValidatorConfiguration.FILE_SUFFIX);
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> pids(Map<String, Object> payload) {
        return (List<Map<String, Object>>) payload.get("pids");
    }

    private static Map<String, Object> pid(Map<String, Object> payload, Class<?> type) {
        return pids(payload).stream().filter(p -> type.getName().equals(p.get("pid"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> attributes(Map<String, Object> pid) {
        return (List<Map<String, Object>>) pid.get("attributes");
    }

    private static Map<String, Object> attribute(Map<String, Object> pid, String id) {
        return attributes(pid).stream().filter(a -> id.equals(a.get("id"))).findFirst().orElseThrow();
    }
}

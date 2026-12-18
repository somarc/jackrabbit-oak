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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcTuningConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ValidatorConfigurationTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Rule
    public final ValidatorConfigurationRule rule = new ValidatorConfigurationRule();

    @Test
    public void defaultsCoverEveryPid() {
        ValidatorConfiguration defaults = ValidatorConfiguration.defaults();

        assertEquals(ValidatorConfiguration.TYPES.size(), defaults.pids().size());
        for (Class<? extends Annotation> type : ValidatorConfiguration.TYPES) {
            assertNotNull(defaults.get(type));
            ValidatorConfiguration.Pid pid = defaults.pidOf(type);
            assertEquals(type.getName(), pid.pid());
            assertNull(pid.file());
            assertFalse(pid.attributes().isEmpty());
        }
        assertNull(defaults.directory());
        assertTrue(defaults.get(RevisionGcTuningConfig.class).enabled());
    }

    @Test
    public void installReplacesTheCurrentConfiguration() {
        ValidatorConfiguration configuration = ValidatorConfiguration.of(Map.of(
            AeronClusterConfig.class, Map.of("nodeId", 3)));

        ValidatorConfiguration.install(configuration);

        assertSame(configuration, ValidatorConfiguration.current());
        assertEquals(3, ValidatorConfiguration.current().get(AeronClusterConfig.class).nodeId());
    }

    @Test
    public void readsFilesWithTypeHintsAndRecordsSources() throws Exception {
        Path secrets = folder.newFolder("secrets").toPath();
        Files.writeString(secrets.resolve("token"), "s3cr3t", StandardCharsets.UTF_8);
        write(AeronClusterConfig.class, "{\"nodeId:Integer\": 1, \"selfUrl\": \"$[env:SELF]\", "
            + "\"hostnames\": [\"a\", \"$[env:PEER]\"], \"clusterEnvironment\": null}");
        write(TokenAuthTuningConfig.class, "{\"auth.token\": \"$[secret:token]\"}");

        ValidatorConfiguration loaded = ValidatorConfiguration.load(dir(), true,
            Map.of("SELF", "http://a:8090", "PEER", "b")::get, secrets);

        AeronClusterConfig aeron = loaded.get(AeronClusterConfig.class);
        assertEquals(1, aeron.nodeId());
        assertEquals("http://a:8090", aeron.selfUrl());
        assertArrayEquals(new String[] {"a", "b"}, aeron.hostnames());
        assertEquals("", aeron.clusterEnvironment());
        assertEquals("s3cr3t", loaded.get(TokenAuthTuningConfig.class).auth_token());
        assertEquals(dir(), loaded.directory());

        ValidatorConfiguration.Pid pid = loaded.pidOf(AeronClusterConfig.class);
        assertEquals(dir().resolve(AeronClusterConfig.class.getName() + ".cfg.json"), pid.file());
        assertEquals(ValidatorConfiguration.Source.FILE, attribute(pid, "nodeId").source());
        assertEquals(ValidatorConfiguration.Source.ENV, attribute(pid, "selfUrl").source());
        assertEquals(ValidatorConfiguration.Source.ENV, attribute(pid, "hostnames").source());
        assertEquals(ValidatorConfiguration.Source.DEFAULT, attribute(pid, "clusterEnvironment").source());
        assertTrue(attribute(pid, "hostnames").changed());
        assertFalse(attribute(pid, "clusterEnvironment").changed());
        ValidatorConfiguration.Attribute token = attribute(loaded.pidOf(TokenAuthTuningConfig.class), "auth.token");
        assertEquals(ValidatorConfiguration.Source.SECRET, token.source());
        assertTrue(token.sensitive());
        assertTrue(ValidatorConfiguration.isSensitive("rpc.url"));
        assertNull(loaded.pidOf(RevisionGcTuningConfig.class).file());
    }

    @Test
    public void reportsEveryProblemAtOnce() throws Exception {
        write(AeronClusterConfig.class, "{\"nodeId\": \"one\", \"node.id\": 1, \"selfUrl\": \"$[env:MISSING]\"}");
        write(RevisionGcTuningConfig.class, "{not json");
        Files.writeString(dir().resolve("org.example.Unknown.cfg.json"), "{}", StandardCharsets.UTF_8);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> ValidatorConfiguration.load(dir(), true, Map.<String, String>of()::get, null));

        String message = e.getMessage();
        assertTrue(message, message.contains("nodeId must be a whole number"));
        assertTrue(message, message.contains("unknown property node.id"));
        assertTrue(message, message.contains("selfUrl: environment variable MISSING is not set"));
        assertTrue(message, message.contains(RevisionGcTuningConfig.class.getName() + ".cfg.json: not a JSON object"));
        assertTrue(message, message.contains("org.example.Unknown.cfg.json: unknown PID"));
    }

    @Test
    public void ignoresFilesThatAreNotConfigurations() throws Exception {
        Files.writeString(dir().resolve("README.md"), "notes", StandardCharsets.UTF_8);
        Files.writeString(dir().resolve(AeronClusterConfig.class.getName() + ".cfg"), "nodeId=1", StandardCharsets.UTF_8);

        ValidatorConfiguration loaded = ValidatorConfiguration.load(dir(), true, Map.<String, String>of()::get, null);

        assertEquals(0, loaded.get(AeronClusterConfig.class).nodeId());
    }

    @Test
    public void missingDirectoryMeansDefaultsUnlessRequired() {
        Path missing = dir().resolve("absent");

        ValidatorConfiguration loaded = ValidatorConfiguration.load(missing, false, Map.<String, String>of()::get, null);
        assertEquals(missing, loaded.directory());
        assertEquals(9000, loaded.get(AeronClusterConfig.class).basePort());

        assertThrows(IllegalArgumentException.class,
            () -> ValidatorConfiguration.load(missing, true, Map.<String, String>of()::get, null));
    }

    @Test
    public void ofRejectsUnknownTypesAndProperties() {
        assertThrows(IllegalArgumentException.class, () -> ValidatorConfiguration.of(Map.of(
            Deprecated.class, Map.of())));
        assertThrows(IllegalArgumentException.class, () -> ValidatorConfiguration.of(Map.of(
            AeronClusterConfig.class, Map.of("consensus.enabled", true))));
    }

    @Test
    public void rejectsRemovedSystemProperties() {
        for (String name : List.of("consensus.enabled", "aeron.cluster.nodeId", "oak.gc.enabled",
                "oak.validator.auth.token", "tls.enabled", "rate.limit.enabled", "oak.blob.backend", "http.bind.host")) {
            Properties properties = new Properties();
            properties.setProperty(name, "x");
            IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ValidatorConfiguration.rejectRemovedSystemProperties(properties));
            assertTrue(e.getMessage(), e.getMessage().contains(name));
        }
    }

    @Test
    public void keepsJvmAndLibraryProperties() {
        Properties properties = new Properties();
        for (String name : List.of("aeron.dir", "aeron.cluster.max.sessions", "aeron.rcv.initial.window.length",
                "oak.gc.backoff", "oak.blob.fileCache.maxEntryCount", "oak.segment.azure.lock.timeout",
                "oak.log.dir", "oak.validator.port", "oak.validator.store", "java.io.tmpdir")) {
            properties.setProperty(name, "x");
        }

        ValidatorConfiguration.rejectRemovedSystemProperties(properties);
    }

    @Test
    public void declaredPidsAndCredentialsMatchTheGeneratedMetatype() {
        for (Class<? extends Annotation> type : ValidatorConfiguration.TYPES) {
            MetatypeCatalog.Definition definition = MetatypeCatalog.load(type);
            assertNotNull(type.getName(), definition);
            assertEquals(type.getName(), definition.pid);
            ValidatorConfiguration.Pid pid = ValidatorConfiguration.defaults().pidOf(type);
            assertEquals(type.getName(), definition.attributes.size(), pid.attributes().size());
            for (MetatypeCatalog.Attribute attribute : definition.attributes) {
                assertEquals(type.getName() + " " + attribute.id, "Password".equals(attribute.type),
                    ValidatorConfiguration.isSensitive(attribute.id));
                assertNotNull(type.getName() + " " + attribute.id, attribute(pid, attribute.id));
            }
        }
    }

    private Path dir() {
        return folder.getRoot().toPath();
    }

    private void write(Class<?> type, String json) throws Exception {
        Files.writeString(dir().resolve(type.getName() + ValidatorConfiguration.FILE_SUFFIX), json, StandardCharsets.UTF_8);
    }

    private static ValidatorConfiguration.Attribute attribute(ValidatorConfiguration.Pid pid, String id) {
        return pid.attributes().stream().filter(a -> a.id().equals(id)).findFirst().orElse(null);
    }
}

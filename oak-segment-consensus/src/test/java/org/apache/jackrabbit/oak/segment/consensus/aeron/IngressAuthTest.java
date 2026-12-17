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
package org.apache.jackrabbit.oak.segment.consensus.aeron;

import io.aeron.cluster.service.ClusteredService;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.security.TrustedValidatorKeys;
import org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;

public class IngressAuthTest {

    @ClassRule
    public static final TemporaryFolder FOLDER = new TemporaryFolder();

    private static Path identityFile;
    private static Path trustedFile;
    private static Path otherTrustedFile;
    private static ValidatorPqIdentity identity;

    @BeforeClass
    public static void keys() throws Exception {
        identityFile = FOLDER.getRoot().toPath().resolve("identity.properties");
        identity = ValidatorPqIdentity.createOrLoad(identityFile, null);
        ValidatorPqIdentity other = ValidatorPqIdentity.createOrLoad(FOLDER.getRoot().toPath().resolve("other"), null);
        trustedFile = FOLDER.getRoot().toPath().resolve("trusted.txt");
        Files.write(trustedFile, List.of("validator-0 " + identity.publicKeyBase64(),
            "validator-1 " + other.publicKeyBase64()), StandardCharsets.UTF_8);
        otherTrustedFile = FOLDER.getRoot().toPath().resolve("other-trusted.txt");
        Files.write(otherTrustedFile, List.of("validator-1 " + other.publicKeyBase64()), StandardCharsets.UTF_8);
    }

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void offByDefault() {
        assertEquals(IngressAuth.MODE_OFF, IngressAuth.configuredMode());
        IngressAuth auth = IngressAuth.fromConfig(null);
        assertSame(IngressAuth.DISABLED, auth);
        assertFalse(auth.isEnabled());
        assertNull(auth.authenticatorSupplier());
        assertNull(auth.credentialsSupplier());
        assertEquals(Map.of("mode", IngressAuth.MODE_OFF), auth.status());
    }

    @Test
    public void modeIsParsedStrictly() {
        config.set(AeronClusterConfig.class, "ingressAuth", " OFF ");
        assertEquals(IngressAuth.MODE_OFF, IngressAuth.configuredMode());
        config.set(AeronClusterConfig.class, "ingressAuth", "ML-DSA-65");
        assertEquals(IngressAuth.MODE_ML_DSA_65, IngressAuth.configuredMode());
        config.set(AeronClusterConfig.class, "ingressAuth", "on");
        try {
            IngressAuth.configuredMode();
            fail("a typo must not silently pick a mode");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("ingressAuth"));
        }
    }

    @Test
    public void enabledModeNeedsBothFiles() {
        config.set(AeronClusterConfig.class, "ingressAuth", IngressAuth.MODE_ML_DSA_65);
        assertFails("ingressAuthIdentity");
        config.set(AeronClusterConfig.class, "ingressAuthIdentity", identityFile.toString());
        assertFails("ingressAuthTrustedKeys");
    }

    @Test
    public void enabledModeLoadsTheKeysAndOffersBothSides() {
        config.set(AeronClusterConfig.class, "ingressAuth", IngressAuth.MODE_ML_DSA_65);
        config.set(AeronClusterConfig.class, "ingressAuthIdentity", identityFile.toString());
        config.set(AeronClusterConfig.class, "ingressAuthTrustedKeys", trustedFile.toString());
        IngressAuth auth = IngressAuth.fromConfig(null);
        assertTrue(auth.isEnabled());
        assertTrue(auth.authenticatorSupplier().get() instanceof PqIngressAuthenticator);
        assertTrue(auth.credentialsSupplier() instanceof PqIngressCredentials);
        assertEquals(IngressAuth.MODE_ML_DSA_65, auth.status().get("mode"));
        assertEquals(identity.fingerprintHex(), auth.status().get("fingerprint"));
        assertEquals(2, auth.status().get("trustedMembers"));
    }

    @Test
    public void aMemberMustTrustItsOwnKey() {
        config.set(AeronClusterConfig.class, "ingressAuth", IngressAuth.MODE_ML_DSA_65);
        config.set(AeronClusterConfig.class, "ingressAuthIdentity", identityFile.toString());
        config.set(AeronClusterConfig.class, "ingressAuthTrustedKeys", otherTrustedFile.toString());
        assertFails(identity.fingerprintHex());
    }

    @Test
    public void missingKeyFilesFailAtStartup() {
        config.set(AeronClusterConfig.class, "ingressAuth", IngressAuth.MODE_ML_DSA_65);
        config.set(AeronClusterConfig.class, "ingressAuthIdentity", FOLDER.getRoot().toPath().resolve("absent").toString());
        config.set(AeronClusterConfig.class, "ingressAuthTrustedKeys", trustedFile.toString());
        try {
            IngressAuth.fromConfig(null);
            fail();
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("Cannot load Aeron ingress authentication keys"));
        }
    }

    @Test
    public void storeDirectoryProvidesTheDefaultKeyFiles() throws Exception {
        Path runtime = FOLDER.newFolder("runtime").toPath();
        Path store = Files.createDirectories(runtime.resolve("validator-0"));
        ValidatorPqIdentity own = ValidatorPqIdentity.createOrLoad(store.resolve(IngressAuth.DEFAULT_IDENTITY_FILE), null);
        Files.write(runtime.resolve(IngressAuth.DEFAULT_TRUSTED_KEYS_FILE), List.of("validator-0 " + own.publicKeyBase64()),
            StandardCharsets.UTF_8);
        config.set(AeronClusterConfig.class, "ingressAuth", IngressAuth.MODE_ML_DSA_65);
        try {
            IngressAuth auth = IngressAuth.initialize(store);
            assertEquals(own.fingerprintHex(), auth.status().get("fingerprint"));
            assertSame(auth, IngressAuth.configured());
        } finally {
            config.remove(AeronClusterConfig.class, "ingressAuth");
            assertFalse(IngressAuth.initialize(store).isEnabled());
        }
    }

    @Test
    public void aMissingDefaultIdentitySaysHowToCreateIt() throws Exception {
        Path store = Files.createDirectories(FOLDER.newFolder("empty-runtime").toPath().resolve("validator-0"));
        config.set(AeronClusterConfig.class, "ingressAuth", IngressAuth.MODE_ML_DSA_65);
        try {
            IngressAuth.fromConfig(store);
            fail();
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(ValidatorPqIdentity.class.getName()));
            assertTrue(expected.getMessage(), expected.getMessage().contains(IngressAuth.DEFAULT_TRUSTED_KEYS_FILE));
        }
    }

    @Test
    public void configuredStaysDisabledWithoutSettings() {
        assertFalse(IngressAuth.configured().isEnabled());
        assertSame(IngressAuth.configured(), IngressAuth.configured());
    }

    @Test
    public void consensusModuleGetsTheAuthenticatorAndKeepsItOnRelaunch() throws Exception {
        IngressAuth auth = IngressAuth.of(identity, TrustedValidatorKeys.load(trustedFile));
        AeronClusterContextFactory.LaunchContexts contexts = AeronClusterContextFactory.create(
            0, new File("target/ingress-auth"), mock(ClusteredService.class), "aeron-test-dir", "127.0.0.1",
            List.of("127.0.0.1"), mock(ShutdownSignalBarrier.class), component -> { }, 131072, 131072, 65536,
            10_000, 65536, new AeronClusterLauncher.SessionTimeoutConfig(TimeUnit.SECONDS.toNanos(10), "test"),
            throwable -> { }, throwable -> { }, throwable -> { }, auth.authenticatorSupplier());
        assertNotNull(contexts.consensusModuleContext.authenticatorSupplier());
        assertTrue(contexts.consensusModuleContext.authenticatorSupplier().get() instanceof PqIngressAuthenticator);
        assertTrue(contexts.freshCopy().consensusModuleContext.authenticatorSupplier().get()
            instanceof PqIngressAuthenticator);
    }

    @Test
    public void internalClientPresentsCredentialsOnlyWhenEnabled() {
        AeronIngressEndpointPlanner.Plan plan = new AeronIngressEndpointPlanner.Plan("0=127.0.0.1:9002", "127.0.0.1");
        PqIngressCredentials credentials = new PqIngressCredentials(identity);
        assertSame(credentials, AeronInternalClusterClientConnector.clientContext("dir", plan,
            new BackoffIdleStrategy(), credentials).credentialsSupplier());
        assertFalse(AeronInternalClusterClientConnector.clientContext("dir", plan, new BackoffIdleStrategy(), null)
            .credentialsSupplier() instanceof PqIngressCredentials);
    }

    private static void assertFails(String messagePart) {
        try {
            IngressAuth.fromConfig(null);
            fail("expected a startup failure naming " + messagePart);
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(messagePart));
        }
    }
}

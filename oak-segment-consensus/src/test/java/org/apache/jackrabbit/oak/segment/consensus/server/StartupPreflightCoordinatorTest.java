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
package org.apache.jackrabbit.oak.segment.consensus.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.federation.FederationTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.security.PaymentModeBinding;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class StartupPreflightCoordinatorTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void testPrepareCreatesMissingDirectory() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        Path storeDir = tempFolder.getRoot().toPath().resolve("missing-store");

        assertEquals(storeDir.toFile(), new StartupPreflightCoordinator().prepare(storeDir.toString()));

        assertTrue(Files.isDirectory(storeDir));
        assertTrue("the store is bound to its payment mode", Files.exists(storeDir.resolve(PaymentModeBinding.FILE_NAME)));
    }

    @Test
    public void testPrepareRefusesAPaymentModeLeftAtItsDefault() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("default-mode");

        try {
            new StartupPreflightCoordinator(BlockchainConfig::getInstance, ValidatorConfiguration::defaults)
                .prepare(storeDir.toString());
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("The payment mode is not configured"));
        }
        assertFalse(Files.exists(storeDir));
    }

    @Test
    public void testPrepareRefusesABlankPaymentModeFromAConfigFile() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("blank-mode");
        ValidatorConfiguration blank = ValidatorConfiguration.of(
            Map.of(BlockchainConfigTuningConfig.class, Map.of("mode", "  ")));

        try {
            new StartupPreflightCoordinator(BlockchainConfig::getInstance, () -> blank).prepare(storeDir.toString());
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("The payment mode is not configured"));
        }
        assertFalse(Files.exists(storeDir));
    }

    @Test
    public void testPrepareRefusesAStoreCreatedInAnotherMode() throws Exception {
        Path storeDir = tempFolder.newFolder("mock-store").toPath();
        PaymentModeBinding.bind(storeDir, BlockchainConfig.Mode.MOCK);
        BlockchainConfig sepolia = chainBacked(BlockchainConfig.Mode.SEPOLIA);
        ValidatorConfiguration configured = chainConfiguration("sepolia", "ml-dsa-65");

        try {
            new StartupPreflightCoordinator(() -> sepolia, () -> configured).prepare(storeDir.toString());
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("created in payment mode 'mock'"));
        }
    }

    @Test
    public void testPrepareRefusesAChainBackedModeWithoutIngressAuthenticationBeforeCreatingStore() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("unauthenticated-ingress");
        for (BlockchainConfig.Mode mode : new BlockchainConfig.Mode[] {BlockchainConfig.Mode.LOCAL,
                BlockchainConfig.Mode.SEPOLIA}) {
            for (String ingressAuth : new String[] {null, "off"}) {
                BlockchainConfig blockchain = chainBacked(mode);
                ValidatorConfiguration configured = chainConfiguration(mode.getKey(), ingressAuth);
                try {
                    new StartupPreflightCoordinator(() -> blockchain, () -> configured).prepare(storeDir.toString());
                    fail("Expected IllegalStateException for " + mode + " with ingressAuth " + ingressAuth);
                } catch (IllegalStateException e) {
                    assertTrue(e.getMessage(), e.getMessage().contains(
                        "Payment mode '" + mode.getKey() + "' requires Aeron ingress authentication"));
                    assertTrue(e.getMessage(), e.getMessage().contains("(it is 'off')"));
                }
                assertFalse(Files.exists(storeDir));
            }
        }
    }

    @Test
    public void testPrepareAcceptsAChainBackedModeWithAuthenticatedIngress() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("authenticated-ingress");
        BlockchainConfig sepolia = chainBacked(BlockchainConfig.Mode.SEPOLIA);
        ValidatorConfiguration configured = chainConfiguration("sepolia", " ML-DSA-65 ");

        new StartupPreflightCoordinator(() -> sepolia, () -> configured).prepare(storeDir.toString());

        assertTrue(Files.exists(storeDir.resolve(PaymentModeBinding.FILE_NAME)));
    }

    private static BlockchainConfig chainBacked(BlockchainConfig.Mode mode) {
        BlockchainConfig config = mock(BlockchainConfig.class);
        when(config.getMode()).thenReturn(mode);
        when(config.getRpcUrl()).thenReturn("https://rpc.example.invalid");
        when(config.getContractAddress()).thenReturn("0x1111111111111111111111111111111111111112");
        return config;
    }

    private static ValidatorConfiguration chainConfiguration(String mode, String ingressAuth) {
        return ingressAuth == null
            ? ValidatorConfiguration.of(Map.of(BlockchainConfigTuningConfig.class, Map.of("mode", mode)))
            : ValidatorConfiguration.of(Map.of(BlockchainConfigTuningConfig.class, Map.of("mode", mode),
                AeronClusterConfig.class, Map.of("ingressAuth", ingressAuth)));
    }

    @Test
    public void testPrepareRefusesACharterInAnotherModeOrChainBeforeCreatingStore() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("charter-mismatch");
        String[][] charters = {{"local", "-1", "differs from the payment mode 'mock'"},
            {"mock", "31337", "differs from chain id 0"}};
        for (String[] charter : charters) {
            try {
                prepareWithCharter(storeDir, charter[0], Long.parseLong(charter[1]));
                fail("Expected IllegalStateException");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith("Invalid federation configuration"));
                assertTrue(e.getMessage(), e.getMessage().contains(charter[2]));
            }
            assertFalse(Files.exists(storeDir));
        }
    }

    @Test
    public void testPrepareAcceptsACharterInThePaymentModeOrABlankMode() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("charter-match");
        prepareWithCharter(storeDir, "", -1L);
        prepareWithCharter(storeDir, "mock", 0L);
        assertTrue(Files.isDirectory(storeDir));
    }

    private static void prepareWithCharter(Path storeDir, String charterMode, long chainId) throws Exception {
        BlockchainConfig mockMode = mock(BlockchainConfig.class);
        when(mockMode.getMode()).thenReturn(BlockchainConfig.Mode.MOCK);
        ValidatorConfiguration configured = ValidatorConfiguration.of(Map.of(
            BlockchainConfigTuningConfig.class, Map.of("mode", "mock"),
            FederationTuningConfig.class, Map.of("enterprise.id", "0x" + "a".repeat(64), "mode", charterMode,
                "chain.id", chainId)));
        new StartupPreflightCoordinator(() -> mockMode, () -> configured).prepare(storeDir.toString());
    }

    @Test
    public void testPrepareValidatesBlockchainRuntimeBeforeCreatingStore() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("never-created");
        BlockchainConfig config = mock(BlockchainConfig.class);
        when(config.getMode()).thenReturn(BlockchainConfig.Mode.SEPOLIA);
        when(config.getRpcUrl()).thenReturn("https://rpc.example.invalid");
        when(config.getContractAddress()).thenReturn("0x0000000000000000000000000000000000000000");

        try {
            new StartupPreflightCoordinator(() -> config, () -> ValidatorConfiguration.of(
                Map.of(BlockchainConfigTuningConfig.class, Map.of("mode", "sepolia")))).prepare(storeDir.toString());
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("example and zero-address defaults are not valid"));
        }
        assertFalse(Files.exists(storeDir));
    }
}

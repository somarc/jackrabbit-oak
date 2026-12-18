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
package org.apache.jackrabbit.oak.segment.consensus.federation;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;

import java.nio.file.Paths;

import static org.apache.jackrabbit.oak.segment.consensus.federation.FederationFixtures.ENTERPRISE_A;
import static org.apache.jackrabbit.oak.segment.consensus.federation.FederationFixtures.charterA;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class FederationConfigTest {

    private static final String REGISTRY = "0x" + "e1".repeat(20);

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @After
    public void resetBlockchainConfig() {
        BlockchainConfig.reset();
    }

    @Test
    public void readsTheFederationConfiguration() {
        BlockchainConfig.reset();
        FederationConfig none = FederationConfig.fromRuntime();
        assertNull(none.getCharter());
        assertNull(none.getDirectoryFile());
        assertEquals(FederationConfig.DEFAULT_POLL_MS, none.getPollMs());

        config.set(FederationTuningConfig.class, "enterprise.id", ENTERPRISE_A)
            .set(FederationTuningConfig.class, "directory.file", " /tmp/directory.json ")
            .set(FederationTuningConfig.class, "poll.ms", 10L);
        FederationConfig mock = FederationConfig.fromRuntime();
        assertEquals(ENTERPRISE_A, mock.getCharter().getEnterpriseId());
        assertEquals("mock", mock.getCharter().getMode());
        assertEquals(BlockchainConfig.Mode.fromString("mock").getExpectedChainId(), mock.getCharter().getChainId());
        assertEquals(Charter.STATIC_REGISTRY, mock.getCharter().getRegistry());
        assertEquals(Paths.get("/tmp/directory.json"), mock.getDirectoryFile());
        assertEquals(1000L, mock.getPollMs());
    }

    @Test
    public void aRegistryCharterReadsTheFederationOrElseThePaymentRpcEndpoint() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "local")
            .set(FederationTuningConfig.class, "enterprise.id", ENTERPRISE_A)
            .set(FederationTuningConfig.class, "mode", "local")
            .set(FederationTuningConfig.class, "chain.id", 31337L)
            .set(FederationTuningConfig.class, "registry", REGISTRY);
        BlockchainConfig.reset();
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class, FederationConfig::fromRuntime);
        assertTrue(missing.getMessage().contains("rpc.url"));

        config.set(BlockchainConfigTuningConfig.class, "rpc.url", "http://127.0.0.1:8545");
        BlockchainConfig.reset();
        FederationConfig fromPayment = FederationConfig.fromRuntime();
        assertEquals(31337L, fromPayment.getCharter().getChainId());
        assertTrue(fromPayment.directorySource() instanceof RegistryDirectorySource);

        config.set(FederationTuningConfig.class, "rpc.url", "http://127.0.0.1:9545")
            .set(FederationTuningConfig.class, "directory.file", "/tmp/directory.json");
        IllegalArgumentException staticOnly = assertThrows(IllegalArgumentException.class, FederationConfig::fromRuntime);
        assertTrue(staticOnly.getMessage().contains("directory.file"));
    }

    @Test
    public void refusesACharterInAnotherModeOrChainThanThePaymentMode() {
        config.set(FederationTuningConfig.class, "enterprise.id", ENTERPRISE_A)
            .set(FederationTuningConfig.class, "mode", "sepolia")
            .set(FederationTuningConfig.class, "registry", REGISTRY);
        IllegalArgumentException mode = assertThrows(IllegalArgumentException.class,
            () -> charterFor(BlockchainConfig.Mode.MOCK));
        assertTrue(mode.getMessage(), mode.getMessage().contains("mode 'sepolia' differs from the payment mode 'mock'"));

        config.set(FederationTuningConfig.class, "mode", "mock")
            .set(FederationTuningConfig.class, "registry", "")
            .set(FederationTuningConfig.class, "chain.id", 31337L);
        IllegalArgumentException chain = assertThrows(IllegalArgumentException.class,
            () -> charterFor(BlockchainConfig.Mode.MOCK));
        assertTrue(chain.getMessage(), chain.getMessage().contains("chain.id 31337 differs from chain id 0"));
    }

    @Test
    public void acceptsACharterInThePaymentModeOrABlankModeThatDefaultsToIt() {
        config.set(FederationTuningConfig.class, "enterprise.id", ENTERPRISE_A);
        assertEquals("local", charterFor(BlockchainConfig.Mode.LOCAL).getMode());
        assertEquals(31337L, charterFor(BlockchainConfig.Mode.LOCAL).getChainId());

        config.set(FederationTuningConfig.class, "mode", "mock")
            .set(FederationTuningConfig.class, "chain.id", 0L);
        assertEquals("mock", charterFor(BlockchainConfig.Mode.MOCK).getMode());
    }

    private static Charter charterFor(BlockchainConfig.Mode paymentMode) {
        BlockchainConfig blockchain = mock(BlockchainConfig.class);
        when(blockchain.getMode()).thenReturn(paymentMode);
        return FederationConfig.from(ValidatorConfiguration.current().get(FederationTuningConfig.class), blockchain)
            .getCharter();
    }

    @Test
    public void choosesTheDirectorySourceFromTheCharter() {
        assertNull(new FederationConfig(null, null, 1000L).directorySource());
        assertNull(new FederationConfig(charterA(), null, 1000L).directorySource());
        assertTrue(new FederationConfig(charterA(), Paths.get("/tmp/directory.json"), 1000L).directorySource()
            instanceof StaticFileDirectorySource);
        FederationConfig registry = new FederationConfig(Charter.of(ENTERPRISE_A, "local", 31337L, REGISTRY), null,
            1000L, "http://127.0.0.1:8545", "");
        registry.validate();
        assertTrue(registry.directorySource() instanceof RegistryDirectorySource);
    }

    @Test
    public void aRegistryCharterNeedsAnRpcEndpointAndOnMainnetAPinnedCodeHash() {
        Charter local = Charter.of(ENTERPRISE_A, "local", 31337L, REGISTRY);
        assertThrows(IllegalArgumentException.class, () -> new FederationConfig(local, null, 1000L).validate());
        assertThrows(IllegalArgumentException.class, () -> new FederationConfig(local,
            Paths.get("/tmp/directory.json"), 1000L, "http://127.0.0.1:8545", "").validate());
        Charter mainnet = Charter.of(ENTERPRISE_A, "mainnet", 1L, REGISTRY);
        assertThrows(IllegalArgumentException.class,
            () -> new FederationConfig(mainnet, null, 1000L, "https://rpc.example", "").validate());
        new FederationConfig(mainnet, null, 1000L, "https://rpc.example", "0x" + "ab".repeat(32)).validate();
        new FederationConfig(charterA(), Paths.get("/tmp/directory.json"), 1000L).validate();
    }
}

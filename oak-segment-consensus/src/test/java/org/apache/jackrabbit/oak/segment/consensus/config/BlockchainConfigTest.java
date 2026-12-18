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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BlockchainConfigTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testDefaultsToMockMode() {
        BlockchainConfig config = BlockchainConfig.getInstance();

        assertEquals(BlockchainConfig.Mode.MOCK, config.getMode());
        assertEquals("mock", config.getNetwork());
        assertNotNull("Default contract should be set", config.getContractAddress());
        assertNull("RPC URL should default to null", config.getRpcUrl());
        assertEquals(3L, config.getGasPriceGwei());
        assertEquals(74_534L, config.getWriteGasUnitsStandard());
    }

    @Test
    public void testConfiguredMode() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "sepolia");

        BlockchainConfig config = BlockchainConfig.getInstance();

        assertEquals(BlockchainConfig.Mode.SEPOLIA, config.getMode());
        assertEquals("sepolia", config.getNetwork());
    }

    @Test
    public void testConfiguredContractAddress() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "sepolia");
        config.set(BlockchainConfigTuningConfig.class, "contract.address", "0xdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef");

        assertEquals("0xdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef", BlockchainConfig.getInstance().getContractAddress());
    }

    @Test
    public void testMockHasNoContractAndReportsSimulatedSettlement() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        config.set(BlockchainConfigTuningConfig.class, "contract.address", "0xdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef");

        BlockchainConfig blockchainConfig = BlockchainConfig.getInstance();
        assertEquals("a configured contract is ignored: mock payments name the zero address",
            "0x0000000000000000000000000000000000000000", blockchainConfig.getContractAddress());
        assertEquals("simulated", BlockchainConfig.Mode.MOCK.settlement());
        for (BlockchainConfig.Mode mode : new BlockchainConfig.Mode[] {BlockchainConfig.Mode.LOCAL,
                BlockchainConfig.Mode.SEPOLIA, BlockchainConfig.Mode.MAINNET}) {
            assertEquals("chain", mode.settlement());
        }
    }

    @Test
    public void testConfiguredRpcUrl() {
        config.set(BlockchainConfigTuningConfig.class, "rpc.url", "https://example.invalid/rpc");

        assertEquals("https://example.invalid/rpc", BlockchainConfig.getInstance().getRpcUrl());
    }

    @Test
    public void testUnknownModeIsRejectedWithAllowedValues() {
        for (String mode : new String[] {"not-a-real-mode", "sepolia-typo"}) {
            config.set(BlockchainConfigTuningConfig.class, "mode", mode);
            try {
                BlockchainConfig.getInstance();
                fail("An unknown mode must not fall back to mock");
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage(), e.getMessage().contains(mode));
                assertTrue(e.getMessage(), e.getMessage().contains("mock, local, sepolia, mainnet"));
            }
        }
    }

    @Test
    public void testBlankModeIsRejectedRatherThanMeaningMock() {
        for (String blank : new String[] {null, "", "  "}) {
            try {
                BlockchainConfig.Mode.fromString(blank);
                fail("A blank mode must not fall back to mock");
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("blank"));
                assertTrue(e.getMessage(), e.getMessage().contains("mock, local, sepolia, mainnet"));
            }
        }
        assertEquals(BlockchainConfig.Mode.LOCAL, BlockchainConfig.Mode.fromString(" LOCAL "));
    }

    @Test
    public void testLocalModeIsChainBackedWithLocalChainIdAndClockEpochs() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "local");

        BlockchainConfig config = BlockchainConfig.getInstance();

        assertEquals(BlockchainConfig.Mode.LOCAL, config.getMode());
        assertFalse(config.isMockMode());
        assertTrue(config.getMode().isChainBacked());
        assertTrue(config.getMode().usesLocalClockEpochs());
        assertEquals(31337L, config.getMode().getExpectedChainId());
    }

    @Test
    public void testExpectedChainIdsAndConfirmationDefaultsPerMode() {
        assertEquals(0L, BlockchainConfig.Mode.MOCK.getExpectedChainId());
        assertEquals(31337L, BlockchainConfig.Mode.LOCAL.getExpectedChainId());
        assertEquals(11155111L, BlockchainConfig.Mode.SEPOLIA.getExpectedChainId());
        assertEquals(1L, BlockchainConfig.Mode.MAINNET.getExpectedChainId());

        assertEquals(1, BlockchainConfig.Mode.LOCAL.getDefaultRequiredConfirmations());
        assertEquals(3, BlockchainConfig.Mode.SEPOLIA.getDefaultRequiredConfirmations());
        assertTrue(BlockchainConfig.Mode.MAINNET.usesFinalizedTag());
        assertFalse(BlockchainConfig.Mode.SEPOLIA.usesFinalizedTag());
        assertTrue(BlockchainConfig.Mode.MAINNET.requiresContractCodeHash());
        assertFalse(BlockchainConfig.Mode.LOCAL.requiresContractCodeHash());
        assertFalse(BlockchainConfig.Mode.SEPOLIA.usesLocalClockEpochs());
    }

    @Test
    public void testConfiguredContractCodeHash() {
        String hash = "0x" + "ab".repeat(32);
        config.set(BlockchainConfigTuningConfig.class, "contract.codehash", hash);

        assertEquals(hash, BlockchainConfig.getInstance().getContractCodeHash());
    }

    @Test
    public void testConfiguredGasModel() {
        config.set(BlockchainConfigTuningConfig.class, "gas.price.gwei", 9)
            .set(BlockchainConfigTuningConfig.class, "gas.write.standard", "80000");

        BlockchainConfig config = BlockchainConfig.getInstance();

        assertEquals(9L, config.getGasPriceGwei());
        assertEquals(80_000L, config.getWriteGasUnitsStandard());
    }

    @Test
    public void testSourceIsFileOnlyWhenAFileSetsThePid() throws Exception {
        assertEquals("defaults", BlockchainConfigIntrospection.source());

        Path file = folder.getRoot().toPath().resolve(
            ValidatorConfiguration.pid(BlockchainConfigTuningConfig.class) + ValidatorConfiguration.FILE_SUFFIX);
        Files.writeString(file, "{\"gas.price.gwei\": 5}", StandardCharsets.UTF_8);
        ValidatorConfiguration.install(ValidatorConfiguration.load(folder.getRoot().toPath(), true, Map.<String, String>of()::get, null));

        assertEquals("file", BlockchainConfigIntrospection.source());
        assertEquals(5L, BlockchainConfig.getInstance().getGasPriceGwei());
    }

    @Test
    public void testInstallingAnotherConfigurationRebuildsTheInstance() {
        BlockchainConfig first = BlockchainConfig.getInstance();
        assertSame(first, BlockchainConfig.getInstance());

        config.set(BlockchainConfigTuningConfig.class, "gas.price.gwei", 7);

        BlockchainConfig second = BlockchainConfig.getInstance();
        assertNotSame(first, second);
        assertEquals(7L, second.getGasPriceGwei());
        assertFalse(first.getGasPriceGwei() == second.getGasPriceGwei());
    }
}

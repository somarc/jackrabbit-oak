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

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.StorageBackendTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.security.EthereumWallet;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class GlobalStoreServerStartupValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Rule
    public final ValidatorConfigurationRule config = ValidatorConfigurationRule.withoutAuth();

    @Test
    public void testStartRejectsInvalidBlockchainRuntimeBeforeStorageHttpOrAeron() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "local");
        BlockchainConfig.reset();
        Path storeDir = tempFolder.getRoot().toPath().resolve("segmentstore-chain");
        GlobalStoreServer server = newServer(storeDir);
        GlobalStoreServerComponentFactory factory = serverFactory(server);

        IllegalStateException error = assertThrows(IllegalStateException.class, server::start);

        assertTrue(error.getMessage(), error.getMessage().contains("rpc.url"));
        assertFalse("store directory must not be created", Files.exists(storeDir));
        verifyNoInteractions(factory);
    }

    @Test
    public void testStartRejectsAChainBackedModeWithoutIngressAuthenticationBeforeAnyFileOrKey() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "local");
        config.set(BlockchainConfigTuningConfig.class, "rpc.url", "http://127.0.0.1:8545");
        config.set(BlockchainConfigTuningConfig.class, "contract.address", "0xdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef");
        config.set(AeronClusterConfig.class, "ingressAuth", "off");
        BlockchainConfig.reset();
        Path root = tempFolder.newFolder("chain-root").toPath();
        Path storeDir = root.resolve("segmentstore-local");
        GlobalStoreServer server = newServer(storeDir);
        GlobalStoreServerComponentFactory factory = serverFactory(server);

        IllegalStateException error = assertThrows(IllegalStateException.class, server::start);

        assertTrue(error.getMessage(), error.getMessage().contains("requires Aeron ingress authentication"));
        assertFalse("store directory must not be created", Files.exists(storeDir));
        try (java.util.stream.Stream<Path> created = Files.list(root)) {
            assertEquals("a refused start writes nothing", 0L, created.count());
        }
        verifyNoInteractions(factory);
    }

    @Test
    public void testStartRejectsAnUnconfiguredPaymentModeBeforeStorage() throws Exception {
        Path storeDir = tempFolder.getRoot().toPath().resolve("segmentstore-unconfigured");
        GlobalStoreServer server = newServer(storeDir);
        GlobalStoreServerComponentFactory factory = serverFactory(server);

        IllegalStateException error = assertThrows(IllegalStateException.class, server::start);

        assertTrue(error.getMessage(), error.getMessage().contains("The payment mode is not configured"));
        assertFalse("store directory must not be created", Files.exists(storeDir));
        verifyNoInteractions(factory);
    }

    @Test
    public void testStartRejectsUnknownBlockchainModeBeforeStorage() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "sepolai");
        BlockchainConfig.reset();
        Path storeDir = tempFolder.getRoot().toPath().resolve("segmentstore-typo");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> newServer(storeDir).start());

        assertTrue(error.getMessage(), error.getMessage().contains("allowed values"));
        assertFalse(Files.exists(storeDir));
    }

    @Test
    public void testStartRejectsUnsupportedBlobStoreTypeAfterCreatingStoreDirectory() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        config.set(StorageBackendTuningConfig.class, "blob.backend", "gcs");
        Path storeDir = tempFolder.getRoot().toPath().resolve("segmentstore-missing");

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> newServer(storeDir).start());

        assertTrue(Files.isDirectory(storeDir));
        assertTrue(error.getMessage().contains("Unknown blob.backend value: \"gcs\""));
        assertTrue(error.getMessage().contains("Use file, aws (S3, Cloudflare R2) or azure."));
    }

    @Test
    public void testStartWrapsS3BlobStoreInitializationFailure() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-blobs");
        config.set(StorageBackendTuningConfig.class, "blob.aws.endpoint", "http://[malformed");
        GlobalStoreServer server = newServer(tempFolder.getRoot().toPath().resolve("segmentstore-s3"));

        IOException error = expectIoFailure(server);

        assertTrue(error.getMessage().contains("S3 BlobStore initialization failed"));
    }

    @Test
    public void testStartupRejectsTheRemovedConsensusModeOption() {
        Properties properties = new Properties();
        properties.setProperty("consensus.mode", "dag");

        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> ValidatorConfiguration.rejectRemovedSystemProperties(properties));

        assertTrue(error.getMessage(), error.getMessage().contains("consensus.mode"));
    }

    private static IOException expectIoFailure(GlobalStoreServer server) throws Exception {
        try {
            server.start();
            fail("Expected IOException");
            return null;
        } catch (IOException e) {
            return e;
        }
    }

    private static GlobalStoreServerComponentFactory serverFactory(GlobalStoreServer server) throws Exception {
        java.lang.reflect.Field field = GlobalStoreServer.class.getDeclaredField("componentFactory");
        field.setAccessible(true);
        return (GlobalStoreServerComponentFactory) field.get(server);
    }

    private static GlobalStoreServer newServer(Path storeDir) throws Exception {
        GlobalStoreServer server = new GlobalStoreServer(8090, storeDir.toString());
        GlobalStoreServerComponentFactory factory = mock(GlobalStoreServerComponentFactory.class);
        EthereumWallet wallet = mock(EthereumWallet.class);
        when(factory.createEthereumWallet(anyString())).thenReturn(wallet);
        when(wallet.getWalletAddress()).thenReturn("0x1234567890abcdef1234567890abcdef12345678");
        server.setComponentFactory(factory);
        return server;
    }
}

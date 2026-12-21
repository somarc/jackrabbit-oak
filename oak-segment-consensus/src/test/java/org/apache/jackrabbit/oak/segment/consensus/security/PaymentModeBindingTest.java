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
package org.apache.jackrabbit.oak.segment.consensus.security;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PaymentModeBindingTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void firstStartRecordsTheModeAndChainIdOwnerOnly() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();

        PaymentModeBinding.bind(store, BlockchainConfig.Mode.SEPOLIA);

        Path file = store.resolve(PaymentModeBinding.FILE_NAME);
        Properties recorded = KeystoreCrypto.load(file);
        assertEquals("sepolia", recorded.getProperty("mode"));
        assertEquals("11155111", recorded.getProperty("chainId"));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    public void theSameModeOpensTheStoreAgain() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        PaymentModeBinding.bind(store, BlockchainConfig.Mode.MOCK);
        String before = Files.readString(store.resolve(PaymentModeBinding.FILE_NAME));

        PaymentModeBinding.bind(store, BlockchainConfig.Mode.MOCK);

        assertEquals(before, Files.readString(store.resolve(PaymentModeBinding.FILE_NAME)));
    }

    @Test
    public void aMockStoreNeverOpensChainBacked() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        PaymentModeBinding.bind(store, BlockchainConfig.Mode.MOCK);

        for (BlockchainConfig.Mode mode : new BlockchainConfig.Mode[] {BlockchainConfig.Mode.LOCAL,
                BlockchainConfig.Mode.SEPOLIA, BlockchainConfig.Mode.MAINNET}) {
            assertRefused(store, mode, "created in payment mode 'mock' (chain id 0)");
        }
    }

    @Test
    public void aChainBackedStoreNeverOpensInMock() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        PaymentModeBinding.bind(store, BlockchainConfig.Mode.SEPOLIA);

        assertRefused(store, BlockchainConfig.Mode.MOCK, "cannot be opened in mode 'mock'");
    }

    @Test
    public void aRecordedChainIdThatDiffersFromTheModeIsRefused() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        Files.writeString(store.resolve(PaymentModeBinding.FILE_NAME), "mode=sepolia\nchainId=1\n");

        assertRefused(store, BlockchainConfig.Mode.SEPOLIA, "(chain id 1)");
    }

    @Test
    public void anUnreadableBindingIsRefused() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        Files.writeString(store.resolve(PaymentModeBinding.FILE_NAME), "garbage\n");

        assertRefused(store, BlockchainConfig.Mode.MOCK, "created in payment mode ''");
    }

    @Test
    public void aChainBackedModeRefusesAStoreWithContentButNoBinding() throws Exception {
        Path journal = tempFolder.newFolder("journal").toPath();
        Files.writeString(journal.resolve("journal.log"), "");
        Path aeron = tempFolder.newFolder("aeron").toPath();
        Files.createDirectories(aeron.resolve("aeron-cluster-node-2").resolve("cluster"));

        for (Path store : new Path[] {journal, aeron}) {
            for (BlockchainConfig.Mode mode : new BlockchainConfig.Mode[] {BlockchainConfig.Mode.LOCAL,
                    BlockchainConfig.Mode.SEPOLIA}) {
                assertRefused(store, mode, "holds content but no " + PaymentModeBinding.FILE_NAME);
            }
            assertFalse(Files.exists(store.resolve(PaymentModeBinding.FILE_NAME)));
        }
    }

    @Test
    public void anUnboundStoreWithContentStillBindsToMock() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        Files.writeString(store.resolve("journal.log"), "");

        PaymentModeBinding.bind(store, BlockchainConfig.Mode.MOCK);

        assertEquals("mock", KeystoreCrypto.load(store.resolve(PaymentModeBinding.FILE_NAME)).getProperty("mode"));
    }

    @Test
    public void provisionedKeysAreNotContent() throws Exception {
        Path store = tempFolder.newFolder("store").toPath();
        Files.writeString(store.resolve("pq-identity.properties"), "");
        Files.writeString(store.resolve("validator-keystore.properties"), "");

        PaymentModeBinding.bind(store, BlockchainConfig.Mode.LOCAL);

        assertEquals("local", KeystoreCrypto.load(store.resolve(PaymentModeBinding.FILE_NAME)).getProperty("mode"));
    }

    private static void assertRefused(Path store, BlockchainConfig.Mode mode, String fragment) throws Exception {
        try {
            PaymentModeBinding.bind(store, mode);
            fail("Expected IllegalStateException for " + mode);
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(fragment));
        }
    }
}

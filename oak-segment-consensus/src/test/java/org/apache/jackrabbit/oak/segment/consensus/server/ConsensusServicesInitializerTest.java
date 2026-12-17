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

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronConsensusEngine;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ConfigProxy;
import org.apache.jackrabbit.oak.segment.consensus.eth.BeaconChainClient;
import org.apache.jackrabbit.oak.segment.consensus.evm.EvmBridge;
import org.apache.jackrabbit.oak.segment.consensus.queue.BackpressureManager;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueueManagerOptimized;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueueTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.queue.QueuedProposal;
import org.apache.jackrabbit.oak.segment.consensus.queue.RaftAppendCallback;
import org.apache.jackrabbit.oak.segment.consensus.security.EthereumWallet;
import org.apache.jackrabbit.oak.segment.consensus.service.MutationAuditMetadata;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.SegmentHttpServer;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.InOrder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ConsensusServicesInitializerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testInitializeWiresMockModeCollaboratorsAndContext() throws Exception {
        TestContext testContext = newTestContext();
        BlockchainConfig blockchainConfig = mock(BlockchainConfig.class);
        when(blockchainConfig.isMockMode()).thenReturn(true);
        when(blockchainConfig.getNetwork()).thenReturn("mock");
        when(blockchainConfig.getMode()).thenReturn(BlockchainConfig.Mode.MOCK);
        when(blockchainConfig.getContractAddress()).thenReturn("0xabc");

        EvmBridge evmBridge = mock(EvmBridge.class);
        BeaconChainClient beaconClient = mock(BeaconChainClient.class);
        ProposalQueueManagerOptimized proposalQueueManager = mock(ProposalQueueManagerOptimized.class);
        BackpressureManager backpressureManager = new BackpressureManager();
        when(testContext.aeronEngine.getBackpressureManager()).thenReturn(backpressureManager);
        when(testContext.aeronEngine.getBeaconClient()).thenReturn(beaconClient);

        RecordingProposalQueueManagerFactory proposalFactory =
            new RecordingProposalQueueManagerFactory(proposalQueueManager);

        ConsensusServicesInitializer initializer = new ConsensusServicesInitializer(
            () -> blockchainConfig,
            ignored -> evmBridge,
            () -> beaconClient,
            proposalFactory,
            () -> ConfigProxy.defaults(ProposalQueueTuningConfig.class)
        );

        initializer.initialize(
            testContext.aeronEngine,
            testContext.httpServer,
            testContext.wallet,
            testContext.storeDir.toString(),
            "0xcluster"
        );

        verify(evmBridge).start();
        verify(beaconClient, never()).startBackgroundPolling();
        InOrder durabilityBeforeRestore = inOrder(proposalQueueManager);
        durabilityBeforeRestore.verify(proposalQueueManager).setReplicatedDurability(any());
        durabilityBeforeRestore.verify(proposalQueueManager).start();
        verify(testContext.httpServer).registerSelfValidator(testContext.walletAddress);

        assertSame(proposalQueueManager, testContext.serverContext.proposalQueueManager);
        assertSame(evmBridge, testContext.serverContext.evmBridge);
        assertEquals(testContext.walletAddress, testContext.serverContext.validatorWalletAddress);
        assertEquals("0xcluster", testContext.serverContext.clusterWalletAddress);
        assertSame(backpressureManager, proposalFactory.backpressureManager);
        assertSame(beaconClient, proposalFactory.beaconClient);
        assertEquals(new File(testContext.storeDir.toFile(), "proposal-queue").getAbsolutePath(),
            proposalFactory.proposalPersistenceDir);
        assertNotNull(proposalFactory.raftAppendCallback);
    }

    @Test
    public void testInitializeUsesFallbackBackpressureAndNullAeronCallbackIsSafe() throws Exception {
        TestContext testContext = newTestContext();
        BlockchainConfig blockchainConfig = mock(BlockchainConfig.class);
        when(blockchainConfig.isMockMode()).thenReturn(false);
        when(blockchainConfig.getNetwork()).thenReturn("sepolia");
        when(blockchainConfig.getMode()).thenReturn(BlockchainConfig.Mode.SEPOLIA);
        when(blockchainConfig.getContractAddress()).thenReturn("0x00000000000000000000000000000000000000de");
        when(blockchainConfig.getRpcUrl()).thenReturn("https://rpc.example.invalid");

        EvmBridge evmBridge = mock(EvmBridge.class);
        BeaconChainClient beaconClient = mock(BeaconChainClient.class);
        ProposalQueueManagerOptimized proposalQueueManager = mock(ProposalQueueManagerOptimized.class);

        RecordingProposalQueueManagerFactory proposalFactory =
            new RecordingProposalQueueManagerFactory(proposalQueueManager);

        ConsensusServicesInitializer initializer = new ConsensusServicesInitializer(
            () -> blockchainConfig,
            ignored -> evmBridge,
            () -> beaconClient,
            proposalFactory,
            () -> ConfigProxy.of(ProposalQueueTuningConfig.class,
                Map.of("persistence.dir", "/var/tmp/custom-proposals"))
        );

        initializer.initialize(
            null,
            testContext.httpServer,
            testContext.wallet,
            testContext.storeDir.toString(),
            "0xcluster"
        );

        assertNotNull(proposalFactory.backpressureManager);
        assertEquals("/var/tmp/custom-proposals", proposalFactory.proposalPersistenceDir);

        assertFalse(proposalFactory.raftAppendCallback.tryAppendProposalWithId(
            "proposal-1", "0xwallet", "/a", "text/plain", "body", "sig", null, null, writeAudit("proposal-1")));
        assertFalse(proposalFactory.raftAppendCallback.tryAppendDeleteProposalWithId(
            "proposal-2", "0xwallet", "/a", "sig", deleteAudit("proposal-2")));
        assertEquals(0, proposalFactory.raftAppendCallback.appendProposalBatch(Collections.<QueuedProposal>emptyList()));
    }

    @Test
    public void testInitializeRejectsMainnetModeForV1() throws Exception {
        TestContext testContext = newTestContext();
        BlockchainConfig blockchainConfig = mock(BlockchainConfig.class);
        when(blockchainConfig.isMockMode()).thenReturn(false);
        when(blockchainConfig.getNetwork()).thenReturn("mainnet");
        when(blockchainConfig.getMode()).thenReturn(BlockchainConfig.Mode.MAINNET);
        when(blockchainConfig.getRpcUrl()).thenReturn("https://rpc.example.invalid");
        when(blockchainConfig.getContractAddress()).thenReturn("0x1111111111111111111111111111111111111111");

        ConsensusServicesInitializer initializer = new ConsensusServicesInitializer(
            () -> blockchainConfig,
            ignored -> mock(EvmBridge.class),
            () -> mock(BeaconChainClient.class),
            (evmBridge, raftAppendCallback, backpressureManager, beaconClient, proposalPersistenceDir) ->
                mock(ProposalQueueManagerOptimized.class),
            () -> ConfigProxy.defaults(ProposalQueueTuningConfig.class)
        );

        try {
            initializer.initialize(
                testContext.aeronEngine,
                testContext.httpServer,
                testContext.wallet,
                testContext.storeDir.toString(),
                "0xcluster"
            );
            fail("Expected mainnet mode to be rejected for v1");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("MAINNET mode is disabled"));
        }
    }

    @Test
    public void testInitializeRejectsSepoliaWithoutRpcUrl() throws Exception {
        TestContext testContext = newTestContext();
        BlockchainConfig blockchainConfig = mock(BlockchainConfig.class);
        when(blockchainConfig.isMockMode()).thenReturn(false);
        when(blockchainConfig.getNetwork()).thenReturn("sepolia");
        when(blockchainConfig.getMode()).thenReturn(BlockchainConfig.Mode.SEPOLIA);
        when(blockchainConfig.getRpcUrl()).thenReturn(null);
        when(blockchainConfig.getContractAddress()).thenReturn("0x1111111111111111111111111111111111111111");

        ConsensusServicesInitializer initializer = new ConsensusServicesInitializer(
            () -> blockchainConfig,
            ignored -> mock(EvmBridge.class),
            () -> mock(BeaconChainClient.class),
            (evmBridge, raftAppendCallback, backpressureManager, beaconClient, proposalPersistenceDir) ->
                mock(ProposalQueueManagerOptimized.class),
            () -> ConfigProxy.defaults(ProposalQueueTuningConfig.class)
        );

        try {
            initializer.initialize(
                testContext.aeronEngine,
                testContext.httpServer,
                testContext.wallet,
                testContext.storeDir.toString(),
                "0xcluster"
            );
            fail("Expected sepolia mode without RPC URL to be rejected");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Chain-backed modes require rpc.url"));
        }
    }

    @Test
    public void testInitializeRejectsSepoliaPlaceholderContract() throws Exception {
        TestContext testContext = newTestContext();
        BlockchainConfig blockchainConfig = mock(BlockchainConfig.class);
        when(blockchainConfig.isMockMode()).thenReturn(false);
        when(blockchainConfig.getNetwork()).thenReturn("sepolia");
        when(blockchainConfig.getMode()).thenReturn(BlockchainConfig.Mode.SEPOLIA);
        when(blockchainConfig.getRpcUrl()).thenReturn("https://rpc.example.invalid");
        when(blockchainConfig.getContractAddress()).thenReturn("0x742d35Cc6634C0532925a3b844Bc9e7595f0bEb0");

        ConsensusServicesInitializer initializer = new ConsensusServicesInitializer(
            () -> blockchainConfig,
            ignored -> mock(EvmBridge.class),
            () -> mock(BeaconChainClient.class),
            (evmBridge, raftAppendCallback, backpressureManager, beaconClient, proposalPersistenceDir) ->
                mock(ProposalQueueManagerOptimized.class),
            () -> ConfigProxy.defaults(ProposalQueueTuningConfig.class)
        );

        try {
            initializer.initialize(
                testContext.aeronEngine,
                testContext.httpServer,
                testContext.wallet,
                testContext.storeDir.toString(),
                "0xcluster"
            );
            fail("Expected placeholder Sepolia contract to be rejected");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("example and zero-address defaults are not valid"));
        }
    }

    @Test
    public void testRaftAppendCallbackForwardsIngressOperationsToAeronEngine() throws Exception {
        TestContext testContext = newTestContext();
        BlockchainConfig blockchainConfig = mock(BlockchainConfig.class);
        when(blockchainConfig.isMockMode()).thenReturn(true);
        when(blockchainConfig.getNetwork()).thenReturn("mock");
        when(blockchainConfig.getMode()).thenReturn(BlockchainConfig.Mode.MOCK);
        when(blockchainConfig.getContractAddress()).thenReturn("0xabc");
        MutationAuditMetadata writeAudit = writeAudit("proposal-2");
        MutationAuditMetadata deleteAudit = deleteAudit("proposal-3");
        when(testContext.aeronEngine.sendWriteThroughIngress(
            "0xwallet", "/content", "text/plain", "body", "sig", "blob-2", "image/png", writeAudit))
            .thenReturn(true);
        when(testContext.aeronEngine.sendDeleteThroughIngress("0xwallet", "/content", "sig", deleteAudit))
            .thenReturn(true);

        ProposalQueueManagerOptimized proposalQueueManager = mock(ProposalQueueManagerOptimized.class);
        RecordingProposalQueueManagerFactory proposalFactory =
            new RecordingProposalQueueManagerFactory(proposalQueueManager);
        when(testContext.aeronEngine.sendWriteBatchThroughIngress(proposalFactory.batchProposals)).thenReturn(2);

        ConsensusServicesInitializer initializer = new ConsensusServicesInitializer(
            () -> blockchainConfig,
            ignored -> mock(EvmBridge.class),
            () -> mock(BeaconChainClient.class),
            proposalFactory,
            () -> ConfigProxy.defaults(ProposalQueueTuningConfig.class)
        );

        initializer.initialize(
            testContext.aeronEngine,
            testContext.httpServer,
            testContext.wallet,
            testContext.storeDir.toString(),
            "0xcluster"
        );

        RaftAppendCallback callback = proposalFactory.raftAppendCallback;
        assertTrue(callback.tryAppendProposalWithId(
            "proposal-2", "0xwallet", "/content", "text/plain", "body", "sig", "blob-2", "image/png",
            writeAudit));
        assertTrue(callback.tryAppendDeleteProposalWithId("proposal-3", "0xwallet", "/content", "sig", deleteAudit));
        assertEquals(2, callback.appendProposalBatch(proposalFactory.batchProposals));

        verify(testContext.aeronEngine).sendWriteThroughIngress(
            "0xwallet", "/content", "text/plain", "body", "sig", "blob-2", "image/png", writeAudit);
        verify(testContext.aeronEngine).sendDeleteThroughIngress("0xwallet", "/content", "sig", deleteAudit);
        verify(testContext.aeronEngine).sendWriteBatchThroughIngress(proposalFactory.batchProposals);
    }

    private static MutationAuditMetadata writeAudit(String proposalId) {
        return MutationAuditMetadata.write(null, null, proposalId, null, null, null, null);
    }

    private static MutationAuditMetadata deleteAudit(String proposalId) {
        return MutationAuditMetadata.delete(null, null, proposalId, null, null, null, null);
    }

    private TestContext newTestContext() throws Exception {
        Path storeDir = tempFolder.newFolder("store").toPath();
        ServerContext serverContext = new ServerContext(
            mock(FileStore.class),
            mock(NodeStore.class),
            storeDir,
            "http://self"
        );
        SegmentHttpServer httpServer = mock(SegmentHttpServer.class);
        when(httpServer.getContext()).thenReturn(serverContext);

        EthereumWallet wallet = mock(EthereumWallet.class);
        String walletAddress = "0x1234567890abcdef1234567890abcdef12345678";
        when(wallet.getWalletAddress()).thenReturn(walletAddress);

        AeronConsensusEngine aeronEngine = mock(AeronConsensusEngine.class);
        return new TestContext(storeDir, serverContext, httpServer, wallet, walletAddress, aeronEngine);
    }

    private static final class TestContext {
        private final Path storeDir;
        private final ServerContext serverContext;
        private final SegmentHttpServer httpServer;
        private final EthereumWallet wallet;
        private final String walletAddress;
        private final AeronConsensusEngine aeronEngine;

        private TestContext(Path storeDir,
                            ServerContext serverContext,
                            SegmentHttpServer httpServer,
                            EthereumWallet wallet,
                            String walletAddress,
                            AeronConsensusEngine aeronEngine) {
            this.storeDir = storeDir;
            this.serverContext = serverContext;
            this.httpServer = httpServer;
            this.wallet = wallet;
            this.walletAddress = walletAddress;
            this.aeronEngine = aeronEngine;
        }
    }

    private static final class RecordingProposalQueueManagerFactory
            implements ConsensusServicesInitializer.ProposalQueueManagerFactory {
        private final ProposalQueueManagerOptimized proposalQueueManager;
        private final List<QueuedProposal> batchProposals = Arrays.asList(
            mock(QueuedProposal.class),
            mock(QueuedProposal.class)
        );
        private RaftAppendCallback raftAppendCallback;
        private BackpressureManager backpressureManager;
        private BeaconChainClient beaconClient;
        private String proposalPersistenceDir;

        private RecordingProposalQueueManagerFactory(ProposalQueueManagerOptimized proposalQueueManager) {
            this.proposalQueueManager = proposalQueueManager;
        }

        @Override
        public ProposalQueueManagerOptimized create(EvmBridge evmBridge,
                                                    RaftAppendCallback raftAppendCallback,
                                                    BackpressureManager backpressureManager,
                                                    BeaconChainClient beaconClient,
                                                    String proposalPersistenceDir) {
            this.raftAppendCallback = raftAppendCallback;
            this.backpressureManager = backpressureManager;
            this.beaconClient = beaconClient;
            this.proposalPersistenceDir = proposalPersistenceDir;
            return proposalQueueManager;
        }
    }

}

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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterLauncher;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterService;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronConsensusEngine;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.leader.ValidatorRole;
import org.apache.jackrabbit.oak.segment.consensus.security.EthereumWallet;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.SegmentHttpServer;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class ConsensusStartupCoordinatorTest {

    @Rule
    public final ValidatorConfigurationRule rule = new ValidatorConfigurationRule();

    private final ConsensusStartupCoordinator coordinator = new ConsensusStartupCoordinator();

    @Test
    public void testInitializeStartsClusterAndConsensusServicesWhenEnabled() throws Exception {
        TestContext testContext = newTestContext();
        AeronClusterConfig config = mock(AeronClusterConfig.class);
        when(config.enabled()).thenReturn(true);
        when(config.selfUrl()).thenReturn("http://validator-0:8090");
        when(config.peerUrls()).thenReturn(new String[] {"http://validator-1:8090", "http://validator-2:8090"});
        when(config.observeElections()).thenReturn(true);
        when(config.logClusterStateDetails()).thenReturn(true);

        AeronClusterService clusterService = mock(AeronClusterService.class);
        AeronClusterLauncher launcher = mock(AeronClusterLauncher.class);
        AeronConsensusEngine aeronEngine = mock(AeronConsensusEngine.class);
        when(aeronEngine.getCurrentRole()).thenReturn(ValidatorRole.LEADER);
        when(aeronEngine.getCurrentLeader()).thenReturn("http://validator-0:8090");
        when(aeronEngine.getCurrentEthereumEpoch()).thenReturn(42);

        AeronClusterStartupResult startupResult = new AeronClusterStartupResult(
            aeronEngine,
            launcher,
            Arrays.asList("validator-0", "validator-1", "validator-2"),
            7
        );
        when(clusterService.startCluster(
            testContext.fileStore,
            testContext.nodeStore,
            testContext.httpServer,
            testContext.wallet,
            "/tmp/test-store",
            testContext.blobStore,
            "http://validator-0:8090",
            Arrays.asList("http://validator-1:8090", "http://validator-2:8090"),
            true,
            true
        )).thenReturn(startupResult);

        ConsensusServicesInitializer initializer = mock(ConsensusServicesInitializer.class);
        when(testContext.componentFactory.createConsensusServicesInitializer()).thenReturn(initializer);

        ConsensusStartupCoordinator.StartupOutcome outcome = coordinator.initialize(
            new ConsensusStartupCoordinator.StartupContext(
                8090,
                testContext.fileStore,
                testContext.nodeStore,
                testContext.httpServer,
                testContext.wallet,
                "/tmp/test-store",
                testContext.blobStore,
                clusterService,
                testContext.componentFactory,
                "0xcluster",
                config
            )
        );

        assertEquals(ConsensusStartupCoordinator.StartupDisposition.INITIALIZED, outcome.disposition());
        assertEquals("http://validator-0:8090", outcome.selfUrl());
        assertEquals(Arrays.asList("http://validator-1:8090", "http://validator-2:8090"), outcome.peerUrls());
        assertSame(clusterService, outcome.aeronClusterService());
        assertSame(launcher, outcome.launcher());
        verify(initializer).initialize(
            aeronEngine,
            testContext.httpServer,
            testContext.wallet,
            "/tmp/test-store",
            "0xcluster"
        );
    }

    @Test
    public void testInitializeBuildsStandaloneServiceWhenCurrentServiceMissing() throws Exception {
        rule.set(AeronClusterConfig.class, "enabled", true);
        rule.set(AeronClusterConfig.class, "selfUrl", "http://validator-0:8090");
        rule.set(AeronClusterConfig.class, "peerUrls", List.of("http://validator-1:8090", "http://validator-2:8090"));

        TestContext testContext = newTestContext();

        AeronClusterService clusterService = mock(AeronClusterService.class);
        when(testContext.componentFactory.createAeronClusterService()).thenReturn(clusterService);

        AeronClusterStartupResult startupResult = new AeronClusterStartupResult(
            mock(AeronConsensusEngine.class),
            mock(AeronClusterLauncher.class),
            Collections.singletonList("validator-0"),
            1
        );
        when(clusterService.startCluster(
            testContext.fileStore,
            testContext.nodeStore,
            testContext.httpServer,
            testContext.wallet,
            "/tmp/test-store",
            testContext.blobStore,
            "http://validator-0:8090",
            Arrays.asList("http://validator-1:8090", "http://validator-2:8090"),
            false,
            false
        )).thenReturn(startupResult);
        when(testContext.componentFactory.createConsensusServicesInitializer())
            .thenReturn(mock(ConsensusServicesInitializer.class));

        ConsensusStartupCoordinator.StartupOutcome outcome = coordinator.initialize(
            new ConsensusStartupCoordinator.StartupContext(
                8090,
                testContext.fileStore,
                testContext.nodeStore,
                testContext.httpServer,
                testContext.wallet,
                "/tmp/test-store",
                testContext.blobStore,
                null,
                testContext.componentFactory,
                "0xcluster",
                null
            )
        );

        assertSame(clusterService, outcome.aeronClusterService());
        assertEquals(Arrays.asList("http://validator-1:8090", "http://validator-2:8090"), outcome.peerUrls());
        verify(testContext.componentFactory).createAeronClusterService();
    }

    @Test
    public void testInitializeReturnsDisabledWhenAeronConfigDisabled() throws Exception {
        rule.set(AeronClusterConfig.class, "enabled", false);
        rule.set(AeronClusterConfig.class, "selfUrl", "http://validator-0:8090");
        rule.set(AeronClusterConfig.class, "peerUrls", List.of("http://validator-1:8090"));

        TestContext testContext = newTestContext();

        ConsensusStartupCoordinator.StartupOutcome outcome = coordinator.initialize(
            new ConsensusStartupCoordinator.StartupContext(
                8090,
                testContext.fileStore,
                testContext.nodeStore,
                testContext.httpServer,
                testContext.wallet,
                "/tmp/test-store",
                testContext.blobStore,
                null,
                testContext.componentFactory,
                "0xcluster",
                null
            )
        );

        assertEquals(ConsensusStartupCoordinator.StartupDisposition.DISABLED, outcome.disposition());
        assertEquals("http://validator-0:8090", outcome.selfUrl());
        assertEquals(Collections.singletonList("http://validator-1:8090"), outcome.peerUrls());
        assertTrue(outcome.peerUrls().contains("http://validator-1:8090"));
        verifyNoInteractions(testContext.componentFactory);
    }

    private static TestContext newTestContext() {
        return new TestContext(
            mock(FileStore.class),
            mock(NodeStore.class),
            mock(SegmentHttpServer.class),
            mock(EthereumWallet.class),
            mock(BlobStore.class),
            mock(GlobalStoreServerComponentFactory.class)
        );
    }

    private static final class TestContext {
        private final FileStore fileStore;
        private final NodeStore nodeStore;
        private final SegmentHttpServer httpServer;
        private final EthereumWallet wallet;
        private final BlobStore blobStore;
        private final GlobalStoreServerComponentFactory componentFactory;

        private TestContext(FileStore fileStore,
                            NodeStore nodeStore,
                            SegmentHttpServer httpServer,
                            EthereumWallet wallet,
                            BlobStore blobStore,
                            GlobalStoreServerComponentFactory componentFactory) {
            this.fileStore = fileStore;
            this.nodeStore = nodeStore;
            this.httpServer = httpServer;
            this.wallet = wallet;
            this.blobStore = blobStore;
            this.componentFactory = componentFactory;
        }
    }
}

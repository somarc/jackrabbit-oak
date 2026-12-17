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

import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.security.EthereumWallet;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.SegmentHttpServer;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.osgi.service.component.annotations.Component;

@Component(service = GlobalStoreServerComponentFactory.class, immediate = true)
public final class DefaultGlobalStoreServerComponentFactory implements GlobalStoreServerComponentFactory {

    public static final DefaultGlobalStoreServerComponentFactory INSTANCE = new DefaultGlobalStoreServerComponentFactory();

    private DefaultGlobalStoreServerComponentFactory() {
        // singleton
    }

    @Override
    public EthereumWallet createEthereumWallet(String keystorePath) throws Exception {
        return new EthereumWallet(keystorePath);
    }

    @Override
    public org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterService createAeronClusterService() {
        org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterService service =
            new org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterService();
        service.activate(ValidatorConfiguration.current()
            .get(org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig.class));
        return service;
    }

    @Override
    public SegmentHttpServer createHttpServer(java.io.File storeDir, int port, FileStore fileStore, NodeStore nodeStore) {
        return new SegmentHttpServer(storeDir, port, fileStore, nodeStore);
    }

    @Override
    public GenesisInitializer createGenesisInitializer(NodeStore nodeStore, FileStore fileStore, BlobStore blobStore, String selfUrl) {
        return new GenesisInitializer(nodeStore, fileStore, blobStore);
    }

    @Override
    public ConsensusServicesInitializer createConsensusServicesInitializer() {
        return new ConsensusServicesInitializer();
    }
}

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
package org.apache.jackrabbit.oak.segment.http.server.handlers;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Paths;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class BlockchainConfigApiHandlerTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Before
    public void setUp() {
        BlockchainConfig.reset();
    }

    @After
    public void tearDown() {
        BlockchainConfig.reset();
    }

    @Test
    public void testHandleReturnsSepoliaConfig() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "sepolia");
        config.set(BlockchainConfigTuningConfig.class, "rpc.url", "https://example.invalid/rpc");
        config.set(BlockchainConfigTuningConfig.class, "gas.price.gwei", 3);
        BlockchainConfig.reset();

        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        ServerContext context = new ServerContext(mock(FileStore.class), mock(NodeStore.class),
            Paths.get("/tmp/store"), "http://validator-1:8090");

        BlockchainConfigApiHandler handler = new BlockchainConfigApiHandler(context);
        handler.handle(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"mode\":\"sepolia\""));
        assertTrue(json.contains("\"settlement\":\"chain\""));
        assertTrue(json.contains("\"chainId\":11155111"));
        assertTrue(json.contains("\"rpcConfigured\":true"));
        assertTrue(!json.contains("https://example.invalid/rpc"));
        assertTrue(json.contains("\"validatorUrl\":\"http://validator-1:8090\""));
        assertTrue(json.contains("\"configSource\":"));
        assertTrue(json.contains("\"gasModel\":"));
        assertTrue(json.contains("\"releasePolicy\":"));
        assertTrue(json.contains("\"schedulerModel\":\"adaptive-capacity\""));
        assertTrue(json.contains("\"gasPriceGwei\":3"));
        assertTrue(json.contains("\"estimatedTotalWei\":"));
        assertTrue(json.contains("\"proposalKinds\":"));
        assertTrue(json.contains("\"WRITE\":"));
        assertTrue(json.contains("\"DELETE\":"));
        assertTrue(json.contains("\"releaseBehavior\":\"Additive content mutation. Verified proposals are scheduled adaptively under Aeron backpressure.\""));
        assertTrue(json.contains("\"releaseBehavior\":\"Removes the content node. Space is reclaimed by Oak's own GC; there is no GC payment.\""));
        assertTrue(json.contains("\"maxDelay\":\"Adaptive (no fixed epoch wait)\""));
    }

    @Test
    public void testHandleReportsSimulatedSettlementAndNoContractInMock() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        BlockchainConfig.reset();
        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        new BlockchainConfigApiHandler(new ServerContext(mock(FileStore.class), mock(NodeStore.class),
            Paths.get("/tmp/store"), "http://validator-1:8090")).handle(response);

        String json = body.toString();
        assertTrue(json, json.contains("\"settlement\":\"simulated\""));
        assertTrue(json, json.contains("\"contractAddress\":\"0x0000000000000000000000000000000000000000\""));
        assertTrue(json, !json.contains("0x742d35Cc6634C0532925a3b844Bc9e7595f0bEb0"));
    }

    @Test
    public void testHandleReportsLocalChainIdFromTheMode() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "local");
        BlockchainConfig.reset();

        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        ServerContext context = new ServerContext(mock(FileStore.class), mock(NodeStore.class),
            Paths.get("/tmp/store"), "http://validator-1:8090");

        new BlockchainConfigApiHandler(context).handle(response);

        String json = body.toString();
        assertTrue(json, json.contains("\"mode\":\"local\""));
        assertTrue(json, json.contains("\"chainId\":31337"));
        assertTrue(json, json.contains("\"requiresMetaMask\":true"));
    }
}

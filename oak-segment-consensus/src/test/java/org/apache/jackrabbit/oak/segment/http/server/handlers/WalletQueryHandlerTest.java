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

import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.segment.consensus.mount.MountReadFailures;
import org.apache.jackrabbit.oak.segment.consensus.mount.RemoteMountStatus;
import org.apache.jackrabbit.oak.segment.consensus.mount.RemoteMounts;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.spi.commit.CommitInfo;
import org.apache.jackrabbit.oak.spi.commit.EmptyHook;
import org.apache.jackrabbit.oak.spi.state.NodeBuilder;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.junit.Test;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class WalletQueryHandlerTest {

    private static final String WALLET_1 = "0x1234567890abcdef1234567890abcdef12345678";
    private static final String WALLET_2 = "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd";

    @Test
    public void testHandleWalletContentRequiresWalletParameter() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        HttpServletRequest request = mock(HttpServletRequest.class);

        WalletQueryHandler handler = new WalletQueryHandler(newContext(new MemoryNodeStore()));
        handler.handleWalletContent(request, response);

        verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString().contains("Missing wallet parameter"));
    }

    @Test
    public void testHandleWalletContentReturnsContentItems() throws Exception {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        seedWallet(nodeStore, WALLET_1, 2L, 7L);

        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("wallet")).thenReturn(WALLET_1);

        WalletQueryHandler handler = new WalletQueryHandler(newContext(nodeStore));
        handler.handleWalletContent(request, response);

        verify(response).setContentType("application/json");
        String json = body.toString();
        assertTrue(json.contains("\"content\":["));
        assertTrue(json, json.contains("{\"name\":\"doc-1\",\"collection\":\"fragment\",\"contentType\":\"fragment\","
            + "\"timestamp\":300,\"message\":\"hello\"}"));
    }

    @Test
    public void testHandleWalletContentIncludesOrganizationContent() throws Exception {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        seedWallet(nodeStore, WALLET_1, 2L, 7L);
        String[] levels = WalletPathUtil.getShardLevels(WALLET_1);
        NodeBuilder root = nodeStore.getRoot().builder();
        root.child("oak-chain").child(levels[0]).child(levels[1]).child(levels[2]).child(WALLET_1)
            .child("Acme").child("content").child("page").child("page-1")
            .setProperty(RecordContract.CONTENT_TYPE, "page")
            .setProperty("jcr:created", RecordContract.date(400L), Type.DATE);
        nodeStore.merge(root, EmptyHook.INSTANCE, CommitInfo.EMPTY);
        StringWriter body = new StringWriter();
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("wallet")).thenReturn(WALLET_1);

        new WalletQueryHandler(newContext(nodeStore)).handleWalletContent(request, responseWithBody(body));

        String json = body.toString();
        assertTrue(json, json.contains("\"name\":\"doc-1\""));
        assertTrue(json, json.contains("{\"name\":\"page-1\",\"collection\":\"page\",\"organization\":\"Acme\",\"contentType\":\"page\",\"timestamp\":400"));
    }

    @Test
    public void testWalletReadsAnswerServiceUnavailableWhenServingRemoteMountIsDown() throws Exception {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        seedWallet(nodeStore, WALLET_1, 2L, 7L);
        ServerContext context = newContext(nodeStore);
        RemoteMounts remoteMounts = mock(RemoteMounts.class);
        when(remoteMounts.unavailableFor(WalletPathUtil.getShardRoot(WALLET_1))).thenReturn(UNAVAILABLE);
        context.remoteMounts = remoteMounts;
        WalletQueryHandler handler = new WalletQueryHandler(context);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("wallet")).thenReturn(WALLET_1);

        StringWriter contentBody = new StringWriter();
        HttpServletResponse contentResponse = responseWithBody(contentBody);
        handler.handleWalletContent(request, contentResponse);

        verify(contentResponse).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        assertTrue(contentBody.toString().contains("\"code\":\"mount_unavailable\""));
        assertTrue(contentBody.toString().contains("http://cluster-b:8190"));
        assertFalse(contentBody.toString().contains("\"content\":["));
    }

    private static final RemoteMountStatus UNAVAILABLE = new RemoteMountStatus(
        "http://cluster-b:8190", "00-ff", false, false, "OPEN", null, null, "connection refused");

    @Test
    public void testAReadFailureIsAnErrorNotAnEmptyListing() throws Exception {
        NodeStore failing = mock(NodeStore.class);
        when(failing.getRoot()).thenThrow(new IllegalStateException("Segment not found"));
        ServerContext context = new ServerContext(mock(FileStore.class), failing, Paths.get("/tmp/store"),
            "http://localhost:8090");
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("wallet")).thenReturn(WALLET_1);

        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        new WalletQueryHandler(context).handleWalletContent(request, response);
        verify(response).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        assertFalse(body.toString().contains("\"content\""));

        RemoteMounts mounts = mock(RemoteMounts.class);
        when(mounts.reportReadFailures(anyList())).thenReturn(true);
        MountReadFailures.begin(mounts);
        try {
            MountReadFailures.record("http://cluster-b:8090", MountReadFailures.Kind.MISSING, "segment gone");
            StringWriter remoteBody = new StringWriter();
            HttpServletResponse remote = responseWithBody(remoteBody);
            new WalletQueryHandler(context).handleWalletContent(request, remote);
            verify(remote).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            assertTrue(remoteBody.toString().contains("\"code\":\"mount_stale\""));
        } finally {
            MountReadFailures.end();
        }
    }

    @Test
    public void testAWalletTooShortToShardIsABadRequest() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("wallet")).thenReturn("0x12");
        WalletQueryHandler handler = new WalletQueryHandler(newContext(new MemoryNodeStore()));

        HttpServletResponse content = responseWithBody(new StringWriter());
        handler.handleWalletContent(request, content);
        verify(content).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    }

    private static ServerContext newContext(MemoryNodeStore nodeStore) {
        return new ServerContext(
            mock(FileStore.class),
            nodeStore,
            Paths.get("/tmp/store"),
            "http://localhost:8090"
        );
    }

    private static HttpServletResponse responseWithBody(StringWriter body) throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        return response;
    }

    private static void seedWallet(MemoryNodeStore nodeStore, String wallet, long contentCount, long totalWrites) throws Exception {
        String[] levels = WalletPathUtil.getShardLevels(wallet);
        NodeBuilder root = nodeStore.getRoot().builder();
        NodeBuilder walletNode = root.child("oak-chain")
            .child(levels[0])
            .child(levels[1])
            .child(levels[2])
            .child(wallet);
        walletNode.setProperty(RecordContract.CONTENT_COUNT, contentCount);
        walletNode.setProperty(RecordContract.TOTAL_WRITES, totalWrites);
        walletNode.setProperty("jcr:created", RecordContract.date(100L), Type.DATE);
        walletNode.setProperty("jcr:lastModified", RecordContract.date(200L), Type.DATE);
        walletNode.child("content").child("fragment").child("doc-1")
            .setProperty(RecordContract.CONTENT_TYPE, "fragment")
            .setProperty("jcr:created", RecordContract.date(300L), Type.DATE)
            .setProperty(RecordContract.MESSAGE, "hello");
        nodeStore.merge(root, EmptyHook.INSTANCE, CommitInfo.EMPTY);
    }
}

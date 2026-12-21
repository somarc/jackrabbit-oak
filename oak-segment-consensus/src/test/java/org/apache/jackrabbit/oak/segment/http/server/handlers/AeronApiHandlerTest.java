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

import com.sun.net.httpserver.HttpServer;
import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.cluster.service.Cluster;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterLauncher;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronConsensusEngine;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronPrometheusMetrics;
import org.apache.jackrabbit.oak.segment.consensus.aeron.CrashHandler;
import org.apache.jackrabbit.oak.segment.consensus.aeron.LeadershipChange;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.Test;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AeronApiHandlerTest {

    @Test
    public void testGetClusterStateDataEnrichesStateAndSelfMember() {
        ServerContext context = newContext();
        AeronConsensusEngine engine = baseEngine();
        context.aeronConsensusEngine = engine;

        CrashHandler crashHandler = mock(CrashHandler.class);
        when(crashHandler.hasCrashed()).thenReturn(false);
        when(crashHandler.getCrashCount()).thenReturn(0);
        when(crashHandler.shouldForceBootstrap()).thenReturn(false);
        AeronClusterLauncher launcher = mock(AeronClusterLauncher.class);
        when(launcher.getCrashHandler()).thenReturn(crashHandler);
        context.aeronClusterLauncher = launcher;

        AeronApiHandler handler = new AeronApiHandler(context);
        Map<String, Object> state = handler.getClusterStateData();

        assertNotNull(state);
        assertEquals("oak-consensus-cluster", state.get("clusterId"));
        assertEquals(2, state.get("nodeId"));

        @SuppressWarnings("unchecked")
        Map<String, Object> validatorIdentity = (Map<String, Object>) state.get("validatorIdentity");
        assertEquals("0x2222222222222222222222222222222222222222", validatorIdentity.get("walletAddress"));
        assertEquals("0xabc123", validatorIdentity.get("publicKey"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> members = (List<Map<String, Object>>) state.get("members");
        assertEquals("0x2222222222222222222222222222222222222222", members.get(0).get("walletAddress"));
        assertEquals("0xabc123", members.get(0).get("publicKey"));

        @SuppressWarnings("unchecked")
        Map<String, Object> mediaDriver = (Map<String, Object>) state.get("mediaDriver");
        assertEquals("HEALTHY", mediaDriver.get("status"));

        @SuppressWarnings("unchecked")
        Map<String, Object> quorum = (Map<String, Object>) state.get("quorum");
        assertEquals(2, quorum.get("required"));
        assertEquals(3, quorum.get("current"));
        assertEquals(true, quorum.get("hasQuorum"));

        @SuppressWarnings("unchecked")
        Map<String, Object> health = (Map<String, Object>) state.get("health");
        assertEquals("HEALTHY", health.get("status"));
        assertEquals(true, health.get("mediaDriverHealthy"));
    }

    @Test
    public void testHandleClusterStateReturnsServiceUnavailableWithoutEngine() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);

        AeronApiHandler handler = new AeronApiHandler(newContext());
        handler.handleClusterState(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("\"code\":\"service_unavailable\""));
        assertTrue(json.contains("\"error\":\"Aeron Cluster consensus not configured\""));
    }

    @Test
    public void testGetClusterStateDataUsesFallbacksWhenNativeStateIsSparse() {
        ServerContext context = newContext();
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        Map<String, Object> nativeState = new HashMap<>();
        nativeState.put("memberId", "not-a-number");
        nativeState.put("memberCount", 3);
        nativeState.put("reachableCount", 7);
        when(engine.getNativeClusterState()).thenReturn(nativeState);
        when(engine.getWalletAddress()).thenReturn(null);
        when(engine.getPublicKeyHex()).thenReturn(null);
        when(engine.getReachableValidatorCount()).thenReturn(1);
        context.aeronConsensusEngine = engine;

        AeronClusterLauncher launcher = mock(AeronClusterLauncher.class);
        when(launcher.getCrashHandler()).thenReturn(null);
        context.aeronClusterLauncher = launcher;
        context.aeronPrometheusMetrics = mock(AeronPrometheusMetrics.class);

        AeronApiHandler handler = new AeronApiHandler(context);
        Map<String, Object> state = handler.getClusterStateData();

        assertNotNull(state);
        assertEquals(2, state.get("nodeId"));
        assertFalse(state.containsKey("validatorIdentity"));
        assertEquals(7, state.get("reachableCount"));

        @SuppressWarnings("unchecked")
        Map<String, Object> mediaDriver = (Map<String, Object>) state.get("mediaDriver");
        assertEquals("UNKNOWN", mediaDriver.get("status"));

        @SuppressWarnings("unchecked")
        Map<String, Object> aeronMetrics = (Map<String, Object>) state.get("aeronMetrics");
        assertEquals(true, aeronMetrics.get("available"));

        @SuppressWarnings("unchecked")
        Map<String, Object> health = (Map<String, Object>) state.get("health");
        assertEquals("DEGRADED", health.get("status"));
        assertEquals(false, health.get("mediaDriverHealthy"));
    }

    @Test
    public void testGetClusterStateDataReturnsNullWhenNativeStateMissing() {
        ServerContext context = newContext();
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.getNativeClusterState()).thenReturn(null);
        context.aeronConsensusEngine = engine;

        AeronApiHandler handler = new AeronApiHandler(context);
        assertEquals(null, handler.getClusterStateData());
    }

    @Test
    public void testValidatorIdentitiesDataReturnsSelfIdentity() throws Exception {
        ServerContext context = newContext();
        context.aeronConsensusEngine = baseEngine();

        String json = JsonOutputUtil.toJson(new AeronApiHandler(context).getValidatorIdentitiesData());
        assertTrue(json.contains("\"totalValidators\":1"));
        assertTrue(json.contains("\"knownWallets\":1"));
        assertTrue(json.contains("\"walletAddress\":\"0x2222222222222222222222222222222222222222\""));
        assertTrue(json.contains("\"publicKey\":\"0xabc123\""));
    }

    @Test
    public void testValidatorIdentitiesDataIsNullWithoutEngine() throws Exception {
        assertNull(new AeronApiHandler(newContext()).getValidatorIdentitiesData());
    }

    @Test
    public void testGetValidatorIdentitiesDataIncludesRemoteFollowerIdentityAndSkipsBlankFollowers() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/aeron/cluster-state", exchange -> {
            byte[] body = ("{\"memberId\":7,\"role\":\"follower\",\"validatorIdentity\":{"
                + "\"walletAddress\":\"0x3333333333333333333333333333333333333333\","
                + "\"publicKey\":\"0xdef456\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(HttpServletResponse.SC_OK, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();

        try {
            ServerContext context = newContext();
            AeronConsensusEngine engine = baseEngine();
            when(engine.getAllFollowers()).thenReturn(Arrays.asList(null, "", "http://localhost:" + server.getAddress().getPort()));
            context.aeronConsensusEngine = engine;

            AeronApiHandler handler = new AeronApiHandler(context);
            Map<String, Object> payload = handler.getValidatorIdentitiesData();

            assertNotNull(payload);
            assertEquals(2, payload.get("totalValidators"));
            assertEquals(2L, payload.get("knownWallets"));

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> validators = (List<Map<String, Object>>) payload.get("validators");
            assertEquals(2, validators.size());
            Map<String, Object> remote = validators.get(1);
            assertEquals(7, remote.get("memberId"));
            assertEquals("FOLLOWER", remote.get("role"));
            assertEquals("ACTIVE", remote.get("status"));
            assertEquals("0x3333333333333333333333333333333333333333", remote.get("walletAddress"));
            assertEquals("0xdef456", remote.get("publicKey"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testHandleStatReturnsServiceUnavailableWithoutAeron() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);

        new AeronApiHandler(newContext()).handleStat(mock(HttpServletRequest.class), response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        assertTrue(body.toString().contains("\"error\":\"Aeron Cluster consensus not configured\""));
    }

    @Test
    public void testLocalScopeAnswersThisValidatorsOwnReadingWithoutAskingPeers() throws Exception {
        Path dir = Files.createTempDirectory("aeron-stat-local");
        try {
            ServerContext context = statContext(dir, Arrays.asList(
                statMember(0, "FOLLOWER", "http://127.0.0.1:8090"),
                statMember(1, "LEADER", "http://127.0.0.1:1")));
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getParameter("scope")).thenReturn("local");
            StringWriter body = new StringWriter();

            new AeronApiHandler(context).handleStat(request, responseWithBody(body));

            String json = body.toString();
            assertTrue(json.contains("\"member\":{\"memberId\":0,\"role\":\"FOLLOWER\",\"logPosition\":4096,\"appendPosition\":null}"));
            assertFalse(json.contains("\"members\""));
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void testStatDataReadsEveryMembersPositionAndPeerStreams() throws Exception {
        HttpServer current = HttpServer.create(new InetSocketAddress(0), 0);
        current.createContext("/v1/aeron/stat", exchange -> respond(exchange, "{\"data\":{\"member\":{\"memberId\":1,"
            + "\"role\":\"LEADER\",\"logPosition\":4096,\"appendPosition\":6144},\"streams\":[{\"id\":3,\"typeId\":12,\"sessionId\":77,"
            + "\"streamId\":108,\"channel\":\"aeron:udp?endpoint=127.0.0.1:9003\",\"value\":96}]}}"));
        current.start();
        HttpServer older = HttpServer.create(new InetSocketAddress(0), 0);
        older.createContext("/v1/aeron/cluster-state", exchange -> respond(exchange,
            "{\"memberId\":2,\"role\":\"FOLLOWER\",\"logPosition\":4000}"));
        older.start();
        Path dir = Files.createTempDirectory("aeron-stat");
        try {
            ServerContext context = statContext(dir, Arrays.asList(
                statMember(0, "FOLLOWER", "http://127.0.0.1:8090"),
                statMember(1, "FOLLOWER", "http://127.0.0.1:" + current.getAddress().getPort()),
                statMember(2, "FOLLOWER", "http://127.0.0.1:" + older.getAddress().getPort()),
                statMember(3, "FOLLOWER", "http://127.0.0.1:1")));

            Map<String, Object> stat = new AeronApiHandler(context).getStatData();

            assertEquals("aeron.stat.v1", stat.get("contractVersion"));
            assertEquals(4096L, ((Map<?, ?>) stat.get("cluster")).get("commitPosition"));
            assertEquals(0, ((Map<?, ?>) stat.get("member")).get("memberId"));
            List<?> members = (List<?>) stat.get("members");
            assertEquals(4, members.size());
            Map<?, ?> self = (Map<?, ?>) members.get(0);
            assertEquals(true, self.get("self"));
            assertEquals(4096L, self.get("logPosition"));
            Map<?, ?> leader = (Map<?, ?>) members.get(1);
            assertEquals("LEADER", leader.get("role"));
            assertEquals(true, leader.get("reachable"));
            assertEquals(4096L, ((Number) leader.get("logPosition")).longValue());
            assertEquals(6144L, ((Number) leader.get("appendPosition")).longValue());
            Map<?, ?> stream = (Map<?, ?>) ((List<?>) leader.get("streams")).get(0);
            assertEquals(77L, ((Number) stream.get("sessionId")).longValue());
            Map<?, ?> olderPeer = (Map<?, ?>) members.get(2);
            assertEquals(true, olderPeer.get("reachable"));
            assertEquals(4000L, ((Number) olderPeer.get("logPosition")).longValue());
            assertNull(olderPeer.get("streams"));
            Map<?, ?> down = (Map<?, ?>) members.get(3);
            assertEquals(false, down.get("reachable"));
            assertNull(down.get("logPosition"));
            assertNotNull(down.get("error"));
        } finally {
            current.stop(0);
            older.stop(0);
            Files.deleteIfExists(dir);
        }
    }

    private static ServerContext statContext(Path dir, List<Map<String, Object>> members) {
        CountersManager counters = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)), new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)));
        counters.newCounter("Cluster commit-pos:", AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID).set(4096);
        Aeron aeron = mock(Aeron.class);
        when(aeron.countersReader()).thenReturn(counters);
        AeronClusterLauncher launcher = mock(AeronClusterLauncher.class);
        when(launcher.getAeron()).thenReturn(aeron);
        when(launcher.getAeronDirectoryName()).thenReturn(dir.toString());
        when(launcher.getClusterDir()).thenReturn(dir.toFile());
        Map<String, Object> state = new HashMap<>();
        state.put("memberId", 0);
        state.put("role", "FOLLOWER");
        state.put("logPosition", 4096L);
        state.put("members", members);
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.getNativeClusterState()).thenReturn(state);
        ServerContext context = newContext();
        context.aeronConsensusEngine = engine;
        context.aeronClusterLauncher = launcher;
        return context;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(HttpServletResponse.SC_OK, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static Map<String, Object> statMember(int memberId, String role, String url) {
        Map<String, Object> member = new HashMap<>();
        member.put("memberId", memberId);
        member.put("role", role);
        member.put("url", url);
        return member;
    }

    @Test
    public void testHandleGetOpsClusterSnapshotReturnsServiceUnavailableWithoutCache() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);

        AeronApiHandler handler = new AeronApiHandler(newContext());
        handler.handleGetOpsClusterSnapshot(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("\"code\":\"service_unavailable\""));
        assertTrue(json.contains("\"error\":\"Aeron Cluster consensus not configured\""));
    }

    @Test
    public void testHandleGetOpsClusterSnapshotUsesCacheAndStaleFallback() throws Exception {
        ServerContext context = newContext();
        context.aeronConsensusEngine = baseEngine();
        AeronApiHandler handler = new AeronApiHandler(context);

        StringWriter firstBody = new StringWriter();
        HttpServletResponse firstResponse = responseWithBody(firstBody);
        handler.handleGetOpsClusterSnapshot(firstResponse);
        verify(firstResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(firstBody.toString().contains("\"contractVersion\":\"ops.v1\""));
        assertTrue(firstBody.toString().contains("\"hit\":false"));

        StringWriter secondBody = new StringWriter();
        HttpServletResponse secondResponse = responseWithBody(secondBody);
        handler.handleGetOpsClusterSnapshot(secondResponse);
        verify(secondResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(secondBody.toString().contains("\"hit\":true"));
        assertFalse(secondBody.toString().contains("\"degraded\":true"));

        ageSnapshotCache(handler, "clusterSnapshot", System.currentTimeMillis() - 5_000L);
        context.aeronConsensusEngine = null;

        StringWriter staleBody = new StringWriter();
        HttpServletResponse staleResponse = responseWithBody(staleBody);
        handler.handleGetOpsClusterSnapshot(staleResponse);
        verify(staleResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(staleBody.toString().contains("\"degraded\":true"));
        assertTrue(staleBody.toString().contains("\"degradedReason\":\"STALE_CACHE_FALLBACK\""));
        assertTrue(staleBody.toString().contains("\"hit\":true"));
    }

    @Test
    public void testHandleGetOpsReplicationSnapshotUsesCacheAndStaleFallback() throws Exception {
        ServerContext context = newContext();
        AeronConsensusEngine engine = baseEngine();
        Map<String, Object> lagStatus = new HashMap<>();
        lagStatus.put("healthy", true);
        lagStatus.put("replicationLag", 4);
        when(engine.getReplicationLagStatus()).thenReturn(lagStatus);
        context.aeronConsensusEngine = engine;

        AeronApiHandler handler = new AeronApiHandler(context);

        StringWriter firstBody = new StringWriter();
        HttpServletResponse firstResponse = responseWithBody(firstBody);
        handler.handleGetOpsReplicationSnapshot(firstResponse);
        verify(firstResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(firstBody.toString().contains("\"hit\":false"));
        assertTrue(firstBody.toString().contains("\"replicationLag\":4"));

        StringWriter secondBody = new StringWriter();
        HttpServletResponse secondResponse = responseWithBody(secondBody);
        handler.handleGetOpsReplicationSnapshot(secondResponse);
        verify(secondResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(secondBody.toString().contains("\"hit\":true"));

        ageSnapshotCache(handler, "replicationSnapshot", System.currentTimeMillis() - 5_000L);
        context.aeronConsensusEngine = null;

        StringWriter staleBody = new StringWriter();
        HttpServletResponse staleResponse = responseWithBody(staleBody);
        handler.handleGetOpsReplicationSnapshot(staleResponse);
        verify(staleResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(staleBody.toString().contains("\"degraded\":true"));
        assertTrue(staleBody.toString().contains("\"degradedReason\":\"STALE_CACHE_FALLBACK\""));
        assertTrue(staleBody.toString().contains("\"hit\":true"));
    }

    @Test
    public void testClusterStateCarriesTheLastTenLeadershipChanges() {
        ServerContext context = newContext();
        AeronConsensusEngine engine = baseEngine();
        when(engine.getLeadershipHistory(10)).thenReturn(Arrays.asList(
            new LeadershipChange(1234L, 5678L, Cluster.Role.LEADER, Cluster.Role.FOLLOWER, 7, 2, "http://validator-2:8090"),
            new LeadershipChange(1000L, -1L, Cluster.Role.FOLLOWER, null, 6, 2, "http://validator-2:8090")));
        context.aeronConsensusEngine = engine;

        Map<String, Object> state = new AeronApiHandler(context).getClusterStateData();

        verify(engine).getLeadershipHistory(10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history = (List<Map<String, Object>>) state.get("leadershipHistory");
        assertEquals(2, history.size());
        assertEquals(1234L, history.get(0).get("observedAtMs"));
        assertEquals(5678L, history.get(0).get("clusterTime"));
        assertEquals(7, history.get(0).get("term"));
        assertEquals("http://validator-2:8090", history.get(0).get("memberUrl"));
        assertEquals("FOLLOWER", history.get(0).get("previousRole"));
        assertEquals("LEADER", history.get(0).get("newRole"));
        assertEquals("UNKNOWN", history.get(1).get("previousRole"));
    }

    @Test
    public void testOpsReplicationSnapshotServesLagStatus() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        ServerContext context = newContext();
        AeronConsensusEngine engine = baseEngine();
        Map<String, Object> lagStatus = new HashMap<>();
        lagStatus.put("role", "FOLLOWER");
        lagStatus.put("replicationLag", 12);
        when(engine.getReplicationLagStatus()).thenReturn(lagStatus);
        context.aeronConsensusEngine = engine;

        new AeronApiHandler(context).handleGetOpsReplicationSnapshot(response);

        String json = body.toString();
        assertTrue(json, json.contains("\"contractVersion\":\"ops.v1\""));
        assertTrue(json, json.contains("\"replicationLag\":12"));
        assertTrue(json, json.contains("\"role\":\"FOLLOWER\""));
    }

    @Test
    public void testOpsReplicationSnapshotIsUnavailableWithoutEngine() throws Exception {
        HttpServletResponse response = responseWithBody(new StringWriter());

        new AeronApiHandler(newContext()).handleGetOpsReplicationSnapshot(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    }

    private static ServerContext newContext() {
        return new ServerContext(
            mock(FileStore.class),
            mock(NodeStore.class),
            Paths.get("/tmp/store"),
            "http://validator-2:8090"
        );
    }

    private static AeronConsensusEngine baseEngine() {
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.getNativeClusterState()).thenReturn(nativeClusterState());
        when(engine.getWalletAddress()).thenReturn("0x2222222222222222222222222222222222222222");
        when(engine.getPublicKeyHex()).thenReturn("0xabc123");
        when(engine.getReachableValidatorCount()).thenReturn(3);
        when(engine.getCurrentLeader()).thenReturn("http://validator-2:8090");
        when(engine.getAllFollowers()).thenReturn(new ArrayList<>());
        when(engine.isLeader()).thenReturn(false);
        return engine;
    }

    private static Map<String, Object> nativeClusterState() {
        Map<String, Object> state = new HashMap<>();
        state.put("role", "FOLLOWER");
        state.put("memberId", 2);
        state.put("clusterMemberCount", 3);
        List<Map<String, Object>> members = new ArrayList<>();
        Map<String, Object> self = new HashMap<>();
        self.put("url", "http://validator-2:8090");
        self.put("memberId", 2);
        members.add(self);
        Map<String, Object> peer = new HashMap<>();
        peer.put("url", "http://validator-1:8090");
        peer.put("memberId", 1);
        members.add(peer);
        state.put("members", members);
        return state;
    }

    private static HttpServletResponse responseWithBody(StringWriter body) throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        return response;
    }

    private static void ageSnapshotCache(Object handler, String cacheField, long sourceTimestampMs) throws Exception {
        Field field = handler.getClass().getDeclaredField(cacheField);
        field.setAccessible(true);
        Field timestamp = OpsSnapshotCache.class.getDeclaredField("sourceTimestampMs");
        timestamp.setAccessible(true);
        timestamp.setLong(field.get(handler), sourceTimestampMs);
    }
}

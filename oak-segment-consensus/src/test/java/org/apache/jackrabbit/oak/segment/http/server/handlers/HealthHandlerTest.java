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

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterLauncher;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronConsensusEngine;
import org.apache.jackrabbit.oak.segment.consensus.aeron.CrashHandler;
import org.apache.jackrabbit.oak.segment.consensus.aeron.MediaDriverHealthMonitor;
import org.apache.jackrabbit.oak.segment.consensus.federation.FederationCoordinator;
import org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcConfig;
import org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcMonitor;
import org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcScheduler;
import org.apache.jackrabbit.oak.segment.consensus.leader.ValidatorRole;
import org.apache.jackrabbit.oak.segment.consensus.mount.RemoteMountStatus;
import org.apache.jackrabbit.oak.segment.consensus.mount.RemoteMounts;
import org.apache.jackrabbit.oak.segment.consensus.sharding.ShardingRuntimeConfig;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.model.ClientRegistration;
import org.apache.jackrabbit.oak.segment.http.server.model.ValidatorRegistration;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.junit.Test;

import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

public class HealthHandlerTest {

    @Test
    public void testAddTarEntriesReturnsTarMetadata() throws Exception {
        Path dir = Files.createTempDirectory("health-tars");
        try {
            Files.write(dir.resolve("journal.log"), Arrays.asList(
                "seg-001 now",
                "seg-002 later",
                "seg-003 later"
            ));
            Files.write(dir.resolve("data00000a.tar"), new byte[16]);
            Files.write(dir.resolve("data00001a.tar"), new byte[32]);

            List<Map<String, Object>> entries = new ArrayList<>();
            HealthHandler.addTarEntries(dir, entries);

            String json = JsonOutputUtil.toJson(entries);
            assertTrue(json.contains("\"name\":\"data00000a.tar\""));
            assertTrue(json.contains("\"name\":\"data00001a.tar\""));
            assertTrue(json.contains("\"estimatedCount\":true"));
            assertTrue(json.contains("\"size\":16"));
            assertTrue(json.contains("\"size\":32"));
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    public void testHandleHealthHealthyWithoutEngine() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        ServerContext context = new ServerContext(mock(FileStore.class), mock(NodeStore.class),
            Paths.get("/tmp/store"), "http://localhost:8090");

        HealthHandler handler = new HealthHandler(
            context.fileStore,
            context.nodeStore,
            context.storeDirectory,
            Collections.emptyMap(),
            Collections.emptyMap(),
            context
        );

        handler.handleHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"status\":\"UP\""));
        assertFalse(json, json.contains("\"store\""));
        assertFalse(json, json.contains("\"internalIngressClient\""));
        assertFalse(json, json.contains("\"federation\""));
    }

    @Test
    public void testHandleHealthUnhealthyWithReason() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        ServerContext context = new ServerContext(mock(FileStore.class), mock(NodeStore.class),
            Paths.get("/tmp/store"), "http://localhost:8090");
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(false);
        when(engine.getUnhealthyReason()).thenReturn("no_leader");
        when(engine.getReachableValidatorCount()).thenReturn(0);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.getCurrentRole()).thenReturn(org.apache.jackrabbit.oak.segment.consensus.leader.ValidatorRole.FOLLOWER);
        when(engine.getCommittedHead()).thenReturn("");
        when(engine.getLatestHead()).thenReturn("");
        when(engine.getLatestEpochSeen()).thenReturn(-1);
        when(engine.getLastCommittedEpoch()).thenReturn(-1);
        context.aeronConsensusEngine = engine;

        HealthHandler handler = new HealthHandler(
            context.fileStore,
            context.nodeStore,
            context.storeDirectory,
            Collections.emptyMap(),
            Collections.emptyMap(),
            context
        );

        handler.handleHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("\"unhealthyReason\":\"no_leader\""));
        assertTrue(json.contains("\"clusterHealthy\":false"));
    }

    @Test
    public void testHandleLocalHealthIgnoresClusterQuorum() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        ServerContext context = new ServerContext(mock(FileStore.class), mock(NodeStore.class),
            Paths.get("/tmp/store"), "http://localhost:8090");
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.getCurrentRole()).thenReturn(ValidatorRole.LEADER);
        when(engine.isClusterHealthy()).thenReturn(false);
        context.aeronConsensusEngine = engine;

        HealthHandler handler = new HealthHandler(
            context.fileStore,
            context.nodeStore,
            context.storeDirectory,
            Collections.emptyMap(),
            Collections.emptyMap(),
            context
        );

        handler.handleLocalHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"scope\":\"local\""));
        assertTrue(json.contains("\"status\":\"UP\""));
        assertTrue(json.contains("\"currentRole\":\"LEADER\""));
    }

    @Test
    public void testHandleHealthIncludesBlobStoreAndCommitProgress() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));

        ServerContext context = newContext(Files.createTempDirectory("health-progress"));
        context.blobStoreType = "aws";
        context.blobStore = mock(org.apache.jackrabbit.oak.spi.blob.BlobStore.class);

        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(true);
        when(engine.getReachableValidatorCount()).thenReturn(3);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.getCurrentRole()).thenReturn(ValidatorRole.LEADER);
        when(engine.getCommittedHead()).thenReturn("committed-head");
        when(engine.getLatestHead()).thenReturn("latest-head");
        when(engine.getLatestEpochSeen()).thenReturn(12);
        when(engine.getLastCommittedEpoch()).thenReturn(11);
        context.aeronConsensusEngine = engine;

        HealthHandler handler = newHandler(context);
        handler.handleHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"blobStoreType\":\"aws\""));
        assertTrue(json.contains("\"blobStoreActive\":true"));
        assertTrue(json.contains("\"committedHead\":\"committed-head\""));
        assertTrue(json.contains("\"latestHead\":\"latest-head\""));
        assertTrue(json.contains("\"latestEpochSeen\":12"));
        assertTrue(json.contains("\"committedEpoch\":11"));
    }

    @Test
    public void testHandleClusterHealthUnavailableWithoutEngine() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        ServerContext context = newContext(Files.createTempDirectory("health-cluster-unavailable"));

        HealthHandler handler = newHandler(context);
        handler.handleClusterHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("\"status\":\"UNAVAILABLE\""));
        assertTrue(json.contains("\"reason\":\"cluster_not_initialized\""));
        assertTrue(json.contains("\"success\":false"));
    }

    @Test
    public void testHandleClusterHealthUnhealthyIncludesQuorumMetrics() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        ServerContext context = newContext(Files.createTempDirectory("health-cluster-unhealthy"));
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(false);
        when(engine.getUnhealthyReason()).thenReturn("session_timeout");
        when(engine.getReachableValidatorCount()).thenReturn(1);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.hasQuorum()).thenReturn(false);
        when(engine.getCurrentLeaderHint()).thenReturn("http://leader:8090");
        context.aeronConsensusEngine = engine;

        HealthHandler handler = newHandler(context);
        handler.handleClusterHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("\"status\":\"UNHEALTHY\""));
        assertTrue(json.contains("\"unhealthyReason\":\"session_timeout\""));
        assertTrue(json.contains("\"reachableCount\":1"));
        assertTrue(json.contains("\"hasQuorum\":false"));
        assertTrue(json.contains("\"leaderUrl\":\"http://leader:8090\""));
    }

    @Test
    public void testHandleClusterHealthHealthy() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        ServerContext context = newContext(Files.createTempDirectory("health-cluster-healthy"));
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(true);
        when(engine.getReachableValidatorCount()).thenReturn(3);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.hasQuorum()).thenReturn(true);
        when(engine.getCurrentLeaderHint()).thenReturn("http://leader:8090");
        context.aeronConsensusEngine = engine;

        HealthHandler handler = newHandler(context);
        handler.handleClusterHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"status\":\"UP\""));
        assertTrue(json.contains("\"success\":true"));
        assertTrue(json.contains("\"hasQuorum\":true"));
        assertTrue(json.contains("\"leaderUrl\":\"http://leader:8090\""));
    }

    @Test
    public void testHandleDeepHealthHealthySubsystems() throws Exception {
        assertDeepHealth(mock(org.apache.jackrabbit.oak.spi.blob.BlobStore.class), HttpServletResponse.SC_OK, true);
    }

    private String assertDeepHealth(org.apache.jackrabbit.oak.spi.blob.BlobStore blobStore, int status, boolean success)
            throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        Path storeDirectory = Files.createTempDirectory("health-deep-healthy");
        FileStore fileStore = mock(FileStore.class, RETURNS_DEEP_STUBS);
        when(fileStore.getHead().getRecordId().toString10()).thenReturn("0123456789abcdef0123456789");
        NodeStore nodeStore = mock(NodeStore.class);
        when(nodeStore.getRoot()).thenReturn(mock(NodeState.class));

        ServerContext context = new ServerContext(fileStore, nodeStore, storeDirectory, "http://localhost:8090");
        context.registeredClients.put("client-1",
            new ClientRegistration("client-1", "http://author-1:4502", "0x1111111111111111111111111111111111111111"));
        context.registeredValidators.put("validator-1",
            new ValidatorRegistration("validator-1", "http://validator-1:8090"));
        context.blobStoreType = "aws";
        context.blobStore = blobStore;
        context.setAuthoritativeNodeStore(mock(NodeStore.class));
        context.setShardingRuntimeConfig(ShardingRuntimeConfig.fromSpecs(
            true,
            "80-ff",
            "10-11=http://cluster-a:8090"
        ));

        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(true);
        when(engine.getReachableValidatorCount()).thenReturn(3);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.getCurrentRole()).thenReturn(ValidatorRole.LEADER);
        when(engine.getCurrentLeaderHint()).thenReturn("http://leader:8090");
        when(engine.isLeader()).thenReturn(true);
        when(engine.getCurrentEpoch()).thenReturn(21);
        when(engine.getCurrentTerm()).thenReturn(8);
        when(engine.getCommittedHead()).thenReturn("committed-head");
        when(engine.getLatestHead()).thenReturn("latest-head");
        when(engine.getLatestEpochSeen()).thenReturn(21);
        when(engine.getLastCommittedEpoch()).thenReturn(20);
        context.aeronConsensusEngine = engine;

        HealthHandler handler = newHandler(context);
        handler.handleDeepHealth(response);

        verify(response).setStatus(status);
        String json = body.toString();
        assertTrue(json.contains("\"success\":" + success));
        assertTrue(json.contains("\"mode\":\"aeron-cluster\""));
        assertTrue(json.contains("\"registeredClients\":1"));
        assertTrue(json.contains("\"registeredValidators\":1"));
        assertTrue(json.contains("\"type\":\"aws\""));
        assertTrue(json.contains("\"note\":\"aws storage configured\""));
        assertFalse(json.contains("ipfs"));
        assertTrue(json.contains("\"sharding\":"));
        assertTrue(json.contains("\"enabled\":true"));
        assertTrue(json.contains("\"localPrefixes\":\"80-ff\""));
        assertTrue(json.contains("\"remoteMountCount\":2"));
        assertTrue(json.contains("\"authoritativeStoreSeparated\":true"));
        assertTrue(json.contains("\"configDigest\":\"" + context.shardingRuntimeConfig.configDigest() + "\""));
        assertTrue(json.contains("\"remoteEndpointCount\":0"));
        assertTrue(json.contains("\"remoteMounts\":[]"));
        assertTrue(json.matches("(?s).*\"overall\":\\{[^}]*\"status\":\"" + (success ? "UP" : "DEGRADED")
            + "\"[^}]*}.*"));
        return json;
    }

    @Test
    public void testHealthReportsLiveRemoteMountState() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        Path storeDirectory = Files.createTempDirectory("health-remote-mounts");
        FileStore fileStore = mock(FileStore.class, RETURNS_DEEP_STUBS);
        when(fileStore.getHead().getRecordId().toString10()).thenReturn("0123456789abcdef0123456789");
        NodeStore nodeStore = mock(NodeStore.class);
        when(nodeStore.getRoot()).thenReturn(mock(NodeState.class));
        ServerContext context = new ServerContext(fileStore, nodeStore, storeDirectory, "http://localhost:8090");
        context.setShardingRuntimeConfig(ShardingRuntimeConfig.fromSpecs(
            true, "00-55", "56-aa=http://127.0.0.1:8190;ab-ff=http://127.0.0.1:8290"));
        RemoteMounts remoteMounts = mock(RemoteMounts.class);
        when(remoteMounts.statuses()).thenReturn(List.of(
            new RemoteMountStatus("http://127.0.0.1:8190", "56-aa", true, true, "CLOSED", "rev-9", 1700000000000L, null),
            new RemoteMountStatus("http://127.0.0.1:8290", "ab-ff", false, false, "OPEN", null, null, "connection refused")));
        context.remoteMounts = remoteMounts;

        newHandler(context).handleHealth(response);

        String json = body.toString();
        assertTrue(json.contains("\"remoteEndpointCount\":2"));
        assertTrue(json.contains("\"remoteEndpointsAvailable\":1"));
        assertTrue(json.contains("\"endpoint\":\"http://127.0.0.1:8290\""));
        assertTrue(json.contains("\"lastError\":\"connection refused\""));
        assertTrue(json.contains("\"revision\":\"rev-9\""));
        assertTrue(json.contains("\"configDigest\":\"" + context.shardingRuntimeConfig.configDigest() + "\""));
    }

    @Test
    public void testHealthReportsDirectoryDerivedMounts() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        Path storeDirectory = Files.createTempDirectory("health-directory-mounts");
        FileStore fileStore = mock(FileStore.class, RETURNS_DEEP_STUBS);
        when(fileStore.getHead().getRecordId().toString10()).thenReturn("0123456789abcdef0123456789");
        NodeStore nodeStore = mock(NodeStore.class);
        when(nodeStore.getRoot()).thenReturn(mock(NodeState.class));
        ServerContext context = new ServerContext(fileStore, nodeStore, storeDirectory, "http://localhost:8090");
        context.setShardingRuntimeConfig(ShardingRuntimeConfig.fromSpecs(true, "00-55", "56-ff=http://127.0.0.1:8190"));
        RemoteMounts remoteMounts = mock(RemoteMounts.class);
        when(remoteMounts.fromDirectory()).thenReturn(true);
        when(remoteMounts.directoryEpoch()).thenReturn(7L);
        String enterprise = "0x" + "b".repeat(64);
        when(remoteMounts.statuses()).thenReturn(List.of(new RemoteMountStatus("http://b1:8190", "0xn1,0xn2", true,
            true, "CLOSED", "rev-3", 1700000000000L, null,
            new RemoteMountStatus.Federation(enterprise, List.of("0xn1", "0xn2"), List.of(
                new RemoteMountStatus.EndpointState("http://b0:8190", false, "OPEN", false, false, "circuit open"),
                new RemoteMountStatus.EndpointState("http://b1:8190", true, "CLOSED", true, true, null)),
                "http://b1:8190", true, 7L))));
        context.remoteMounts = remoteMounts;

        newHandler(context).handleHealth(response);

        String json = body.toString();
        assertTrue(json.contains("\"mountSource\":\"directory\""));
        assertTrue(json.contains("\"remoteMountCount\":2"));
        assertTrue(json.contains("\"enterpriseId\":\"" + enterprise + "\""));
        assertTrue(json.contains("\"activeEndpoint\":\"http://b1:8190\""));
        assertTrue(json.contains("\"verified\":true"));
        assertTrue(json.contains("\"directoryEpoch\":7"));
        assertTrue(json.contains("\"namespaces\":[\"0xn1\",\"0xn2\"]"));
        assertTrue(json.contains("\"lastError\":\"circuit open\""));
    }

    @Test
    public void testHandleDeepHealthDegradedSubsystemsAndMediaDriver() throws Exception {
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        Path storeDirectory = Files.createTempDirectory("health-deep-degraded");
        ServerContext context = new ServerContext(null, null, storeDirectory, "http://localhost:8090");
        context.blobStoreType = "s3";

        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(false);
        when(engine.getUnhealthyReason()).thenReturn("session_timeout");
        when(engine.getReachableValidatorCount()).thenReturn(1);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.getCurrentRole()).thenReturn(ValidatorRole.FOLLOWER);
        when(engine.getCurrentLeaderHint()).thenReturn(null);
        when(engine.isLeader()).thenReturn(false);
        when(engine.getCurrentEpoch()).thenReturn(9);
        when(engine.getCurrentTerm()).thenReturn(4);
        context.aeronConsensusEngine = engine;

        CrashHandler crashHandler = mock(CrashHandler.class);
        when(crashHandler.getState()).thenReturn("CRASHED");
        when(crashHandler.hasCrashed()).thenReturn(true);
        when(crashHandler.shouldForceBootstrap()).thenReturn(true);

        MediaDriverHealthMonitor healthMonitor = mock(MediaDriverHealthMonitor.class);
        when(healthMonitor.isHealthy()).thenReturn(false);
        when(healthMonitor.getHealthStatus()).thenReturn("DEGRADED");
        when(healthMonitor.getErrorCount()).thenReturn(2L);
        when(healthMonitor.getTimeoutCount()).thenReturn(3L);

        AeronClusterLauncher launcher = mock(AeronClusterLauncher.class);
        when(launcher.getCrashHandler()).thenReturn(crashHandler);
        when(launcher.getHealthMonitor()).thenReturn(healthMonitor);
        context.aeronClusterLauncher = launcher;

        HealthHandler handler = new HealthHandler(
            null,
            null,
            storeDirectory,
            context.registeredClients,
            context.registeredValidators,
            context
        );
        handler.handleDeepHealth(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("FileStore not initialized"));
        assertTrue(json.contains("NodeStore not initialized"));
        assertTrue(json.contains("\"status\":\"UNHEALTHY\""));
        assertTrue(json.contains("\"unhealthyReason\":\"session_timeout\""));
        assertTrue(json.contains("\"status\":\"DEGRADED\""));
        assertTrue(json.contains("\"hasCrashed\":true"));
        assertTrue(json.contains("\"type\":\"s3\""));
        assertTrue(json.contains("\"error\":\"BlobStore not initialized\""));
        assertTrue(json.matches("(?s).*\"overall\":\\{[^}]*\"status\":\"DEGRADED\"[^}]*}.*"));
    }

    @Test
    public void testDeepHealthReportsAMissingBlobStoreAsDegraded() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-no-blob-store"));
        context.blobStoreType = null;
        StringWriter body = new StringWriter();

        newHandler(context).handleDeepHealth(responseWithBody(body));

        String json = body.toString();
        assertTrue(json, json.contains("\"type\":\"none\""));
        assertTrue(json, json.contains("\"error\":\"BlobStore not initialized\""));
        assertFalse(json, json.contains("FileDataStore (embedded)"));
    }

    @Test
    public void testDeepHealthReportsGcStateAndPublicHealthDoesNot() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-gc"));
        context.segmentGcStatus = new RevisionGcScheduler(new RevisionGcConfig(true, 86_400_000L, 604_800_000L,
            2, 0, 0, 15), context.fileStore, new RevisionGcMonitor(), () -> true)::status;
        HealthHandler handler = newHandler(context);

        StringWriter shallow = new StringWriter();
        handler.handleHealth(responseWithBody(shallow));
        StringWriter deep = new StringWriter();
        handler.handleDeepHealth(responseWithBody(deep));

        String json = deep.toString();
        assertTrue(json, json.contains("\"gc\":{\"segment\":{\"enabled\":true,\"retainedGenerations\":2,"));
        assertTrue(json, json.contains("\"readerWindowMs\":86400000"));
        assertTrue(json, json.contains("\"oakStatus\":\"idle\""));
        assertTrue(json, json.contains("\"binary\":null}"));
        assertFalse(shallow.toString(), shallow.toString().contains("\"gc\""));
    }

    @Test
    public void testDeepHealthReportsAnUnfederatedClusterWithoutNulls() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-federation"));
        context.setAuthoritativeNodeStore(new MemoryNodeStore());
        FederationCoordinator coordinator = new FederationCoordinator(null, null, context::authoritativeRoot,
            new FederationCoordinator.Proposer() {
                @Override
                public boolean canPropose() {
                    return false;
                }

                @Override
                public boolean propose(int templateId, String json) {
                    return false;
                }
            }, System::currentTimeMillis, 1000L);
        coordinator.tick();
        context.federationCoordinator = coordinator;
        StringWriter body = new StringWriter();

        newHandler(context).handleDeepHealth(responseWithBody(body));

        String json = body.toString();
        String federation = json.substring(json.indexOf("\"federation\":{"));
        federation = federation.substring(0, federation.indexOf('}') + 1);
        assertTrue(federation, federation.contains("\"federated\":false"));
        assertTrue(federation, federation.contains("\"available\":true"));
        assertFalse(federation, federation.contains("null"));
        assertFalse(json, json.contains("\"directoryEpoch\""));
        assertTrue(json, json.matches("(?s).*\"overall\":\\{\"status\":\"[A-Z]+\"}.*"));
    }

    @Test
    public void testHandleGetOpsHealthSnapshotUsesCacheOnSecondCall() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-ops-cache"));
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(true);
        when(engine.getReachableValidatorCount()).thenReturn(2);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.getCurrentRole()).thenReturn(ValidatorRole.FOLLOWER);
        when(engine.getCurrentLeaderHint()).thenReturn("http://leader:8090");
        context.aeronConsensusEngine = engine;

        HealthHandler handler = newHandler(context);

        StringWriter firstBody = new StringWriter();
        HttpServletResponse firstResponse = responseWithBody(firstBody);
        handler.handleGetOpsHealthSnapshot(firstResponse);
        verify(firstResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(firstBody.toString().contains("\"hit\":false"));

        StringWriter secondBody = new StringWriter();
        HttpServletResponse secondResponse = responseWithBody(secondBody);
        handler.handleGetOpsHealthSnapshot(secondResponse);
        verify(secondResponse).setStatus(HttpServletResponse.SC_OK);
        assertTrue(secondBody.toString().contains("\"hit\":true"));
        assertTrue(secondBody.toString().contains("\"contractVersion\":\"ops.v1\""));
    }

    @Test
    public void testHandleGetOpsHealthSnapshotFallsBackToStaleCacheWhenRefreshFails() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-ops-stale"));
        AeronConsensusEngine healthyEngine = mock(AeronConsensusEngine.class);
        when(healthyEngine.isClusterHealthy()).thenReturn(true);
        when(healthyEngine.getReachableValidatorCount()).thenReturn(2);
        when(healthyEngine.getTotalMemberCount()).thenReturn(3);
        when(healthyEngine.getQuorumSize()).thenReturn(2);
        when(healthyEngine.getCurrentRole()).thenReturn(ValidatorRole.FOLLOWER);
        when(healthyEngine.getCurrentLeaderHint()).thenReturn("http://leader:8090");
        context.aeronConsensusEngine = healthyEngine;

        HealthHandler handler = newHandler(context);

        StringWriter initialBody = new StringWriter();
        HttpServletResponse initialResponse = responseWithBody(initialBody);
        handler.handleGetOpsHealthSnapshot(initialResponse);

        ageSnapshotCache(handler, "opsHealthSnapshot", System.currentTimeMillis() - 5_000L);

        AeronConsensusEngine brokenEngine = mock(AeronConsensusEngine.class);
        when(brokenEngine.isClusterHealthy()).thenThrow(new RuntimeException("boom"));
        context.aeronConsensusEngine = brokenEngine;

        StringWriter staleBody = new StringWriter();
        HttpServletResponse staleResponse = responseWithBody(staleBody);
        handler.handleGetOpsHealthSnapshot(staleResponse);

        verify(staleResponse).setStatus(HttpServletResponse.SC_OK);
        String json = staleBody.toString();
        assertTrue(json.contains("\"degraded\":true"));
        assertTrue(json.contains("\"degradedReason\":\"STALE_CACHE_FALLBACK\""));
        assertTrue(json.contains("\"hit\":true"));
    }

    @Test
    public void testHandleGetOpsHealthSnapshotReturnsServiceUnavailableWithoutCache() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-ops-upstream"));
        AeronConsensusEngine brokenEngine = mock(AeronConsensusEngine.class);
        when(brokenEngine.isClusterHealthy()).thenThrow(new RuntimeException("boom"));
        context.aeronConsensusEngine = brokenEngine;

        HealthHandler handler = newHandler(context);
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        handler.handleGetOpsHealthSnapshot(response);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        String json = body.toString();
        assertTrue(json.contains("\"contractVersion\":\"ops.v1\""));
        assertTrue(json.contains("\"degraded\":true"));
        assertTrue(json.contains("\"degradedReason\":\"UPSTREAM_UNAVAILABLE\""));
    }

    @Test
    public void testHandleGetOpsRuntimeSnapshotIncludesGovernedRuntimeData() throws Exception {
        ServerContext context = newContext(Files.createTempDirectory("health-ops-runtime"));
        context.selfUrl = "http://localhost:8090";
        context.blobStoreType = "aws";
        context.blobStore = mock(org.apache.jackrabbit.oak.spi.blob.BlobStore.class);

        AeronConsensusEngine engine = mock(AeronConsensusEngine.class, RETURNS_DEEP_STUBS);
        when(engine.isClusterHealthy()).thenReturn(true);
        when(engine.getCurrentRole()).thenReturn(ValidatorRole.LEADER);
        when(engine.isLeader()).thenReturn(true);
        when(engine.getCurrentLeader()).thenReturn("http://localhost:8090");
        when(engine.getCurrentLeaderHint()).thenReturn("http://localhost:8090");
        when(engine.getCurrentEpoch()).thenReturn(7);
        when(engine.getCurrentTerm()).thenReturn(4);
        when(engine.getCurrentEthereumEpoch()).thenReturn(1024);
        when(engine.getReachableValidatorCount()).thenReturn(3);
        when(engine.getTotalMemberCount()).thenReturn(3);
        when(engine.getQuorumSize()).thenReturn(2);
        when(engine.getWalletAddress()).thenReturn("0xabc");
        when(engine.getPublicKeyHex()).thenReturn("0xpub");
        when(engine.getAllFollowers()).thenReturn(Collections.singletonList("http://localhost:8092"));
        when(engine.getReplicationLagStatus()).thenReturn(Collections.singletonMap("healthy", true));
        when(engine.getNativeClusterState()).thenReturn(Collections.singletonMap("memberId", 0));
        context.aeronConsensusEngine = engine;

        HealthHandler handler = newHandler(context);
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        handler.handleGetOpsRuntimeSnapshot(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"contractVersion\":\"ops.runtime.v1\""));
        assertTrue(json.contains("\"validator\":"));
        assertTrue(json.contains("\"aeron\":"));
        assertTrue(json.contains("\"mediaDriver\":"));
        assertTrue(json.contains("\"metrics\":"));
    }

    @Test
    public void testHandleGetOpsStorageSnapshotIncludesTarInventory() throws Exception {
        Path storeDirectory = Files.createTempDirectory("health-ops-storage");
        Files.write(storeDirectory.resolve("journal.log"), Collections.singletonList("a b"));
        Files.write(storeDirectory.resolve("data00000a.tar"), new byte[] {1, 2, 3});

        ServerContext context = newContext(storeDirectory);
        context.blobStoreType = "aws";
        context.blobStore = mock(org.apache.jackrabbit.oak.spi.blob.BlobStore.class);

        HealthHandler handler = newHandler(context);
        StringWriter body = new StringWriter();
        HttpServletResponse response = responseWithBody(body);
        handler.handleGetOpsStorageSnapshot(response);

        verify(response).setStatus(HttpServletResponse.SC_OK);
        String json = body.toString();
        assertTrue(json.contains("\"contractVersion\":\"ops.storage.v1\""));
        assertTrue(json.contains("\"tarFiles\""));
        assertTrue(json.contains("\"tarFileCount\":1"));
        assertTrue(json.contains("\"blobStore\""));
        assertTrue(json.contains("\"diskSpace\""));
    }

    private static ServerContext newContext(Path storeDirectory) {
        return new ServerContext(mock(FileStore.class), mock(NodeStore.class), storeDirectory, "http://localhost:8090");
    }

    private static HealthHandler newHandler(ServerContext context) {
        return new HealthHandler(
            context.fileStore,
            context.nodeStore,
            context.storeDirectory,
            context.registeredClients,
            context.registeredValidators,
            context
        );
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

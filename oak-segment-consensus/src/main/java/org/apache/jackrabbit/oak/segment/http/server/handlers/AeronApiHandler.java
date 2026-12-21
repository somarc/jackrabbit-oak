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
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronStatView;
import org.apache.jackrabbit.oak.segment.consensus.aeron.IngressAuth;
import org.apache.jackrabbit.oak.segment.consensus.aeron.LeadershipChange;
import org.apache.jackrabbit.oak.segment.consensus.server.ServerNetworkUtil;
import org.apache.jackrabbit.oak.segment.http.server.AuthTokenValidator;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.util.ApiErrorUtil;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonParser;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Handler for Aeron Cluster-specific API endpoints.
 * 
 * <p>This handler provides Aeron Cluster-specific information that isn't available
 * through the generic consensus APIs. It exposes Raft metrics, cluster membership,
 * and leadership history.</p>
 */
public class AeronApiHandler {

    private static final Logger log = LoggerFactory.getLogger(AeronApiHandler.class);

    private static final String NOT_CONFIGURED = "Aeron Cluster consensus not configured";

    private final ServerContext context;
    private static final int LEADERSHIP_HISTORY_LIMIT = 10;
    private final OpsSnapshotCache clusterSnapshot = new OpsSnapshotCache(1000L, log);
    private final OpsSnapshotCache replicationSnapshot = new OpsSnapshotCache(1000L, log);
    private final OpsSnapshotCache statSnapshot = new OpsSnapshotCache(1000L, log);
    private final OpsSnapshotCache localStatSnapshot = new OpsSnapshotCache(1000L, log);
    private static final String LOCAL_SCOPE = "local";
    private static final int PEER_PROBE_TIMEOUT_MS = 1000;
    private static final int PEER_ANSWER_TIMEOUT_MS = 1500;
    private static final ExecutorService PEER_PROBES = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "aeron-stat-peer-probe");
        thread.setDaemon(true);
        return thread;
    });

    public AeronApiHandler(ServerContext context) {
        this.context = context;
    }

    /**
     * ✈️ AERON NATIVE: Get Aeron Cluster state using native Aeron APIs.
     * 
     * This uses Aeron's internal cluster state directly - no HTTP API calls or custom discovery.
     * Returns complete Aeron Cluster state including:
     * - role: Current role (LEADER/FOLLOWER) from cluster.role()
     * - memberId: This node's member ID from cluster.memberId()
     * - term: Aeron leadershipTermId from the last leadership term event applied from the log
     * - clusterMemberCount: Total members from cluster.clusterMemberCount()
     * - clusterTime: Cluster time from cluster.time()
     * - logPosition: Log position from cluster.logPosition()
     * - members: List of all cluster members from cluster.clusterMembers()
     * 
     * @return Cluster state map, or null if Aeron Cluster not configured
     */
    public Map<String, Object> getClusterStateData() {
        if (context.aeronConsensusEngine == null) {
            return null;
        }

        // ✈️ AERON NATIVE: Use Aeron's native cluster state API
        Map<String, Object> nativeState = context.aeronConsensusEngine.getNativeClusterState();
        if (nativeState == null) {
            return null;
        }
        
        // Add our cluster identifier and enrich with additional info
        Map<String, Object> state = new HashMap<>(nativeState);
        state.put("clusterId", "oak-consensus-cluster");
        Object memberIdValue = state.get("memberId");
        if (memberIdValue instanceof Number && ((Number) memberIdValue).intValue() >= 0) {
            state.put("nodeId", ((Number) memberIdValue).intValue());
        } else {
            state.put("nodeId", getNodeIdFromUrl(context.selfUrl));
        }
        
        // Add validator identity (wallet address and public key)
        Map<String, Object> validatorIdentity = new HashMap<>();
        String walletAddress = context.aeronConsensusEngine.getWalletAddress();
        String publicKey = context.aeronConsensusEngine.getPublicKeyHex();
        if (walletAddress != null) {
            validatorIdentity.put("walletAddress", walletAddress);
        }
        if (publicKey != null) {
            validatorIdentity.put("publicKey", publicKey);
        }
        if (!validatorIdentity.isEmpty()) {
            state.put("validatorIdentity", validatorIdentity);
        }
        state.put("ingressAuth", IngressAuth.configured().status());
        
        // Enrich members list with wallet addresses (only self - fast, no network calls)
        // Peer wallet addresses are optional and can be fetched via separate endpoint if needed
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> members = (List<Map<String, Object>>) state.get("members");
        if (members != null) {
            enrichSelfWalletAddress(members);
        }
        
        // Add MediaDriver health status
        Map<String, Object> mediaDriver = new HashMap<>();
        if (context.aeronClusterLauncher != null) {
            org.apache.jackrabbit.oak.segment.consensus.aeron.CrashHandler crashHandler = 
                context.aeronClusterLauncher.getCrashHandler();
            if (crashHandler != null) {
                mediaDriver.put("status", crashHandler.hasCrashed() ? "UNHEALTHY" : "HEALTHY");
                mediaDriver.put("crashCount", crashHandler.getCrashCount());
                mediaDriver.put("hasCrashed", crashHandler.hasCrashed());
                mediaDriver.put("forceBootstrap", crashHandler.shouldForceBootstrap());
            } else {
                mediaDriver.put("status", "UNKNOWN");
            }
        } else {
            mediaDriver.put("status", "NOT_CONFIGURED");
        }
        state.put("mediaDriver", mediaDriver);
        
        // Add quorum information
        Integer memberCount = (Integer) state.get("memberCount");
        if (memberCount == null) {
            Object clusterMemberCount = state.get("clusterMemberCount");
            if (clusterMemberCount instanceof Number) {
                memberCount = ((Number) clusterMemberCount).intValue();
            }
        }
        if (memberCount != null) {
            Map<String, Object> quorum = new HashMap<>();
            int quorumSize = (memberCount / 2) + 1; // Majority
            quorum.put("required", quorumSize);
            quorum.put("current", context.aeronConsensusEngine.getReachableValidatorCount());
            quorum.put("totalMembers", memberCount);
            quorum.put("hasQuorum", context.aeronConsensusEngine.getReachableValidatorCount() >= quorumSize);
            state.put("quorum", quorum);
        }
        
        // Add reachable count (if available from native state, otherwise use fallback)
        if (!state.containsKey("reachableCount")) {
            state.put("reachableCount", context.aeronConsensusEngine.getReachableValidatorCount());
        }
        
        // Ensure consensus metrics are present
        Map<String, Object> consensus = new HashMap<>();
        consensus.put("reachableValidators", state.get("reachableCount"));
        consensus.put("totalMembers", memberCount != null ? memberCount : context.aeronConsensusEngine.getTotalMemberCount());
        state.put("consensus", consensus);
        
        // Add Aeron metrics summary (if available)
        if (context.aeronPrometheusMetrics != null) {
            Map<String, Object> aeronMetrics = new HashMap<>();
            aeronMetrics.put("available", true);
            aeronMetrics.put("note", "Detailed metrics available at /metrics endpoint");
            state.put("aeronMetrics", aeronMetrics);
        }
        
        // Add cluster health summary
        Map<String, Object> health = new HashMap<>();
        boolean hasQuorum = false;
        if (memberCount != null) {
            int quorumSize = (memberCount / 2) + 1;
            hasQuorum = context.aeronConsensusEngine.getReachableValidatorCount() >= quorumSize;
        }
        health.put("status", hasQuorum ? "HEALTHY" : "DEGRADED");
        health.put("hasQuorum", hasQuorum);
        health.put("mediaDriverHealthy", mediaDriver.get("status").equals("HEALTHY"));
        state.put("health", health);
        state.put("internalIngressClient", context.aeronConsensusEngine.getInternalIngressClientDiagnostics());
        state.put("leadershipHistory", leadershipHistory());
        
        return state;
    }
    
    /**
     * Handle GET /v1/aeron/cluster-state - Returns complete Aeron Cluster state
     * 
     * Response includes:
     * - clusterId: Cluster identifier
     * - nodeId: This node's ID
     * - role: Current role (LEADER/FOLLOWER)
     * - term: Current Raft term
     * - members: List of all cluster members with their status
     * - consensus: Raft consensus metrics
     */
    public void handleClusterState(HttpServletResponse response) throws IOException {
        Map<String, Object> state = getClusterStateData();
        if (state == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, NOT_CONFIGURED);
            return;
        }

        response.setContentType("application/json");
        JsonOutputUtil.write(response, HttpServletResponse.SC_OK, state);
    }

    /**
     * Enrich self member with wallet address (fast, no network calls).
     * Peer wallet addresses are not included to keep API response fast (<100ms).
     */
    private void enrichSelfWalletAddress(List<Map<String, Object>> members) {
        // Only enrich self wallet address (fast, no network calls)
        for (Map<String, Object> member : members) {
            String memberUrl = (String) member.get("url");
            if (memberUrl != null && memberUrl.equals(context.selfUrl)) {
                String walletAddress = context.aeronConsensusEngine.getWalletAddress();
                String publicKey = context.aeronConsensusEngine.getPublicKeyHex();
                if (walletAddress != null) {
                    member.put("walletAddress", walletAddress);
                }
                if (publicKey != null) {
                    member.put("publicKey", publicKey);
                }
                break; // Found self, no need to continue
            }
        }
    }

    /**
     * Build authoritative validator identity list by querying each validator's local cluster-state.
     */
    public Map<String, Object> getValidatorIdentitiesData() {
        if (context.aeronConsensusEngine == null) {
            return null;
        }

        Set<String> validatorUrls = new LinkedHashSet<>();
        if (context.selfUrl != null && !context.selfUrl.isEmpty()) {
            validatorUrls.add(context.selfUrl);
        }
        List<String> followers = context.aeronConsensusEngine.getAllFollowers();
        if (followers != null) {
            for (String follower : followers) {
                if (follower != null && !follower.isEmpty()) {
                    validatorUrls.add(follower);
                }
            }
        }

        List<Map<String, Object>> validators = new ArrayList<>();
        for (String validatorUrl : validatorUrls) {
            validators.add(fetchValidatorIdentity(validatorUrl));
        }

        Map<String, Object> payload = new HashMap<>();
        payload.put("validators", validators);
        payload.put("totalValidators", validators.size());
        payload.put("knownWallets", validators.stream()
            .filter(v -> v.get("walletAddress") != null && !String.valueOf(v.get("walletAddress")).isEmpty())
            .count());
        payload.put("timestamp", System.currentTimeMillis());
        return payload;
    }

    private Map<String, Object> fetchValidatorIdentity(String validatorUrl) {
        Map<String, Object> identity = new HashMap<>();
        identity.put("url", validatorUrl);
        identity.put("nodeId", getNodeIdFromUrl(validatorUrl));
        identity.put("memberId", -1);
        identity.put("role", "UNKNOWN");
        identity.put("status", "UNKNOWN");
        identity.put("walletAddress", null);
        identity.put("publicKey", null);

        if (validatorUrl == null || validatorUrl.isEmpty()) {
            return identity;
        }

        // Self identity is available locally and avoids an HTTP round-trip.
        if (isSameUrlByPort(validatorUrl, context.selfUrl)) {
            int memberId = context.aeronConsensusEngine.getNativeClusterState() != null
                ? parseIntSafely(context.aeronConsensusEngine.getNativeClusterState().get("memberId"), -1)
                : -1;
            identity.put("memberId", memberId);
            identity.put("role", context.aeronConsensusEngine.isLeader() ? "LEADER" : "FOLLOWER");
            identity.put("status", "ACTIVE");
            identity.put("walletAddress", context.aeronConsensusEngine.getWalletAddress());
            identity.put("publicKey", context.aeronConsensusEngine.getPublicKeyHex());
            if (memberId >= 0) {
                identity.put("nodeId", memberId);
            }
            return identity;
        }

        try {
            String queryUrl = ServerNetworkUtil.resolveUrlToIP(validatorUrl);
            java.net.URL apiUrl = new java.net.URL(queryUrl + "/v1/aeron/cluster-state");
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) apiUrl.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(2000);
            AuthTokenValidator.authorizePeerRequest(conn);

            int code = conn.getResponseCode();
            if (code == 200) {
                java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream())
                );
                String response = reader.lines().collect(java.util.stream.Collectors.joining());
                reader.close();

                int memberId = parseIntSafely(JsonParser.extractField(response, "memberId"), -1);
                if (memberId >= 0) {
                    identity.put("memberId", memberId);
                    identity.put("nodeId", memberId);
                }

                String role = JsonParser.extractField(response, "role");
                if (role != null && !role.isEmpty()) {
                    identity.put("role", role.toUpperCase());
                }

                String status = JsonParser.extractField(response, "status");
                if (status != null && !status.isEmpty()) {
                    identity.put("status", status.toUpperCase());
                } else {
                    identity.put("status", "ACTIVE");
                }

                String validatorIdentity = JsonParser.extractObject(response, "validatorIdentity");
                String walletAddress = null;
                String publicKey = null;
                if (validatorIdentity != null) {
                    walletAddress = JsonParser.extractField(validatorIdentity, "walletAddress");
                    publicKey = JsonParser.extractField(validatorIdentity, "publicKey");
                }
                if (walletAddress == null || walletAddress.isEmpty()) {
                    walletAddress = JsonParser.extractField(response, "walletAddress");
                }
                if (publicKey == null || publicKey.isEmpty()) {
                    publicKey = JsonParser.extractField(response, "publicKey");
                }
                identity.put("walletAddress", walletAddress);
                identity.put("publicKey", publicKey);
            }
        } catch (Exception e) {
            log.debug("Failed to fetch validator identity from {}: {}", validatorUrl, e.getMessage());
        }

        return identity;
    }

    private int parseIntSafely(Object value, int fallback) {
        if (value == null) return fallback;
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return fallback;
        }
    }

    private boolean isSameUrlByPort(String url1, String url2) {
        if (url1 == null || url2 == null) {
            return false;
        }
        try {
            int port1 = extractPort(url1);
            int port2 = extractPort(url2);
            return port1 == port2 && port1 != -1;
        } catch (Exception e) {
            return url1.equals(url2);
        }
    }

    private int extractPort(String url) {
        try {
            int colonIndex = url.lastIndexOf(':');
            if (colonIndex > 0) {
                String portStr = url.substring(colonIndex + 1);
                if (portStr.endsWith("/")) {
                    portStr = portStr.substring(0, portStr.length() - 1);
                }
                return Integer.parseInt(portStr);
            }
        } catch (Exception e) {
            // Ignore parsing errors
        }
        return -1;
    }
    
    /**
     * Extract node ID from validator URL.
     * Assumes format: http://validator-N:port
     */
    private int getNodeIdFromUrl(String url) {
        if (url == null) return -1;
        try {
            // Extract hostname from URL
            java.net.URL urlObj = new java.net.URL(url);
            String host = urlObj.getHost();
            if (host.startsWith("validator-")) {
                String nodeIdStr = host.substring("validator-".length());
                return Integer.parseInt(nodeIdStr);
            }
            // Fallback: hash URL to get consistent node ID
            return Math.abs(url.hashCode() % 100);
        } catch (Exception e) {
            return -1;
        }
    }

    /** This member's last {@value #LEADERSHIP_HISTORY_LIMIT} role changes, newest first. */
    private List<Map<String, Object>> leadershipHistory() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (LeadershipChange change : context.aeronConsensusEngine.getLeadershipHistory(LEADERSHIP_HISTORY_LIMIT)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("observedAtMs", change.timestamp);
            entry.put("clusterTime", change.clusterTime);
            entry.put("term", change.term);
            entry.put("memberId", change.memberId);
            entry.put("memberUrl", change.memberUrl);
            entry.put("previousRole", change.previousRole != null ? change.previousRole.name() : "UNKNOWN");
            entry.put("newRole", change.newRole.name());
            entries.add(entry);
        }
        return entries;
    }

    /**
     * Handle GET /v1/aeron/stat: this validator's Aeron counters, error logs, loss report and recording log
     * ({@link AeronStatView}) with every member's applied position and, from peers that serve it, their
     * stream counters. {@code ?scope=local} answers with this validator's own reading only; peers fetch that.
     */
    public void handleStat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        boolean local = LOCAL_SCOPE.equals(request.getParameter("scope"));
        response.setContentType("application/json");
        (local ? localStatSnapshot : statSnapshot).serve(response, AeronStatView.CONTRACT_VERSION, true, "aeron",
            local ? this::getLocalStatData : this::getStatData,
            e -> ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage()));
    }

    Map<String, Object> getLocalStatData() {
        AeronClusterLauncher launcher = context.aeronClusterLauncher;
        io.aeron.Aeron aeron = launcher != null ? launcher.getAeron() : null;
        if (aeron == null || context.aeronConsensusEngine == null) {
            throw new IllegalStateException(NOT_CONFIGURED);
        }
        Map<String, Object> stat = AeronStatView.snapshot(aeron.countersReader(),
            new File(launcher.getAeronDirectoryName()), launcher.getClusterDir(), System.currentTimeMillis());
        Map<String, Object> self = context.aeronConsensusEngine.getNativeClusterState();
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("memberId", self != null ? self.get("memberId") : null);
        member.put("role", self != null ? self.get("role") : null);
        member.put("logPosition", self != null ? self.get("logPosition") : null);
        member.put("appendPosition", ((Map<?, ?>) stat.get("cluster")).get("appendPosition"));
        stat.put("member", member);
        return stat;
    }

    Map<String, Object> getStatData() {
        Map<String, Object> stat = getLocalStatData();
        stat.put("members", members(((Map<?, ?>) stat.get("member")).get("appendPosition")));
        return stat;
    }

    /**
     * Each member's role, recorded (append) position and applied position: this one from its own
     * counters and engine, peers from their own reading.
     */
    private List<Map<String, Object>> members(Object selfAppendPosition) {
        Map<String, Object> self = context.aeronConsensusEngine.getNativeClusterState();
        if (self == null || !(self.get("members") instanceof List<?> members)) {
            return List.of();
        }
        List<CompletableFuture<Map<String, Object>>> readings = new ArrayList<>();
        for (Object member : members) {
            if (!(member instanceof Map<?, ?> fields)) {
                continue;
            }
            Map<String, Object> position = new LinkedHashMap<>();
            position.put("memberId", fields.get("memberId"));
            position.put("url", fields.get("url"));
            position.put("role", fields.get("role"));
            boolean isSelf = Objects.equals(fields.get("memberId"), self.get("memberId"));
            position.put("self", isSelf);
            if (isSelf || !(fields.get("url") instanceof String url)) {
                position.put("logPosition", isSelf ? self.get("logPosition") : null);
                position.put("appendPosition", isSelf ? selfAppendPosition : null);
                position.put("reachable", isSelf);
                readings.add(CompletableFuture.completedFuture(position));
            } else {
                readings.add(CompletableFuture.supplyAsync(() -> withPeerReading(position, url), PEER_PROBES)
                    .completeOnTimeout(unreachable(position, "no answer within " + PEER_ANSWER_TIMEOUT_MS + " ms"),
                        PEER_ANSWER_TIMEOUT_MS, TimeUnit.MILLISECONDS));
            }
        }
        return readings.stream().map(CompletableFuture::join).toList();
    }

    /**
     * A peer's role, applied position and stream counters from its {@code ?scope=local} reading; a peer
     * that does not serve it yet (an older build) answers its role and position from its cluster-state.
     */
    private static Map<String, Object> withPeerReading(Map<String, Object> position, String url) {
        try {
            String base = ServerNetworkUtil.resolveUrlToIP(url);
            Map<String, Object> answered = new LinkedHashMap<>(position);
            Map<String, Object> reading = peerJson(base + "/v1/aeron/stat?scope=" + LOCAL_SCOPE);
            if (reading != null && reading.get("data") instanceof Map<?, ?> data
                && data.get("member") instanceof Map<?, ?> member) {
                answered.put("role", member.get("role") != null ? member.get("role") : position.get("role"));
                answered.put("logPosition", member.get("logPosition"));
                answered.put("appendPosition", member.get("appendPosition"));
                answered.put("streams", data.get("streams"));
            } else {
                Map<String, Object> state = peerJson(base + "/v1/aeron/cluster-state");
                if (state == null) {
                    return unreachable(position, "no Aeron reading");
                }
                answered.put("role", state.getOrDefault("role", position.get("role")));
                answered.put("logPosition", state.get("logPosition"));
            }
            answered.put("reachable", true);
            return answered;
        } catch (Exception e) {
            return unreachable(position, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    /** The peer's JSON answer, or {@code null} when it does not serve the route. */
    private static Map<String, Object> peerJson(String url) throws IOException {
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        conn.setConnectTimeout(PEER_PROBE_TIMEOUT_MS);
        conn.setReadTimeout(PEER_PROBE_TIMEOUT_MS);
        AuthTokenValidator.authorizePeerRequest(conn);
        int code = conn.getResponseCode();
        if (code == HttpServletResponse.SC_NOT_FOUND) {
            return null;
        }
        if (code != HttpServletResponse.SC_OK) {
            throw new IOException("HTTP " + code);
        }
        try (java.io.InputStream in = conn.getInputStream()) {
            return JsonParser.parseObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static Map<String, Object> unreachable(Map<String, Object> position, String reason) {
        Map<String, Object> unreachable = new LinkedHashMap<>(position);
        unreachable.put("logPosition", null);
        unreachable.put("appendPosition", null);
        unreachable.put("reachable", false);
        unreachable.put("error", reason);
        return unreachable;
    }

    /**
     * Get Aeron replication lag status data map.
     */
    public Map<String, Object> getReplicationLagData() {
        if (context.aeronConsensusEngine == null) {
            return null;
        }
        return context.aeronConsensusEngine.getReplicationLagStatus();
    }

    /**
     * Get ops.v1 cluster snapshot with freshness/degraded metadata.
     * GET /v1/ops/snapshots/cluster
     */
    public void handleGetOpsClusterSnapshot(HttpServletResponse response) throws IOException {
        response.setContentType("application/json");
        clusterSnapshot.serve(response, "ops.v1", false, "cluster", () -> {
            Map<String, Object> data = getClusterStateData();
            if (data == null) {
                throw new IllegalStateException(NOT_CONFIGURED);
            }
            return data;
        }, e -> ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage()));
    }

    /**
     * Get ops.v1 replication snapshot with freshness/degraded metadata.
     * GET /v1/ops/snapshots/replication
     */
    public void handleGetOpsReplicationSnapshot(HttpServletResponse response) throws IOException {
        response.setContentType("application/json");
        replicationSnapshot.serve(response, "ops.v1", false, "replication", () -> {
            Map<String, Object> data = getReplicationLagData();
            if (data == null) {
                throw new IllegalStateException("Replication lag not applicable (cluster not initialized)");
            }
            return data;
        }, e -> ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage()));
    }
}

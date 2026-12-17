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

import org.apache.jackrabbit.oak.segment.consensus.evm.EvmBridge;
import org.apache.jackrabbit.oak.segment.consensus.evm.PaymentProof;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalStatus;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalState;
import org.apache.jackrabbit.oak.segment.consensus.queue.ReplicatedDurability;
import org.apache.jackrabbit.oak.segment.consensus.service.AppliedProposalIndex;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.util.ApiErrorUtil;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Handler for proposal status and queue queries.
 */
public class ProposalQueryHandler {

    private static final Logger log = LoggerFactory.getLogger(ProposalQueryHandler.class);

    private final ServerContext context;
    private final OpsSnapshotCache queueSnapshot = new OpsSnapshotCache(1000L, log);

    public ProposalQueryHandler(ServerContext context) {
        this.context = context;
    }

    /**
     * Get proposal status.
     * GET /v1/proposals/{proposalId}/status
     */
    public void handleGetProposalStatus(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("application/json");

        try {
            String id = extractPathSegment(request.getRequestURI(), 3, "status");
            ProposalStatus status = id != null && context.proposalQueueManager != null
                ? context.proposalQueueManager.getProposalStatus(id) : null;
            if (status == null) {
                Map<String, Object> applied = appliedStatus(context, id);
                if (applied != null) {
                    JsonOutputUtil.write(response, HttpServletResponse.SC_OK, applied);
                    return;
                }
                requireStatus(request, response, 3, "status", "Invalid proposal ID", "Proposal not found");
                return;
            }

            Map<String, Object> payload = new LinkedHashMap<>();
            putStatusFields(payload, status, status.getConfirmedBlock() != null ? status.getConfirmedBlock() : -1);
            JsonOutputUtil.write(response, HttpServletResponse.SC_OK, payload);
        } catch (Exception e) {
            log.error("Error getting proposal status", e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage());
        }
    }

    /**
     * Get operation status (ops.v1 adapter over proposal status).
     * GET /v1/ops/operations/{operationId}
     */
    public void handleGetOperationStatus(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("application/json");

        try {
            String id = extractPathSegment(request.getRequestURI(), 4, null);
            ProposalStatus status = id != null && context.proposalQueueManager != null
                ? context.proposalQueueManager.getProposalStatus(id) : null;
            if (status == null) {
                // Not in this member's queue (another leader accepted it, or it was forgotten): replicated state
                AppliedProposalIndex.Entry applied = AppliedProposalIndex.find(context.authoritativeRoot(), id);
                if (applied != null) {
                    JsonOutputUtil.write(response, HttpServletResponse.SC_OK, appliedOperation(id, applied));
                    return;
                }
                requireStatus(request, response, 4, null, "Invalid operation ID", "Operation not found");
                return;
            }

            String opsState = mapToOpsLifecycleState(status);
            Long durabilityAt = status.getDurabilityTimestamp() > 0 ? status.getDurabilityTimestamp() : null;

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("contractVersion", "ops.v1");
            payload.put("timestampMs", System.currentTimeMillis());
            payload.put("operationId", status.getProposalId());
            payload.put("proposalId", status.getProposalId());
            payload.put("state", opsState);
            payload.put("type", "WRITE_PROPOSAL");
            payload.put("correlationId", status.getProposalId());
            payload.put("queue", Map.of("name", "proposal-queue"));
            payload.put("updatedAtMs", durabilityAt);
            payload.put("completedAtMs", isTerminalOpsState(opsState) ? durabilityAt : null);
            payload.put("deadlineMs", status.getTimeoutTimestamp());
            payload.put("sourceState", status.getState().name());
            payload.put("durabilityState", status.getDurabilityState() != null ? status.getDurabilityState().name() : "UNKNOWN");
            payload.put("durabilityTimestamp", status.getDurabilityTimestamp());
            payload.put("durabilityError", status.getDurabilityError());
            payload.put("rejectionReason", status.getRejectionReason());
            payload.put("ethereumTxHash", status.getEthereumTxHash());
            payload.put("confirmedBlock", status.getConfirmedBlock());
            payload.put("error", toOpsError(status, opsState));
            JsonOutputUtil.write(response, HttpServletResponse.SC_OK, payload);
        } catch (Exception e) {
            log.error("Error getting operation status", e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage());
        }
    }

    /**
     * The ops.v1 answer for a proposal this member's queue does not hold but its committed state records as applied.
     * Apply follows the log commit, so the operation is {@code COMMITTED}; its durability decision is reported
     * while the replicated tally still tracks it.
     */
    private Map<String, Object> appliedOperation(String id, AppliedProposalIndex.Entry applied) {
        ReplicatedDurability.Decision decision = durabilityDecision(context, id);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("contractVersion", "ops.v1");
        payload.put("timestampMs", System.currentTimeMillis());
        payload.put("operationId", id);
        payload.put("proposalId", id);
        payload.put("state", "COMMITTED");
        payload.put("type", "DELETE".equals(applied.kind()) ? "DELETE_PROPOSAL" : "WRITE_PROPOSAL");
        payload.put("correlationId", id);
        payload.put("queue", null);
        payload.put("updatedAtMs", applied.appliedAt());
        payload.put("completedAtMs", applied.appliedAt());
        payload.put("deadlineMs", null);
        payload.put("sourceState", "APPLIED");
        payload.put("answeredFrom", "replicated-state");
        payload.put("path", applied.path());
        payload.put("durabilityState", durabilityState(decision));
        payload.put("durableHead", decision != null ? decision.durableHead : null);
        payload.put("error", null);
        return payload;
    }

    /**
     * Status fields of a proposal this member's queue does not hold but its committed state records as applied,
     * else null: any member answers after a leader change or queue retention eviction.
     */
    static Map<String, Object> appliedStatus(ServerContext context, String id) {
        AppliedProposalIndex.Entry applied = id != null ? AppliedProposalIndex.find(context.authoritativeRoot(), id) : null;
        if (applied == null) {
            return null;
        }
        ReplicatedDurability.Decision decision = durabilityDecision(context, id);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("proposalId", id);
        payload.put("state", ProposalState.PROCESSED.name());
        payload.put("type", "DELETE".equals(applied.kind()) ? "DELETE" : "WRITE");
        payload.put("path", applied.path());
        payload.put("appliedAt", applied.appliedAt());
        payload.put("durabilityState", durabilityState(decision));
        if (decision != null) {
            payload.put("durableHead", decision.durableHead);
        }
        payload.put("answeredFrom", "replicated-state");
        return payload;
    }

    private static ReplicatedDurability.Decision durabilityDecision(ServerContext context, String id) {
        return context.aeronConsensusEngine != null ? context.aeronConsensusEngine.durabilityDecision(id) : null;
    }

    private static String durabilityState(ReplicatedDurability.Decision decision) {
        return decision == null ? "UNKNOWN" : decision.durable ? "ACKED" : "FAILED";
    }

    /**
     * Get basic chain-derived settlement details by proposal id.
     * GET /v1/settlement/proposals/{proposalId}
     */
    public void handleGetSettlementByProposalId(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handleSettlementLookup(request, response, "proposalId", "Invalid proposal ID",
            EvmBridge::getSettlementDetailsByProposalId, "Error getting settlement details by proposal id");
    }

    /**
     * Get basic chain-derived settlement details by transaction hash.
     * GET /v1/settlement/transactions/{transactionHash}
     */
    public void handleGetSettlementByTransactionHash(HttpServletRequest request, HttpServletResponse response) throws IOException {
        handleSettlementLookup(request, response, "transactionHash", "Invalid transaction hash",
            EvmBridge::getSettlementDetailsByTransactionHash, "Error getting settlement details by transaction hash");
    }

    private void handleSettlementLookup(HttpServletRequest request, HttpServletResponse response, String lookupType,
                                        String invalidMessage, BiFunction<EvmBridge, String, PaymentProof> lookup,
                                        String errorLog) throws IOException {
        response.setContentType("application/json");

        try {
            String lookupValue = extractPathSegment(request.getRequestURI(), 4, null);
            if (lookupValue == null) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_BAD_REQUEST, invalidMessage);
                return;
            }

            if (context.evmBridge == null) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Settlement lookup not available");
                return;
            }

            PaymentProof details = lookup.apply(context.evmBridge, lookupValue);
            if (details == null) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_NOT_FOUND, "Settlement details not found");
                return;
            }

            JsonOutputUtil.write(response, HttpServletResponse.SC_OK, toSettlementPayload(lookupType, lookupValue, context.evmBridge.getNetworkName(), details));
        } catch (Exception e) {
            log.error(errorLog, e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage());
        }
    }

    /**
     * Get pending proposals count.
     * GET /v1/proposals/pending/count
     */
    public void handleGetPendingCount(HttpServletResponse response) throws IOException {
        response.setContentType("application/json");

        try {
            if (context.proposalQueueManager == null) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Proposal queue not available");
                return;
            }

            int count = context.proposalQueueManager.getPendingCount();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("pendingCount", count);
            JsonOutputUtil.write(response, HttpServletResponse.SC_OK, payload);
        } catch (Exception e) {
            log.error("Error getting pending count", e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage());
        }
    }

    /**
     * Get detailed proposal queue statistics.
     * GET /v1/proposals/queue/stats
     */
    public void handleGetQueueStats(HttpServletResponse response) throws IOException {
        response.setContentType("application/json");

        try {
            if (context.proposalQueueManager == null) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Proposal queue not available");
                return;
            }

            Map<String, Object> stats = context.proposalQueueManager.getQueueStats();
            JsonOutputUtil.write(response, HttpServletResponse.SC_OK, stats);
        } catch (Exception e) {
            log.error("Error getting queue stats", e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage());
        }
    }

    /**
     * Get adaptive verified-release flow.
     * GET /v1/proposals/release-flow
     */
    public void handleGetProposalReleaseFlow(HttpServletResponse response) throws IOException {
        response.setContentType("application/json");

        try {
            if (context.proposalQueueManager == null) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Proposal queue not available");
                return;
            }

            Map<String, Object> flow = new LinkedHashMap<>(context.proposalQueueManager.getProposalReleaseFlowStats());
            flow.put("contractVersion", "release-flow.v1");
            flow.put("generatedAtMs", System.currentTimeMillis());
            JsonOutputUtil.write(response, HttpServletResponse.SC_OK, flow);
        } catch (Exception e) {
            log.error("Error getting proposal release flow", e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage());
        }
    }

    /**
     * Get ops.v1 queue snapshot with freshness/degraded metadata.
     * GET /v1/ops/snapshots/queue
     */
    public void handleGetOpsQueueSnapshot(HttpServletResponse response) throws IOException {
        response.setContentType("application/json");

        if (context.proposalQueueManager == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Proposal queue not available");
            return;
        }

        queueSnapshot.serve(response, "ops.v1", true, "queue", context.proposalQueueManager::getQueueStats,
            e -> ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Error: " + e.getMessage()));
    }

    static void putStatusFields(Map<String, Object> payload, ProposalStatus status, Object confirmedBlock) {
        payload.put("proposalId", status.getProposalId());
        payload.put("state", status.getState().name());
        payload.put("ethereumTxHash", status.getEthereumTxHash());
        payload.put("timeoutTimestamp", status.getTimeoutTimestamp());
        payload.put("confirmedBlock", confirmedBlock);
        payload.put("rejectionReason", status.getRejectionReason());
        payload.put("durabilityState", status.getDurabilityState() != null ? status.getDurabilityState().name() : "UNKNOWN");
        payload.put("durabilityTimestamp", status.getDurabilityTimestamp());
        payload.put("durabilityError", status.getDurabilityError());
        payload.put("durableHead", status.getDurableHead());
    }

    /** The proposal status named by the request path, or null after sending 400, 503 or 404. */
    private ProposalStatus requireStatus(HttpServletRequest request, HttpServletResponse response, int segmentIndex,
                                         String requiredSuffix, String invalidMessage, String notFoundMessage) throws IOException {
        String id = extractPathSegment(request.getRequestURI(), segmentIndex, requiredSuffix);
        if (id == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_BAD_REQUEST, invalidMessage);
            return null;
        }
        if (context.proposalQueueManager == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Proposal queue not available");
            return null;
        }
        ProposalStatus status = context.proposalQueueManager.getProposalStatus(id);
        if (status == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_NOT_FOUND, notFoundMessage);
        }
        return status;
    }

    private static String extractPathSegment(String path, int segmentIndex, String requiredSuffix) {
        if (path == null || path.trim().isEmpty()) {
            return null;
        }

        String[] parts = path.split("/");
        if (segmentIndex < 0 || parts.length <= segmentIndex) {
            return null;
        }
        if (requiredSuffix != null) {
            int lastIndex = parts.length - 1;
            if (lastIndex <= segmentIndex || !requiredSuffix.equals(parts[lastIndex])) {
                return null;
            }
        }

        String segment = parts[segmentIndex];
        return segment == null || segment.trim().isEmpty() ? null : segment;
    }

    private Map<String, Object> toSettlementPayload(String lookupType, String lookupValue, String networkName,
                                                    PaymentProof details) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("contractVersion", "settlement.v1");
        payload.put("lookupType", lookupType);
        payload.put("lookupValue", lookupValue);
        payload.put("networkName", networkName);
        payload.put("proposalId", details.getProposalId());
        payload.put("transactionHash", details.getTransactionHash());
        payload.put("blockNumber", details.getBlockNumber());
        payload.put("fromAddress", details.getFromAddress());
        payload.put("contractAddress", details.getContractAddress());
        payload.put("amountWei", details.getAmountWei());
        payload.put("proposalKind", details.getProposalKind().name());
        payload.put("paymentToken", details.getPaymentToken().name());
        payload.put("capabilityFlags", details.getCapabilityFlags());
        payload.put("confirmations", details.getConfirmations());
        return payload;
    }

    private String mapToOpsLifecycleState(ProposalStatus status) {
        ProposalState state = status.getState();

        if (state == ProposalState.PENDING) {
            return "QUEUED";
        }
        if (state == ProposalState.VERIFIED) {
            return "PROCESSING";
        }
        if (state == ProposalState.PROCESSED) {
            if (status.getDurabilityState() != null && status.getDurabilityState().name().equals("ACKED")) {
                return "COMMITTED";
            }
            if (status.getDurabilityState() != null && status.getDurabilityState().name().equals("FAILED")) {
                return "FAILED";
            }
            return "PROCESSING";
        }
        if (state == ProposalState.REJECTED) {
            String reason = status.getRejectionReason();
            if (reason != null && reason.toLowerCase().contains("timeout")) {
                return "TIMED_OUT";
            }
            return "FAILED";
        }

        return "PROCESSING";
    }

    private boolean isTerminalOpsState(String state) {
        return "COMMITTED".equals(state)
            || "FAILED".equals(state)
            || "TIMED_OUT".equals(state)
            || "ABORTED".equals(state);
    }

    private Map<String, Object> toOpsError(ProposalStatus status, String opsState) {
        if (!"FAILED".equals(opsState) && !"TIMED_OUT".equals(opsState)) {
            return null;
        }

        String code = "FAILED".equals(opsState) ? "OPERATION_FAILED" : "OPERATION_TIMED_OUT";
        String message = status.getDurabilityError() != null
            ? status.getDurabilityError()
            : (status.getRejectionReason() != null ? status.getRejectionReason() : "operation_failed");

        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("retryable", "TIMED_OUT".equals(opsState));
        return error;
    }
}

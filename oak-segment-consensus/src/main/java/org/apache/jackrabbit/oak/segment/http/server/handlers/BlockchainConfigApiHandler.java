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
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigIntrospection;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueueTuningIntrospection;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * API handler for blockchain configuration endpoint.
 *
 * <p>Exposes the blockchain mode (MOCK/SEPOLIA/MAINNET) and related
 * configuration to clients (validator dashboards and Sling authors).</p>
 */
public class BlockchainConfigApiHandler {

    private static final Logger log = LoggerFactory.getLogger(BlockchainConfigApiHandler.class);
    private final ServerContext context;

    public BlockchainConfigApiHandler(ServerContext context) {
        this.context = context;
    }

    /**
     * Handle GET /v1/blockchain/config
     * Returns blockchain configuration as JSON.
     */
    public void handle(HttpServletResponse response) throws IOException {
        BlockchainConfig config = BlockchainConfig.getInstance();

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("contractVersion", "blockchain.config.v1");
        json.put("mode", config.getMode().getKey());
        json.put("network", getNetworkName(config.getMode()));
        json.put("chainId", config.getMode().getExpectedChainId());
        json.put("contractAddress", config.getContractAddress());
        json.put("settlement", config.getMode().settlement());
        json.put("rpcConfigured", config.getRpcUrl() != null && !config.getRpcUrl().trim().isEmpty());
        json.put("requiresMetaMask", config.getMode() != BlockchainConfig.Mode.MOCK);
        json.put("useTestnet", config.getMode() == BlockchainConfig.Mode.SEPOLIA);
        json.put("displayName", getDisplayName(config.getMode()));
        json.put("badgeColor", getBadgeColor(config.getMode()));
        json.put("configSource", BlockchainConfigIntrospection.source());

        Map<String, Object> gasModel = new LinkedHashMap<>();
        gasModel.put("source", "measured-sepolia-baseline");
        gasModel.put("gasPriceGwei", config.getGasPriceGwei());
        gasModel.put("writeGasUnitsStandard", config.getWriteGasUnitsStandard());
        gasModel.put("writeGasUnitsExpress", config.getWriteGasUnitsExpress());
        gasModel.put("writeGasUnitsPriority", config.getWriteGasUnitsPriority());
        json.put("gasModel", gasModel);

        Map<String, Object> queueTuning = ProposalQueueTuningIntrospection.effectiveValues();
        Map<String, Object> releasePolicy = new LinkedHashMap<>();
        releasePolicy.put("schedulerModel", "adaptive-capacity");
        releasePolicy.put("releaseMode", queueTuning.get("release_mode"));
        releasePolicy.put("requiredConfirmations", queueTuning.get("required_confirmations"));
        releasePolicy.put("validatorHostedBinaryUploadEnabled", queueTuning.get("validator_hosted_binary_upload_enabled"));
        releasePolicy.put("validatorHostedBinaryEntitlementSource", "settlement-capability");
        releasePolicy.put("normalPath", "Verified proposals enter an adaptive packing buffer and release immediately when Aeron is healthy.");
        releasePolicy.put("underPressure", "Packing widens and verified work can spill into backpressure overflow before release.");
        releasePolicy.put("fixedTierDelayRetired", true);
        json.put("releasePolicy", releasePolicy);

        if (context.selfUrl != null) {
            json.put("validatorUrl", context.selfUrl);
        }

        // Clients sign envelopes in this domain; absent until genesis supplies the salt.
        OakEnvelope.Domain envelopeDomain = OakEnvelope.Domain.current(context.authoritativeRoot());
        if (envelopeDomain != null) {
            json.put("envelopeDomain", envelopeDomain.toJson());
        }

        Map<String, Object> proposalKinds = new LinkedHashMap<>();
        proposalKinds.put("WRITE", buildProposalKind(config, 0,
            "Additive content mutation. Verified proposals are scheduled adaptively under Aeron backpressure."));
        proposalKinds.put("DELETE", buildProposalKind(config, 0,
            "Removes the content node. Space is reclaimed by Oak's own GC; there is no GC payment."));
        json.put("proposalKinds", proposalKinds);

        // Send response
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.getWriter().write(JsonOutputUtil.toJson(json));

        log.debug("Served blockchain config: mode={}", config.getMode());
    }

    private String getNetworkName(BlockchainConfig.Mode mode) {
        switch (mode) {
            case MOCK: return "Mock (Simulated)";
            case LOCAL: return "Local Dev Chain";
            case SEPOLIA: return "Sepolia Testnet";
            case MAINNET: return "Ethereum Mainnet";
            default: return "Unknown";
        }
    }

    private String getDisplayName(BlockchainConfig.Mode mode) {
        switch (mode) {
            case MOCK: return "🎭 MOCK MODE";
            case LOCAL: return "🧪 LOCAL CHAIN";
            case SEPOLIA: return "✅ SEPOLIA TESTNET";
            case MAINNET: return "🔴 MAINNET";
            default: return "UNKNOWN";
        }
    }

    private String getBadgeColor(BlockchainConfig.Mode mode) {
        switch (mode) {
            case MOCK: return "#fbbf24"; // yellow
            case LOCAL: return "#3b82f6"; // blue
            case SEPOLIA: return "#10b981"; // green
            case MAINNET: return "#ef4444"; // red
            default: return "#6b7280"; // gray
        }
    }

    private Map<String, Object> buildProposalKind(BlockchainConfig config, int pricingIndex, String releaseBehavior) {
        BigInteger baseFeeWei = config.getTierBasePriceWei(pricingIndex);
        long gasUnits = config.getWriteGasUnitsForTier(pricingIndex);
        BigInteger gasFeeWei = config.estimateWriteGasFeeWei(pricingIndex);
        BigInteger totalWei = baseFeeWei.add(gasFeeWei);

        Map<String, Object> t = new LinkedHashMap<>();
        t.put("releaseBehavior", releaseBehavior);
        t.put("maxDelay", "Adaptive (no fixed epoch wait)");
        t.put("baseFeeWei", baseFeeWei.toString());
        t.put("gasUnits", gasUnits);
        t.put("gasPriceGwei", config.getGasPriceGwei());
        t.put("estimatedGasFeeWei", gasFeeWei.toString());
        t.put("estimatedTotalWei", totalWei.toString());
        t.put("estimatedCost", "~" + formatEth(totalWei) + " ETH");
        return t;
    }

    private String formatEth(BigInteger wei) {
        BigDecimal eth = new BigDecimal(wei).divide(new BigDecimal("1000000000000000000"), 6, RoundingMode.HALF_UP);
        return eth.stripTrailingZeros().toPlainString();
    }
}

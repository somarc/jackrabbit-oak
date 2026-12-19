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
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.util.ApiErrorUtil;
import org.apache.jackrabbit.oak.segment.http.server.util.FormatUtils;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.apache.jackrabbit.oak.spi.state.ChildNodeEntry;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Handler for wallet stats and content endpoints.
 */
public class WalletQueryHandler {

    private static final Logger log = LoggerFactory.getLogger(WalletQueryHandler.class);

    private final ServerContext context;

    public WalletQueryHandler(ServerContext context) {
        this.context = context;
    }

    /**
     * Query content by wallet - GET /v1/wallets/content
     * Returns content items for a specific wallet.
     */
    public void handleWalletContent(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String wallet = request.getParameter("wallet");

        if (wallet == null || wallet.isEmpty()) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_BAD_REQUEST, "Missing wallet parameter");
            return;
        }

        try {
            if (rejectInvalidWallet(response, wallet)
                || RemoteMountGate.rejectIfWalletUnavailable(context, response, wallet)) {
                return;
            }
            response.setContentType("application/json");
            response.getWriter().write(JsonOutputUtil.toJson(queryWalletContent(wallet)));

        } catch (Exception e) {
            log.error("Failed to query wallet content", e);
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                FormatUtils.escapeJson(e.getMessage()));
        }
    }

    /**
     * Query content items for a wallet.
     */
    private Map<String, Object> queryWalletContent(String walletAddress) {
        String[] levels = WalletPathUtil.getShardLevels(walletAddress);
        NodeState walletNode = context.nodeStore.getRoot().getChildNode("oak-chain")
            .getChildNode(levels[0])
            .getChildNode(levels[1])
            .getChildNode(levels[2])
            .getChildNode(walletAddress);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", walletContent(walletNode, Integer.MAX_VALUE));
        return out;
    }

    /**
     * Up to {@code limit} records in the collections of the wallet's content roots: {@code <wallet>/content} and
     * each {@code <wallet>/<organization>/content}; records under an organization name it.
     */
    static List<Map<String, Object>> walletContent(NodeState walletNode, int limit) {
        List<Map<String, Object>> content = new ArrayList<>();
        addContent(content, walletNode.getChildNode("content"), null, limit);
        for (ChildNodeEntry child : walletNode.getChildNodeEntries()) {
            if (!"content".equals(child.getName())) {
                addContent(content, child.getNodeState().getChildNode("content"), child.getName(), limit);
            }
        }
        return content;
    }

    private static void addContent(List<Map<String, Object>> content, NodeState contentNode, String organization,
                                   int limit) {
        for (ChildNodeEntry collection : contentNode.getChildNodeEntries()) {
            for (ChildNodeEntry entry : collection.getNodeState().getChildNodeEntries()) {
                if (content.size() >= limit) {
                    return;
                }
                NodeState item = entry.getNodeState();
                Map<String, Object> itemJson = new LinkedHashMap<>();
                itemJson.put("name", entry.getName());
                itemJson.put("collection", collection.getName());
                if (organization != null) {
                    itemJson.put("organization", organization);
                }
                copyProperty(itemJson, item, RecordContract.CONTENT_TYPE, "contentType", Type.STRING);
                Long created = RecordContract.millis(item, "jcr:created");
                if (created != null) {
                    itemJson.put("timestamp", created);
                }
                copyProperty(itemJson, item, RecordContract.MESSAGE, "message", Type.STRING);
                content.add(itemJson);
            }
        }
    }

    private static boolean rejectInvalidWallet(HttpServletResponse response, String wallet) throws IOException {
        try {
            WalletPathUtil.getShardLevels(wallet);
            return false;
        } catch (IllegalArgumentException e) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
            return true;
        }
    }

    private static void copyProperty(Map<String, Object> target, NodeState node, String property, String key,
                                     Type<?> type) {
        if (node.hasProperty(property)) {
            target.put(key, node.getProperty(property).getValue(type));
        }
    }
}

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

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.NodeRuntimeTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;

import java.util.ArrayList;
import java.util.List;

final class GlobalStoreRuntimeConfigUtil {

    private GlobalStoreRuntimeConfigUtil() {
    }

    static String resolveNodeKeystorePath(String storeDirectory) {
        String configured = ValidatorConfiguration.current().get(NodeRuntimeTuningConfig.class).wallet_keystore_path();
        return configured.trim().isEmpty() ? storeDirectory + "/validator-keystore.properties" : configured.trim();
    }

    static boolean isConfiguredSelfUrl(AeronClusterConfig config) {
        return !orCurrent(config).selfUrl().trim().isEmpty();
    }

    static String resolveSelfUrl(int port, AeronClusterConfig config) {
        String configured = orCurrent(config).selfUrl().trim();
        return ServerNetworkUtil.canonicalHttpUrl(configured.isEmpty() ? "http://localhost:" + port : configured);
    }

    static List<String> resolvePeerUrls(AeronClusterConfig config) {
        List<String> peerUrls = new ArrayList<>();
        for (String peerUrl : orCurrent(config).peerUrls()) {
            if (peerUrl != null && !peerUrl.trim().isEmpty()) {
                peerUrls.add(ServerNetworkUtil.canonicalHttpUrl(peerUrl));
            }
        }
        return peerUrls;
    }

    private static AeronClusterConfig orCurrent(AeronClusterConfig config) {
        return config != null ? config : ValidatorConfiguration.current().get(AeronClusterConfig.class);
    }
}

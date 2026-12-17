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
package org.apache.jackrabbit.oak.segment.consensus.config;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-only introspection helpers for blockchain runtime tuning.
 */
public final class BlockchainConfigIntrospection {

    private BlockchainConfigIntrospection() {
    }

    public static Map<String, Object> effectiveValues() {
        BlockchainConfig config = BlockchainConfig.getInstance();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("mode", config.getMode().getKey());
        values.put("contract_address", config.getContractAddress());
        values.put("rpc_url_configured", config.getRpcUrl() != null && !config.getRpcUrl().trim().isEmpty());
        values.put("gas_price_gwei", config.getGasPriceGwei());
        values.put("gas_write_standard", config.getWriteGasUnitsStandard());
        values.put("gas_write_express", config.getWriteGasUnitsExpress());
        values.put("gas_write_priority", config.getWriteGasUnitsPriority());
        values.put("estimated_total_wei_standard", config.estimateWriteTotalCostWei(0).toString());
        values.put("estimated_total_wei_express", config.estimateWriteTotalCostWei(1).toString());
        values.put("estimated_total_wei_priority", config.estimateWriteTotalCostWei(2).toString());
        return values;
    }

    /** {@code file} when a configuration file sets the payment PID, {@code defaults} otherwise. */
    public static String source() {
        return ValidatorConfiguration.current().pidOf(BlockchainConfigTuningConfig.class).file() != null ? "file" : "defaults";
    }
}

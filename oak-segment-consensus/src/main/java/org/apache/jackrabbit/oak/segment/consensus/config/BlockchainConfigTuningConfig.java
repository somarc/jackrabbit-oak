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

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.AttributeType;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig",
    name = "Oak Chain - Payments",
    description = "Payment mode, chain endpoint and payment contract, checked before the store, HTTP or Aeron start."
)
public @interface BlockchainConfigTuningConfig {

    @AttributeDefinition(name = "Mode",
        description = "mock simulates payments; local (chain id 31337) and sepolia (11155111) verify them on chain; "
            + "mainnet is rejected in this version.")
    String mode() default "mock";

    @AttributeDefinition(name = "Contract Address",
        description = "Deployed Oak payment contract. Empty: the mode's example address, which chain-backed modes reject.")
    String contract_address() default "";

    @AttributeDefinition(name = "RPC URL", type = AttributeType.PASSWORD,
        description = "Absolute http(s) or ws(s) URL; eth_chainId must equal the mode's chain id. Never reported: "
            + "provider URLs carry API keys.")
    String rpc_url() default "";

    @AttributeDefinition(name = "Contract Code Hash",
        description = "keccak256 of the contract's deployed code. Empty: not checked (a warning prints the observed hash).")
    String contract_codehash() default "";

    @AttributeDefinition(name = "Gas Price (gwei)", description = "Gas price assumed by write cost estimates.")
    long gas_price_gwei() default BlockchainConfig.DEFAULT_GAS_PRICE_GWEI;

    @AttributeDefinition(name = "Write Gas Units - STANDARD", description = "Measured gas of a STANDARD write payment.")
    long gas_write_standard() default BlockchainConfig.DEFAULT_GAS_WRITE_STANDARD;

    @AttributeDefinition(name = "Write Gas Units - EXPRESS", description = "Measured gas of an EXPRESS write payment.")
    long gas_write_express() default BlockchainConfig.DEFAULT_GAS_WRITE_EXPRESS;

    @AttributeDefinition(name = "Write Gas Units - PRIORITY", description = "Measured gas of a PRIORITY write payment.")
    long gas_write_priority() default BlockchainConfig.DEFAULT_GAS_WRITE_PRIORITY;
}

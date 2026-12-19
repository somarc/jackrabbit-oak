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
package org.apache.jackrabbit.oak.segment.consensus.federation;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.AttributeType;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.federation.FederationTuningConfig",
    name = "Oak Chain - Federation",
    description = "Enterprise charter and federation directory. Every member of an enterprise cluster needs the same values."
)
public @interface FederationTuningConfig {

    @AttributeDefinition(name = "Enterprise ID",
        description = "0x-prefixed 32-byte enterprise id. Empty: this cluster is not federated.")
    String enterprise_id() default "";

    @AttributeDefinition(name = "Mode", description = "mock, local, sepolia or mainnet. Empty: the payment mode.")
    String mode() default "";

    @AttributeDefinition(name = "Chain ID",
        description = "-1: the mode's chain id (mock 0, local 31337, sepolia 11155111, mainnet 1).")
    long chain_id() default -1L;

    @AttributeDefinition(name = "Registry",
        description = "EnterpriseRegistry address, or static (mock and local only). Empty: static in mock and local mode.")
    String registry() default "";

    @AttributeDefinition(name = "RPC URL", type = AttributeType.PASSWORD,
        description = "RPC endpoint of the registry. Empty: the payment RPC URL. Never reported.")
    String rpc_url() default "";

    @AttributeDefinition(name = "Registry Code Hash",
        description = "keccak256 of the registry's runtime code; required on mainnet.")
    String registry_codehash() default "";

    @AttributeDefinition(name = "Directory File",
        description = "Static directory JSON (directoryEpoch, entries) for a static registry. Empty: none.")
    String directory_file() default "";

    @AttributeDefinition(name = "Poll Interval (ms)", description = "How often the directory is checked; at least 1000.")
    long poll_ms() default FederationConfig.DEFAULT_POLL_MS;

    @AttributeDefinition(name = "Mount Token", type = AttributeType.PASSWORD,
        description = "Token sent as Bearer to other enterprises' endpoints (identity check and segment reads). Set it "
            + "only when they accept it, e.g. $[env:OAK_VALIDATOR_AUTH_TOKEN] for clusters that share one token. "
            + "Empty: mounts read without a token.")
    String mount_token() default "";
}

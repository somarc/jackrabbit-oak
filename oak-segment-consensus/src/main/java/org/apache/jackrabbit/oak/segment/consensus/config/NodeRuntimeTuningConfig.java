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
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.NodeRuntimeTuningConfig",
    name = "Oak Chain - Node Runtime",
    description = "Node wallet, HTTP binding and consensus safety gates of this validator."
)
public @interface NodeRuntimeTuningConfig {

    @AttributeDefinition(name = "Wallet Keystore Path",
        description = "Node wallet keystore. Empty: <store>/validator-keystore.properties.")
    String wallet_keystore_path() default "";

    @AttributeDefinition(name = "Wallet Passphrase", type = AttributeType.PASSWORD,
        description = "Passphrase of the node wallet key; set it as $[env:VALIDATOR_WALLET_PASSPHRASE]. Empty: the key is not encrypted.")
    String wallet_passphrase() default "";

    @AttributeDefinition(name = "HTTP Bind Host",
        description = "Bind address of every HTTP connector. Empty: all interfaces.")
    String http_bind_host() default "";

    @AttributeDefinition(name = "Plain HTTP Port",
        description = "Extra plain-HTTP port when TLS is enabled. 0: none.")
    int http_port() default 0;

    @AttributeDefinition(name = "Consensus Safety",
        description = "Genesis v2 safety invariants. False stops the validator from starting.")
    boolean consensus_safety_enabled() default true;

    @AttributeDefinition(name = "Verify Signatures On Apply",
        description = "Every member checks the wallet signature of each replicated write and delete. Use the same value "
            + "on every member.")
    boolean verify_signatures_on_apply() default true;
}

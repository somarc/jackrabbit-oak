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
package org.apache.jackrabbit.oak.segment.consensus.sharding;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.AttributeType;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.sharding.ShardingTuningConfig",
    name = "Oak Chain - Sharding",
    description = "Static wallet-prefix sharding across clusters. A committed federation directory replaces the routes."
)
public @interface ShardingTuningConfig {

    @AttributeDefinition(name = "Enabled", description = "Route wallet prefixes between clusters.")
    boolean enabled() default false;

    @AttributeDefinition(name = "Local Prefixes", description = "Comma-separated wallet prefix ranges this cluster owns, e.g. 00-7f.")
    String local_prefixes() default "";

    @AttributeDefinition(name = "Remote Routes",
        description = "Semicolon-separated <range>=<validator URL> routes to the clusters owning other prefixes, "
            + "e.g. 80-ff=http://host:8090.")
    String remote_routes() default "";

    @AttributeDefinition(name = "Remote Token", type = AttributeType.PASSWORD,
        description = "Token sent as Bearer when reading the segments of the remote routes. Set it when the owning "
            + "clusters require a validator token, usually $[env:OAK_VALIDATOR_AUTH_TOKEN] when they share this "
            + "cluster's. Empty: mounts read without a token.")
    String remote_token() default "";
}

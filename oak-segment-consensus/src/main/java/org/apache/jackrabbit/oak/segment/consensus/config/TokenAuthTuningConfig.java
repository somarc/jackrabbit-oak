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
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.TokenAuthTuningConfig",
    name = "Oak Chain - API Token",
    description = "Token every guarded route requires; every validator of a cluster needs the same one."
)
public @interface TokenAuthTuningConfig {

    @AttributeDefinition(name = "Auth Token", type = AttributeType.PASSWORD,
        description = "API token. Set it as $[env:OAK_VALIDATOR_AUTH_TOKEN]; it is never reported.")
    String auth_token() default "";

    @AttributeDefinition(name = "Auth Required",
        description = "Without a token the validator refuses to start. False runs it without authentication.")
    boolean auth_required() default true;

    @AttributeDefinition(name = "Browser Sign-in",
        description = "Browsers sign in once at /login with the token and get a session cookie signed with a key "
            + "derived from it, accepted by every validator that shares the token. False: the Authorization header only.")
    boolean auth_browserSession_enabled() default true;

    @AttributeDefinition(name = "Browser Session Lifetime (seconds)",
        description = "How long a browser session lasts. Changing the token ends every session.")
    long auth_browserSession_ttlSeconds() default 28_800;
}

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

import org.apache.jackrabbit.oak.segment.http.server.TlsConfiguration;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.AttributeType;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.HttpTlsTuningConfig",
    name = "Oak Chain - HTTP TLS",
    description = "With TLS, --port serves HTTPS. PEM files are not loaded; convert them to a PKCS12 keystore."
)
public @interface HttpTlsTuningConfig {

    @AttributeDefinition(name = "Enabled", description = "Serve HTTPS on --port.")
    boolean enabled() default false;

    @AttributeDefinition(name = "Keystore Path", description = "Server keystore.")
    String keystore_path() default "";

    @AttributeDefinition(name = "Keystore Password", type = AttributeType.PASSWORD, description = "Set it as $[env:NAME].")
    String keystore_password() default "";

    @AttributeDefinition(name = "Keystore Type", description = "Keystore format.")
    String keystore_type() default TlsConfiguration.DEFAULT_KEYSTORE_TYPE;

    @AttributeDefinition(name = "Truststore Path", description = "Truststore for client certificates. Empty: none.")
    String truststore_path() default "";

    @AttributeDefinition(name = "Truststore Password", type = AttributeType.PASSWORD, description = "Set it as $[env:NAME].")
    String truststore_password() default "";

    @AttributeDefinition(name = "Client Auth", description = "none, want or need.")
    String client_auth() default TlsConfiguration.DEFAULT_CLIENT_AUTH;

    @AttributeDefinition(name = "Protocols", description = "Allowed TLS protocols.")
    String[] protocols() default {"TLSv1.2", "TLSv1.3"};

    @AttributeDefinition(name = "Ciphers", description = "Allowed cipher suites. Empty: the built-in recommended list.")
    String[] ciphers() default {};
}

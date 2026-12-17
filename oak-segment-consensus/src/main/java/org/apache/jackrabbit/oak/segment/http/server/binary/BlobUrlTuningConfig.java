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
package org.apache.jackrabbit.oak.segment.http.server.binary;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.AttributeType;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.http.server.binary.BlobUrlTuningConfig",
    name = "Oak Chain - Signed Blob URLs",
    description = "Signed, expiring blob download URLs. Every validator of a cluster needs the same keyring and times."
)
public @interface BlobUrlTuningConfig {

    @AttributeDefinition(name = "Keys", type = AttributeType.PASSWORD,
        description = "Keyring current;id:base64Key;... of 32-byte keys. Set it as $[env:OAK_BLOB_URL_KEYS]. Empty: off.")
    String keys() default "";

    @AttributeDefinition(name = "TTL (s)", description = "Default lifetime of a signed URL.")
    long ttl_seconds() default 300L;

    @AttributeDefinition(name = "Max TTL (s)", description = "Longest lifetime a caller may ask for.")
    long max_ttl_seconds() default 3600L;

    @AttributeDefinition(name = "Clock Skew (s)", description = "Clock skew tolerated between validators.")
    long clock_skew_seconds() default 60L;

    @AttributeDefinition(name = "Required",
        description = "Serve /api/blob/{id} to signed URLs only; startup fails without Keys.")
    boolean required() default false;
}

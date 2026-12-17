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

/**
 * Segment and blob store backends. Every validator of a cluster uses the same blob directory, bucket or
 * container; give credentials as {@code $[env:NAME]} or {@code $[secret:name]}, never as file values.
 */
@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.StorageBackendTuningConfig",
    name = "Oak Chain - Storage Backends",
    description = "Where segments and binaries are stored. Mixed clouds (azure segments with aws blobs, or the reverse) "
        + "are refused."
)
public @interface StorageBackendTuningConfig {

    @AttributeDefinition(name = "Segment Backend", description = "local, azure or aws.")
    String segment_backend() default "local";

    @AttributeDefinition(name = "Segment Azure Connection String", type = AttributeType.PASSWORD,
        description = "Required with segment backend azure.")
    String segment_azure_connection_string() default "";

    @AttributeDefinition(name = "Segment Azure Container", description = "Required with segment backend azure.")
    String segment_azure_container() default "";

    @AttributeDefinition(name = "Segment Azure Root Prefix", description = "Path prefix of the segments in the container.")
    String segment_azure_root_prefix() default "segments";

    @AttributeDefinition(name = "Segment AWS Bucket", description = "Required with segment backend aws.")
    String segment_aws_bucket() default "";

    @AttributeDefinition(name = "Segment AWS Region", description = "Region of the segment bucket.")
    String segment_aws_region() default "us-east-1";

    @AttributeDefinition(name = "Segment AWS DynamoDB Table", description = "Required with segment backend aws.")
    String segment_aws_dynamodb_table() default "";

    @AttributeDefinition(name = "Segment AWS Endpoint", description = "Custom endpoint. Empty: the AWS endpoint of the region.")
    String segment_aws_endpoint() default "";

    @AttributeDefinition(name = "Blob Backend",
        description = "Required: file (validators on one host), aws (Amazon S3, Cloudflare R2, S3-compatible) or azure.")
    String blob_backend() default "";

    @AttributeDefinition(name = "Blob File Path",
        description = "Absolute directory shared by every validator of the cluster; required with blob backend file.")
    String blob_file_path() default "";

    @AttributeDefinition(name = "Blob Azure Connection String", type = AttributeType.PASSWORD,
        description = "Required with blob backend azure.")
    String blob_azure_connection_string() default "";

    @AttributeDefinition(name = "Blob Azure Container", description = "Required with blob backend azure; created if missing.")
    String blob_azure_container() default "";

    @AttributeDefinition(name = "Blob AWS Bucket", description = "Required with blob backend aws.")
    String blob_aws_bucket() default "";

    @AttributeDefinition(name = "Blob AWS Region", description = "Region of the blob bucket; auto for Cloudflare R2.")
    String blob_aws_region() default "us-east-1";

    @AttributeDefinition(name = "Blob AWS Endpoint",
        description = "Custom endpoint (Cloudflare R2, S3-compatible), used with path-style requests. Empty: AWS.")
    String blob_aws_endpoint() default "";

    @AttributeDefinition(name = "Blob AWS Access Key ID", type = AttributeType.PASSWORD,
        description = "Set together with the secret key. Both empty: the AWS SDK default credentials chain.")
    String blob_aws_access_key_id() default "";

    @AttributeDefinition(name = "Blob AWS Secret Access Key", type = AttributeType.PASSWORD,
        description = "Set together with the access key ID.")
    String blob_aws_secret_access_key() default "";
}

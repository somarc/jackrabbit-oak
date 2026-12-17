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

import java.util.Map;

import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class StorageBackendConfigTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    private void set(String property, String value) {
        config.set(StorageBackendTuningConfig.class, property, value);
    }

    private void awsBlob() {
        set("blob.backend", "aws");
        set("blob.aws.bucket", "blobs");
    }

    private void azureBlob() {
        set("blob.backend", "azure");
        set("blob.azure.connection.string", "blob-cs");
        set("blob.azure.container", "blobs");
    }

    // ── defaults ─────────────────────────────────────────────────────────────

    @Test
    public void testFileBlobBackendRequiresPath() {
        set("blob.backend", "file");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException for a file backend without a path");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("blob.file.path"));
        }
    }

    @Test
    public void testFileBlobBackendRejectsARelativePath() {
        set("blob.backend", "file");
        set("blob.file.path", "blobs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException for a relative file path");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("absolute"));
        }
    }

    @Test
    public void testFileBlobFullConfig() {
        set("blob.backend", "FILE");
        set("blob.file.path", " /var/oak-chain/blobs ");
        StorageBackendConfig cfg = StorageBackendConfig.load();
        assertEquals(StorageBackendConfig.BlobBackend.FILE, cfg.getBlobBackend());
        assertEquals("/var/oak-chain/blobs", cfg.getBlobFilePath());
        assertEquals(StorageBackendConfig.SegmentBackend.LOCAL, cfg.getSegmentBackend());
    }

    @Test
    public void testSegmentDefaultsToLocal() {
        awsBlob();
        StorageBackendConfig cfg = StorageBackendConfig.load();
        assertEquals(StorageBackendConfig.SegmentBackend.LOCAL, cfg.getSegmentBackend());
        assertEquals(StorageBackendConfig.BlobBackend.AWS, cfg.getBlobBackend());
    }

    @Test
    public void testBlobBackendIsRequired() {
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("blob.backend"));
        }
    }

    @Test
    public void testLegacyBlobstoreTypeIsNotAProperty() {
        try {
            ConfigProxy.of(StorageBackendTuningConfig.class, Map.of("blobstore.type", "aws"));
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("blobstore.type"));
        }
    }

    @Test
    public void testIpfsBlobBackendRejected() {
        set("blob.backend", "ipfs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("ipfs"));
        }
    }

    // ── segment backend: azure ───────────────────────────────────────────────

    @Test
    public void testAzureSegmentRequiresConnectionString() {
        set("segment.backend", "azure");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("segment.azure.connection.string"));
        }
    }

    @Test
    public void testAzureSegmentRequiresContainer() {
        set("segment.backend", "azure");
        set("segment.azure.connection.string", "DefaultEndpointsProtocol=https;...");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("segment.azure.container"));
        }
    }

    @Test
    public void testAzureSegmentFullConfig() {
        set("segment.backend", "azure");
        set("segment.azure.connection.string", "cs-value");
        set("segment.azure.container", "my-container");
        set("segment.azure.root.prefix", "prod");
        azureBlob();

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.SegmentBackend.AZURE, cfg.getSegmentBackend());
        assertEquals("cs-value", cfg.getSegmentAzureConnectionString());
        assertEquals("my-container", cfg.getSegmentAzureContainer());
        assertEquals("prod", cfg.getSegmentAzureRootPrefix());
    }

    @Test
    public void testAzureSegmentRootPrefixDefaultsToSegments() {
        set("segment.backend", "azure");
        set("segment.azure.connection.string", "cs");
        set("segment.azure.container", "c");
        azureBlob();

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals("segments", cfg.getSegmentAzureRootPrefix());
    }

    // ── segment backend: aws ─────────────────────────────────────────────────

    @Test
    public void testAwsSegmentRequiresBucket() {
        set("segment.backend", "aws");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("segment.aws.bucket"));
        }
    }

    @Test
    public void testAwsSegmentRequiresDynamoTable() {
        set("segment.backend", "aws");
        set("segment.aws.bucket", "my-bucket");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("segment.aws.dynamodb.table"));
        }
    }

    @Test
    public void testAwsSegmentFullConfig() {
        set("segment.backend", "aws");
        set("segment.aws.bucket", "seg-bucket");
        set("segment.aws.region", "eu-west-1");
        set("segment.aws.dynamodb.table", "oak-journal");
        set("segment.aws.endpoint", "http://localhost:4566");
        awsBlob();

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.SegmentBackend.AWS, cfg.getSegmentBackend());
        assertEquals("seg-bucket", cfg.getSegmentAwsBucket());
        assertEquals("eu-west-1", cfg.getSegmentAwsRegion());
        assertEquals("oak-journal", cfg.getSegmentAwsDynamoTable());
        assertEquals("http://localhost:4566", cfg.getSegmentAwsEndpoint());
        assertTrue(cfg.hasSegmentAwsEndpointOverride());
    }

    @Test
    public void testAwsSegmentRegionDefaultsToUsEast1() {
        set("segment.backend", "aws");
        set("segment.aws.bucket", "b");
        set("segment.aws.dynamodb.table", "t");
        awsBlob();

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals("us-east-1", cfg.getSegmentAwsRegion());
    }

    @Test
    public void testAwsSegmentNoEndpointOverrideByDefault() {
        set("segment.backend", "aws");
        set("segment.aws.bucket", "b");
        set("segment.aws.dynamodb.table", "t");
        awsBlob();

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertFalse(cfg.hasSegmentAwsEndpointOverride());
    }

    @Test
    public void testInvalidSegmentBackendRejected() {
        set("segment.backend", "gcs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("gcs"));
        }
    }

    // ── blob backend: azure ──────────────────────────────────────────────────

    @Test
    public void testAzureBlobRequiresConnectionString() {
        set("blob.backend", "azure");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("blob.azure.connection.string"));
        }
    }

    @Test
    public void testAzureBlobRequiresContainer() {
        set("blob.backend", "azure");
        set("blob.azure.connection.string", "cs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("blob.azure.container"));
        }
    }

    @Test
    public void testAzureBlobFullConfig() {
        set("blob.backend", "azure");
        set("blob.azure.connection.string", "blob-cs");
        set("blob.azure.container", "blobs");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.BlobBackend.AZURE, cfg.getBlobBackend());
        assertEquals("blob-cs", cfg.getBlobAzureConnectionString());
        assertEquals("blobs", cfg.getBlobAzureContainer());
    }

    // ── blob backend: aws ────────────────────────────────────────────────────

    @Test
    public void testAwsBlobRequiresBucket() {
        set("blob.backend", "aws");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("blob.aws.bucket"));
        }
    }

    @Test
    public void testAwsBlobFullConfig() {
        set("blob.backend", "aws");
        set("blob.aws.bucket", "blob-bucket");
        set("blob.aws.region", "ap-southeast-1");
        set("blob.aws.endpoint", "http://localhost:4566");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.BlobBackend.AWS, cfg.getBlobBackend());
        assertEquals("blob-bucket", cfg.getBlobAwsBucket());
        assertEquals("ap-southeast-1", cfg.getBlobAwsRegion());
        assertEquals("http://localhost:4566", cfg.getBlobAwsEndpoint());
        assertTrue(cfg.hasBlobAwsEndpointOverride());
        assertNull(cfg.getBlobAwsAccessKeyId());
        assertNull(cfg.getBlobAwsSecretAccessKey());
    }

    @Test
    public void testCloudflareR2ProfileUsesAwsBackendWithEndpointAndKeys() {
        set("blob.backend", "aws");
        set("blob.aws.bucket", "oak-dev");
        set("blob.aws.region", "auto");
        set("blob.aws.endpoint", "https://acct.r2.cloudflarestorage.com");
        set("blob.aws.access.key.id", " key-id ");
        set("blob.aws.secret.access.key", " secret ");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.BlobBackend.AWS, cfg.getBlobBackend());
        assertEquals("auto", cfg.getBlobAwsRegion());
        assertEquals("https://acct.r2.cloudflarestorage.com", cfg.getBlobAwsEndpoint());
        assertEquals("key-id", cfg.getBlobAwsAccessKeyId());
        assertEquals("secret", cfg.getBlobAwsSecretAccessKey());
    }

    @Test
    public void testAwsBlobKeysMustBeSetTogether() {
        awsBlob();
        set("blob.aws.access.key.id", "key-id");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("blob.aws.secret.access.key"));
            assertFalse(e.getMessage().contains("key-id"));
        }
    }

    @Test
    public void testAwsBlobRegionDefaultsToUsEast1() {
        set("blob.backend", "aws");
        set("blob.aws.bucket", "b");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals("us-east-1", cfg.getBlobAwsRegion());
    }

    @Test
    public void testAwsBlobNoEndpointOverrideByDefault() {
        set("blob.backend", "aws");
        set("blob.aws.bucket", "b");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertFalse(cfg.hasBlobAwsEndpointOverride());
    }

    @Test
    public void testInvalidBlobBackendRejected() {
        set("blob.backend", "gcs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("gcs"));
        }
    }

    // ── mixed-cloud coherence ────────────────────────────────────────────────

    @Test
    public void testMixedCloudAzureSegmentAwsBlobRejected() {
        set("segment.backend", "azure");
        set("segment.azure.connection.string", "cs");
        set("segment.azure.container", "seg");
        set("blob.backend", "aws");
        set("blob.aws.bucket", "blobs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException for mixed-cloud");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Mixed-cloud"));
        }
    }

    @Test
    public void testMixedCloudAwsSegmentAzureBlobRejected() {
        set("segment.backend", "aws");
        set("segment.aws.bucket", "segs");
        set("segment.aws.dynamodb.table", "t");
        set("blob.backend", "azure");
        set("blob.azure.connection.string", "cs");
        set("blob.azure.container", "blobs");
        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException for mixed-cloud");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Mixed-cloud"));
        }
    }

    @Test
    public void testValidLocalSegmentWithAzureBlobAllowed() {
        azureBlob();

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.SegmentBackend.LOCAL, cfg.getSegmentBackend());
        assertEquals(StorageBackendConfig.BlobBackend.AZURE, cfg.getBlobBackend());
    }

    @Test
    public void testValidAzureAzureCombinationAllowed() {
        set("segment.backend", "azure");
        set("segment.azure.connection.string", "cs");
        set("segment.azure.container", "seg");
        set("blob.backend", "azure");
        set("blob.azure.connection.string", "cs");
        set("blob.azure.container", "blobs");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.SegmentBackend.AZURE, cfg.getSegmentBackend());
        assertEquals(StorageBackendConfig.BlobBackend.AZURE, cfg.getBlobBackend());
    }

    @Test
    public void testValidAwsAwsCombinationAllowed() {
        set("segment.backend", "aws");
        set("segment.aws.bucket", "segs");
        set("segment.aws.dynamodb.table", "t");
        set("blob.backend", "aws");
        set("blob.aws.bucket", "blobs");

        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertEquals(StorageBackendConfig.SegmentBackend.AWS, cfg.getSegmentBackend());
        assertEquals(StorageBackendConfig.BlobBackend.AWS, cfg.getBlobBackend());
    }

    // ── null safety on unset params ───────────────────────────────────────────

    @Test
    public void testUnusedBackendParamsAreNull() {
        // LOCAL segment + Azure blob: segment and AWS blob params should all be null
        azureBlob();
        StorageBackendConfig cfg = StorageBackendConfig.load();

        assertNull(cfg.getSegmentAzureConnectionString());
        assertNull(cfg.getSegmentAzureContainer());
        assertNull(cfg.getSegmentAzureRootPrefix());
        assertNull(cfg.getSegmentAwsBucket());
        assertNull(cfg.getSegmentAwsRegion());
        assertNull(cfg.getSegmentAwsDynamoTable());
        assertNull(cfg.getSegmentAwsEndpoint());
        assertNull(cfg.getBlobAwsBucket());
        assertNull(cfg.getBlobAwsRegion());
        assertNull(cfg.getBlobAwsEndpoint());
        assertNull(cfg.getBlobAwsAccessKeyId());
    }
}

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
package org.apache.jackrabbit.oak.segment.consensus.server;

import java.io.File;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Properties;
import java.util.Random;

import org.apache.jackrabbit.oak.blob.cloud.s3.S3Constants;
import org.apache.jackrabbit.oak.blob.cloud.s3.S3DataStore;
import org.apache.jackrabbit.oak.segment.consensus.config.StorageBackendConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.StorageBackendTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.blob.data.DataStoreException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class BlobStoreStartupCoordinatorTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private final BlobStoreStartupCoordinator coordinator = new BlobStoreStartupCoordinator();

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void testInvalidBlobBackendRejectedAtConfigLoad() {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "gcs");

        try {
            StorageBackendConfig.load();
            fail("Expected IllegalStateException for unknown blob backend");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Unknown blob.backend value: \"gcs\""));
        }
    }

    @Test
    public void testFileBackendStoresBinariesInTheConfiguredDirectory() throws Exception {
        File shared = tempFolder.newFolder("blobs");
        fileBlob(shared);

        BlobStoreStartupCoordinator.StartupResult result =
            coordinator.initialize(tempFolder.newFolder("store"), StorageBackendConfig.load());
        String blobId = result.blobStore().writeBlob(new ByteArrayInputStream(randomBytes(8192, 1)));

        assertEquals("file", result.blobStoreType());
        assertEquals(8192, result.blobStore().getBlobLength(blobId));
        assertTrue(java.nio.file.Files.walk(shared.toPath()).anyMatch(java.nio.file.Files::isRegularFile));
    }

    @Test
    public void testValidatorsSharingAFileDirectoryReadEachOthersBinaries() throws Exception {
        fileBlob(tempFolder.newFolder("cluster-blobs"));
        StorageBackendConfig backends = StorageBackendConfig.load();
        BlobStore leader = new BlobStoreStartupCoordinator()
            .initialize(tempFolder.newFolder("validator-1"), backends).blobStore();
        BlobStore follower = new BlobStoreStartupCoordinator()
            .initialize(tempFolder.newFolder("validator-2"), backends).blobStore();
        byte[] bytes = randomBytes(8192, 2);

        String blobId = leader.writeBlob(new ByteArrayInputStream(bytes));

        try (InputStream in = follower.getInputStream(blobId)) {
            assertArrayEquals(bytes, in.readAllBytes());
        }
        assertEquals("the same bytes get the same blob ID on every member",
            blobId, follower.writeBlob(new ByteArrayInputStream(bytes)));
    }

    @Test
    public void testFileBackendKeepsBinariesUpToTheInlineLimitInTheirId() throws Exception {
        fileBlob(tempFolder.newFolder("blobs"));
        BlobStore blobStore = coordinator.initialize(tempFolder.newFolder("store"), StorageBackendConfig.load()).blobStore();
        int limit = BlobStoreStartupCoordinator.INLINE_LIMIT;

        String inline = blobStore.writeBlob(new ByteArrayInputStream(randomBytes(limit, 3)));
        String stored = blobStore.writeBlob(new ByteArrayInputStream(randomBytes(limit + 1, 4)));

        assertTrue(inline, inline.startsWith("0x"));
        assertFalse(stored, stored.startsWith("0x"));
    }

    @Test
    public void testCloudBackendsInlineNoMoreThanTheFileBackend() {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-blobs");
        config.set(StorageBackendTuningConfig.class, "blob.aws.region", "eu-west-1");
        assertEquals(BlobStoreStartupCoordinator.INLINE_LIMIT,
            BlobStoreStartupCoordinator.s3DataStore(StorageBackendConfig.load()).getMinRecordLength());

        config.set(StorageBackendTuningConfig.class, "blob.backend", "azure");
        config.set(StorageBackendTuningConfig.class, "blob.azure.connection.string", "cs");
        config.set(StorageBackendTuningConfig.class, "blob.azure.container", "blobs");
        assertEquals(BlobStoreStartupCoordinator.INLINE_LIMIT,
            BlobStoreStartupCoordinator.azureDataStore(StorageBackendConfig.load()).getMinRecordLength());
    }

    private void fileBlob(File directory) {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "file");
        config.set(StorageBackendTuningConfig.class, "blob.file.path", directory.getAbsolutePath());
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    @Test
    public void testAwsPropertiesUseTheSdkCredentialsChainByDefault() {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-blobs");
        config.set(StorageBackendTuningConfig.class, "blob.aws.region", "eu-west-1");

        Properties props = BlobStoreStartupCoordinator.s3DataStoreProperties(StorageBackendConfig.load());

        assertEquals("oak-blobs", props.getProperty(S3Constants.S3_BUCKET));
        assertEquals("eu-west-1", props.getProperty(S3Constants.S3_REGION));
        assertNull(props.getProperty(S3Constants.S3_END_POINT));
        assertNull(props.getProperty(S3Constants.PATH_STYLE_ACCESS));
        assertNull(props.getProperty(S3Constants.ACCESS_KEY));
        assertNull(props.getProperty(S3Constants.SECRET_KEY));
    }

    @Test
    public void testCloudflareR2PropertiesCarryEndpointPathStyleAndConfiguredKeys() {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-dev");
        config.set(StorageBackendTuningConfig.class, "blob.aws.region", "auto");
        config.set(StorageBackendTuningConfig.class, "blob.aws.endpoint", "https://acct.r2.cloudflarestorage.com");
        config.set(StorageBackendTuningConfig.class, "blob.aws.access.key.id", "key-id");
        config.set(StorageBackendTuningConfig.class, "blob.aws.secret.access.key", "secret");

        Properties props = BlobStoreStartupCoordinator.s3DataStoreProperties(StorageBackendConfig.load());

        assertEquals("auto", props.getProperty(S3Constants.S3_REGION));
        assertEquals("https://acct.r2.cloudflarestorage.com", props.getProperty(S3Constants.S3_END_POINT));
        assertEquals("true", props.getProperty(S3Constants.PATH_STYLE_ACCESS));
        assertEquals("key-id", props.getProperty(S3Constants.ACCESS_KEY));
        assertEquals("secret", props.getProperty(S3Constants.SECRET_KEY));
    }

    @Test
    public void testEndpointWithoutKeysNoLongerInjectsTestCredentials() {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-dev");
        config.set(StorageBackendTuningConfig.class, "blob.aws.endpoint", "http://127.0.0.1:4566");

        Properties props = BlobStoreStartupCoordinator.s3DataStoreProperties(StorageBackendConfig.load());

        assertNull(props.getProperty(S3Constants.ACCESS_KEY));
        assertNull(props.getProperty(S3Constants.SECRET_KEY));
    }

    @Test
    public void testS3PropertiesConfigureAClientThatReachesTheEndpoint() throws Exception {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-dev");
        config.set(StorageBackendTuningConfig.class, "blob.aws.endpoint", "http://127.0.0.1:1");
        config.set(StorageBackendTuningConfig.class, "blob.aws.access.key.id", "key-id");
        config.set(StorageBackendTuningConfig.class, "blob.aws.secret.access.key", "secret");
        Properties props = BlobStoreStartupCoordinator.s3DataStoreProperties(StorageBackendConfig.load());
        props.setProperty(S3Constants.S3_MAX_ERR_RETRY, "1");
        File storeDir = tempFolder.newFolder("validator-0");
        S3DataStore dataStore = new S3DataStore();
        dataStore.setProperties(props);

        try {
            dataStore.init(storeDir.getAbsolutePath());
            fail("Expected the unreachable endpoint to fail");
        } catch (DataStoreException e) {
            // Only the endpoint is missing: no client setting is absent or malformed.
            StringBuilder chain = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                assertFalse(chain.toString(), t instanceof NumberFormatException || t instanceof NullPointerException);
                chain.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
            }
            assertTrue(chain.toString(), chain.toString().contains("SdkClientException"));
        }
        // The data store cache lives under this validator's store, not under the working directory.
        assertTrue(new File(storeDir, "repository/datastore").isDirectory());
    }

    @Test
    public void testInitializeWrapsS3FailureWithoutLeakingTheSecret() throws Exception {
        config.set(StorageBackendTuningConfig.class, "blob.backend", "aws");
        config.set(StorageBackendTuningConfig.class, "blob.aws.bucket", "oak-dev");
        config.set(StorageBackendTuningConfig.class, "blob.aws.endpoint", "http://[malformed");
        config.set(StorageBackendTuningConfig.class, "blob.aws.access.key.id", "key-id");
        config.set(StorageBackendTuningConfig.class, "blob.aws.secret.access.key", "do-not-log-this-secret");
        File storeDir = tempFolder.newFolder("validator-1");

        try {
            coordinator.initialize(storeDir, StorageBackendConfig.load());
            fail("Expected IOException");
        } catch (IOException e) {
            assertTrue(e.getMessage().startsWith("S3 BlobStore initialization failed"));
            assertFalse(e.getMessage().contains("do-not-log-this-secret"));
        }
        assertTrue(new File(storeDir, "repository/datastore").isDirectory());
    }
}

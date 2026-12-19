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
import java.util.Properties;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import org.apache.jackrabbit.oak.blob.cloud.azure.blobstorage.AzureDataStore;
import org.apache.jackrabbit.oak.blob.cloud.s3.S3Constants;
import org.apache.jackrabbit.oak.blob.cloud.s3.S3DataStore;
import org.apache.jackrabbit.oak.plugins.blob.datastore.DataStoreBlobStore;
import org.apache.jackrabbit.oak.plugins.blob.datastore.OakFileDataStore;
import org.apache.jackrabbit.oak.segment.consensus.config.StorageBackendConfig;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class BlobStoreStartupCoordinator {

    private static final Logger log = LoggerFactory.getLogger(BlobStoreStartupCoordinator.class);

    /**
     * Largest binary kept inside its blob id rather than stored as an object, on every backend. Oak's file data store
     * defaults to it; its S3 and Azure data stores default to 16 KiB, whose ids are too long for a request URL.
     */
    static final int INLINE_LIMIT = 4096;

    StartupResult initialize(File storeDir, StorageBackendConfig config) throws IOException {
        switch (config.getBlobBackend()) {
            case FILE:
                return initializeFile(storeDir, config);
            case AZURE:
                return initializeAzure(storeDir, config);
            case AWS:
                return initializeAws(storeDir, config);
            default:
                throw new IOException("Unknown blob backend: " + config.getBlobBackend());
        }
    }

    private StartupResult initializeFile(File storeDir, StorageBackendConfig config) throws IOException {
        log.info("📦 Configuring file BlobStore (path={})...", config.getBlobFilePath());
        try {
            OakFileDataStore dataStore = new OakFileDataStore();
            dataStore.setPath(config.getBlobFilePath());
            dataStore.setMinRecordLength(INLINE_LIMIT);
            dataStore.init(storeDir.getAbsolutePath());

            BlobStore blobStore = new DataStoreBlobStore(dataStore);
            log.info("✅ Blob store: file (path={})", config.getBlobFilePath());
            return new StartupResult("file", blobStore);
        } catch (Exception e) {
            throw new IOException("File BlobStore initialization failed: " + e.getMessage(), e);
        }
    }

    private StartupResult initializeAzure(File storeDir, StorageBackendConfig config) throws IOException {
        log.info("📦 Configuring Azure BlobStore (container={})...", config.getBlobAzureContainer());
        try {
            BlobServiceClient serviceClient = new BlobServiceClientBuilder()
                .connectionString(config.getBlobAzureConnectionString())
                .buildClient();
            BlobContainerClient containerClient = serviceClient
                .getBlobContainerClient(config.getBlobAzureContainer());
            if (!containerClient.exists()) {
                containerClient.create();
                log.info("Created Azure Blob container: {}", config.getBlobAzureContainer());
            }

            AzureDataStore dataStore = azureDataStore(config);
            dataStore.init(storeDir.getAbsolutePath());

            BlobStore blobStore = new DataStoreBlobStore(dataStore);
            log.info("✅ Blob store: Azure Blob (container={})", config.getBlobAzureContainer());
            return new StartupResult("azure", blobStore);
        } catch (Exception e) {
            throw new IOException("Azure BlobStore initialization failed: " + e.getMessage(), e);
        }
    }

    private StartupResult initializeAws(File storeDir, StorageBackendConfig config) throws IOException {
        log.info("📦 Configuring S3 BlobStore (bucket={}, endpoint={})...", config.getBlobAwsBucket(),
            config.hasBlobAwsEndpointOverride() ? config.getBlobAwsEndpoint() : "aws");
        try {
            S3DataStore dataStore = s3DataStore(config);
            dataStore.init(storeDir.getAbsolutePath());

            BlobStore blobStore = new DataStoreBlobStore(dataStore);
            log.info("✅ Blob store: S3 (bucket={})", config.getBlobAwsBucket());
            return new StartupResult("aws", blobStore);
        } catch (Exception e) {
            throw new IOException("S3 BlobStore initialization failed: " + e.getMessage(), e);
        }
    }

    static AzureDataStore azureDataStore(StorageBackendConfig config) {
        AzureDataStore dataStore = new AzureDataStore();
        Properties props = new Properties();
        props.setProperty("connectionString", config.getBlobAzureConnectionString());
        props.setProperty("containerName", config.getBlobAzureContainer());
        dataStore.setProperties(props);
        dataStore.setMinRecordLength(INLINE_LIMIT);
        return dataStore;
    }

    static S3DataStore s3DataStore(StorageBackendConfig config) {
        S3DataStore dataStore = new S3DataStore();
        dataStore.setProperties(s3DataStoreProperties(config));
        dataStore.setMinRecordLength(INLINE_LIMIT);
        return dataStore;
    }

    /**
     * S3 DataStore properties. The client settings are the defaults of Oak's {@code aws.properties}, which the
     * S3 client requires. A custom endpoint (Cloudflare R2, other S3-compatible stores) uses path-style access;
     * credentials come from the configured key pair or, when unset, the AWS SDK default chain.
     */
    static Properties s3DataStoreProperties(StorageBackendConfig config) {
        Properties props = new Properties();
        props.setProperty(S3Constants.S3_CONN_TIMEOUT, "120000");
        props.setProperty(S3Constants.S3_SOCK_TIMEOUT, "120000");
        props.setProperty(S3Constants.S3_MAX_CONNS, "20");
        props.setProperty(S3Constants.S3_MAX_ERR_RETRY, "10");
        props.setProperty(S3Constants.S3_BUCKET, config.getBlobAwsBucket());
        props.setProperty(S3Constants.S3_REGION, config.getBlobAwsRegion());
        if (config.hasBlobAwsEndpointOverride()) {
            props.setProperty(S3Constants.S3_END_POINT, config.getBlobAwsEndpoint());
            props.setProperty(S3Constants.PATH_STYLE_ACCESS, "true");
        }
        if (config.getBlobAwsAccessKeyId() != null) {
            props.setProperty(S3Constants.ACCESS_KEY, config.getBlobAwsAccessKeyId());
            props.setProperty(S3Constants.SECRET_KEY, config.getBlobAwsSecretAccessKey());
        }
        return props;
    }

    record StartupResult(String blobStoreType, BlobStore blobStore) {
    }
}

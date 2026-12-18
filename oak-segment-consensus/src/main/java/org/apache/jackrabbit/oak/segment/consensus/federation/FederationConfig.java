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

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.jetbrains.annotations.Nullable;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * This member's federation settings. The enterprise id, mode, chain and registry make up the charter the
 * cluster's leader proposes; a member whose settings differ from the committed charter refuses writes.
 * Nothing is proposed while {@code enterprise.id} of {@link FederationTuningConfig} is empty.
 */
public final class FederationConfig {

    public static final long DEFAULT_POLL_MS = 10_000L;

    private final Charter charter;
    private final Path directoryFile;
    private final long pollMs;
    private final String rpcUrl;
    private final String registryCodeHash;

    FederationConfig(@Nullable Charter charter, @Nullable Path directoryFile, long pollMs) {
        this(charter, directoryFile, pollMs, "", "");
    }

    FederationConfig(@Nullable Charter charter, @Nullable Path directoryFile, long pollMs, String rpcUrl,
                     String registryCodeHash) {
        this.charter = charter;
        this.directoryFile = directoryFile;
        this.pollMs = pollMs;
        this.rpcUrl = rpcUrl;
        this.registryCodeHash = registryCodeHash;
    }

    /**
     * Reads {@link FederationTuningConfig} of the current configuration.
     *
     * @throws IllegalArgumentException when an enterprise is configured with an invalid charter
     */
    public static FederationConfig fromRuntime() {
        return from(ValidatorConfiguration.current().get(FederationTuningConfig.class),
            BlockchainConfig.getInstance());
    }

    /**
     * @throws IllegalArgumentException when an enterprise is configured with an invalid charter, or with a charter
     *                                  whose mode or chain differs from the payment mode's
     */
    public static FederationConfig from(FederationTuningConfig settings, BlockchainConfig blockchain) {
        String enterpriseId = settings.enterprise_id().trim();
        String file = settings.directory_file().trim();
        Charter charter = null;
        if (!enterpriseId.isEmpty()) {
            String mode = settings.mode().trim().isEmpty() ? blockchain.getMode().getKey() : settings.mode().trim();
            long chainId = settings.chain_id() >= 0 ? settings.chain_id()
                : BlockchainConfig.Mode.fromString(mode).getExpectedChainId();
            String registry = !settings.registry().trim().isEmpty() ? settings.registry().trim()
                : "mock".equals(mode) || "local".equals(mode) ? Charter.STATIC_REGISTRY : "";
            charter = Charter.of(enterpriseId, mode, chainId, registry);
            requirePaymentMode(charter, blockchain.getMode());
        }
        String rpcUrl = !settings.rpc_url().trim().isEmpty() ? settings.rpc_url().trim()
            : blockchain.getRpcUrl() != null ? blockchain.getRpcUrl() : "";
        FederationConfig config = new FederationConfig(charter, file.isEmpty() ? null : Paths.get(file),
            pollMs(settings), rpcUrl, settings.registry_codehash().trim());
        config.validate();
        return config;
    }

    /** Writes are paid in the payment mode, so a charter of another mode or chain would govern none of them. */
    private static void requirePaymentMode(Charter charter, BlockchainConfig.Mode paymentMode) {
        if (!paymentMode.getKey().equals(charter.getMode())) {
            throw new IllegalArgumentException("The charter's mode '" + charter.getMode()
                + "' differs from the payment mode '" + paymentMode.getKey() + "'");
        }
        if (charter.getChainId() != paymentMode.getExpectedChainId()) {
            throw new IllegalArgumentException("The charter's chain.id " + charter.getChainId()
                + " differs from chain id " + paymentMode.getExpectedChainId() + " of payment mode '"
                + paymentMode.getKey() + "'");
        }
    }

    /** A registry charter needs an RPC endpoint, and on mainnet a pinned registry code hash. */
    void validate() {
        if (charter == null || Charter.STATIC_REGISTRY.equals(charter.getRegistry())) {
            return;
        }
        if (rpcUrl.isEmpty()) {
            throw new IllegalArgumentException("rpc.url of the federation (or of the payment) configuration is required to read"
                + " registry " + charter.getRegistry());
        }
        if (directoryFile != null) {
            throw new IllegalArgumentException("directory.file applies only to a static registry");
        }
        if ("mainnet".equals(charter.getMode()) && registryCodeHash.isEmpty()) {
            throw new IllegalArgumentException("registry.codehash is required on mainnet");
        }
    }

    /** Where the leader reads the directory: the charter's registry, a static file, or nowhere. */
    @Nullable
    public DirectorySource directorySource() {
        if (charter == null) {
            return null;
        }
        if (!Charter.STATIC_REGISTRY.equals(charter.getRegistry())) {
            Web3j web3j = Web3j.build(new HttpService(rpcUrl));
            return new RegistryDirectorySource(RegistryDirectorySource.web3j(web3j, "local".equals(charter.getMode())),
                charter, registryCodeHash);
        }
        return directoryFile != null ? new StaticFileDirectorySource(directoryFile, charter) : null;
    }

    /** {@code poll.ms} of the current configuration, at least one second. */
    public static long pollMsFromRuntime() {
        return pollMs(ValidatorConfiguration.current().get(FederationTuningConfig.class));
    }

    private static long pollMs(FederationTuningConfig settings) {
        return Math.max(1000L, settings.poll_ms());
    }

    /** The charter this member expects, or null when no enterprise is configured. */
    @Nullable
    public Charter getCharter() {
        return charter;
    }

    @Nullable
    public Path getDirectoryFile() {
        return directoryFile;
    }

    public long getPollMs() {
        return pollMs;
    }
}

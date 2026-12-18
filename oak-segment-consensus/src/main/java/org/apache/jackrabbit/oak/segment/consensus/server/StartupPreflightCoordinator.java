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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.Supplier;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainRuntimeValidator;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.federation.FederationConfig;
import org.apache.jackrabbit.oak.segment.consensus.federation.FederationTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.security.PaymentModeBinding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StartupPreflightCoordinator {

    private static final Logger log = LoggerFactory.getLogger(StartupPreflightCoordinator.class);

    private final Supplier<BlockchainConfig> blockchainConfigSupplier;
    private final Supplier<ValidatorConfiguration> configurationSupplier;

    StartupPreflightCoordinator() {
        this(BlockchainConfig::getInstance);
    }

    StartupPreflightCoordinator(Supplier<BlockchainConfig> blockchainConfigSupplier) {
        this(blockchainConfigSupplier, ValidatorConfiguration::current);
    }

    StartupPreflightCoordinator(Supplier<BlockchainConfig> blockchainConfigSupplier,
                                Supplier<ValidatorConfiguration> configurationSupplier) {
        this.blockchainConfigSupplier = blockchainConfigSupplier;
        this.configurationSupplier = configurationSupplier;
    }

    File prepare(String storeDirectory) throws IOException {
        // Fail on a bad blockchain runtime before any storage, HTTP or Aeron resource exists.
        ValidatorConfiguration configuration = configurationSupplier.get();
        requireConfiguredMode(configuration);
        BlockchainConfig blockchainConfig = blockchainConfigSupplier.get();
        BlockchainRuntimeValidator.validate(blockchainConfig);
        // A charter must govern the writes this member admits: its mode and chain are the payment mode's.
        try {
            FederationConfig.from(configuration.get(FederationTuningConfig.class), blockchainConfig);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid federation configuration: " + e.getMessage(), e);
        }

        Path storePath = Paths.get(storeDirectory);
        if (!Files.exists(storePath)) {
            Files.createDirectories(storePath);
            log.info("Created store directory: {}", storePath);
        }
        PaymentModeBinding.bind(storePath, blockchainConfig.getMode());

        return new File(storeDirectory);
    }

    /** The payment mode is never taken from the built-in default or a blank value: neither may mean mock. */
    private static void requireConfiguredMode(ValidatorConfiguration configuration) {
        boolean configured = configuration.pidOf(BlockchainConfigTuningConfig.class).attributes().stream()
            .anyMatch(attribute -> "mode".equals(attribute.id())
                && attribute.source() != ValidatorConfiguration.Source.DEFAULT
                && attribute.value() != null && !attribute.value().toString().trim().isEmpty());
        if (!configured) {
            throw new IllegalStateException("The payment mode is not configured: set mode of "
                + ValidatorConfiguration.pid(BlockchainConfigTuningConfig.class) + " to mock, local or sepolia");
        }
    }
}

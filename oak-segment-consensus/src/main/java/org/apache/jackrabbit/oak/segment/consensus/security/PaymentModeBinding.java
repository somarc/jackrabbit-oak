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
package org.apache.jackrabbit.oak.segment.consensus.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The payment mode a store was created under. The first start records the mode and its chain id in
 * {@value #FILE_NAME} in the store directory; every later start must run in the same mode, so content admitted
 * with simulated (mock) payments never becomes the state of a chain-backed validator, nor the other way round.
 * Removing the file rebinds the store: a deliberate operator action, which no configuration change can make.
 */
public final class PaymentModeBinding {

    public static final String FILE_NAME = "payment-mode.properties";

    private static final Logger log = LoggerFactory.getLogger(PaymentModeBinding.class);
    private static final String MODE = "mode";
    private static final String CHAIN_ID = "chainId";

    private PaymentModeBinding() {
    }

    /**
     * Records {@code mode} for a store without a binding, or checks it against the recorded one.
     *
     * @throws IllegalStateException if the store was created under another mode or chain id
     */
    public static void bind(Path storeDirectory, BlockchainConfig.Mode mode) throws IOException {
        Path file = storeDirectory.resolve(FILE_NAME);
        String chainId = Long.toString(mode.getExpectedChainId());
        if (!Files.exists(file)) {
            Properties binding = new Properties();
            binding.setProperty(MODE, mode.getKey());
            binding.setProperty(CHAIN_ID, chainId);
            KeystoreCrypto.store(file, binding, "Payment mode this store was created under (PaymentModeBinding)");
            log.info("Store bound to payment mode {} (chain id {}): {}", mode.getKey(), chainId, file);
            return;
        }
        Properties recorded = KeystoreCrypto.load(file);
        String recordedMode = recorded.getProperty(MODE, "").trim();
        String recordedChainId = recorded.getProperty(CHAIN_ID, "").trim();
        if (!mode.getKey().equals(recordedMode) || !chainId.equals(recordedChainId)) {
            throw new IllegalStateException("This store was created in payment mode '" + recordedMode + "' (chain id "
                + recordedChainId + ") and cannot be opened in mode '" + mode.getKey() + "' (chain id " + chainId
                + "): content admitted under one payment mode must not become the state of another. Use a new store "
                + "for '" + mode.getKey() + "', or run this one in '" + recordedMode + "'. The binding is " + file);
        }
    }
}

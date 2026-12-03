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

import java.util.Locale;

import org.apache.jackrabbit.oak.segment.consensus.config.RuntimeConfigValueResolver;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;

/**
 * Verifies, on every member, that the wallet signed what a replicated write or delete applies, in every
 * blockchain mode. The result depends only on the replicated command, so a bad signature is rejected the same
 * way everywhere; a member that cannot verify at all stops instead of skipping what the others apply.
 * Every member must run with the same setting.
 */
public final class ReplicatedSignatureCheck {

    public static final String ENABLED_PROPERTY = "oak.consensus.verifySignaturesOnApply";
    public static final String ENABLED_ENV = "OAK_CONSENSUS_VERIFY_SIGNATURES_ON_APPLY";

    public static final ReplicatedSignatureCheck OFF = new ReplicatedSignatureCheck(false);
    public static final ReplicatedSignatureCheck ON = new ReplicatedSignatureCheck(true);

    private final boolean enabled;

    private ReplicatedSignatureCheck(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * On unless set to {@code false}; any value other than {@code true} or {@code false} fails startup, so a
     * typo cannot turn the check off.
     */
    public static ReplicatedSignatureCheck fromConfig() {
        String value = RuntimeConfigValueResolver.readString(ENABLED_PROPERTY, ENABLED_ENV, null);
        if (!RuntimeConfigValueResolver.hasText(value)) {
            return ON;
        }
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true":
                return ON;
            case "false":
                return OFF;
            default:
                throw new IllegalArgumentException(ENABLED_PROPERTY + " must be true or false");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * @param signedText the exact text the wallet signed: a write's message, a delete's path
     * @throws MutationRejectedException if the signature is not the wallet's EIP-191 signature over the text
     * @throws IllegalStateException if this member cannot verify signatures
     */
    public void require(String signedText, String signature, String walletAddress) {
        if (!enabled) {
            return;
        }
        if (!EthereumSignatureVerifier.isFullVerificationAvailable()) {
            throw new IllegalStateException("Cannot verify replicated signatures: "
                + EthereumSignatureVerifier.getAvailabilityReason());
        }
        if (!EthereumSignatureVerifier.verifySignature(signedText, signature, walletAddress)) {
            throw new MutationRejectedException("Signature verification failed for wallet " + walletAddress);
        }
    }
}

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

import org.apache.jackrabbit.oak.segment.consensus.config.NodeRuntimeTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.spi.state.NodeState;

import java.util.HexFormat;

/**
 * Verifies, on every member, that the wallet signed what a replicated write or delete applies, in every
 * blockchain mode. The result depends only on the replicated command, so a bad signature is rejected the same
 * way everywhere; a member that cannot verify at all stops instead of skipping what the others apply.
 * Every member must run with the same setting.
 */
public final class ReplicatedSignatureCheck {

    public static final ReplicatedSignatureCheck OFF = new ReplicatedSignatureCheck(false);
    public static final ReplicatedSignatureCheck ON = new ReplicatedSignatureCheck(true);

    private final boolean enabled;

    private ReplicatedSignatureCheck(boolean enabled) {
        this.enabled = enabled;
    }

    /** On unless {@code verify.signatures.on.apply} is false. */
    public static ReplicatedSignatureCheck fromConfig() {
        return ValidatorConfiguration.current().get(NodeRuntimeTuningConfig.class).verify_signatures_on_apply() ? ON : OFF;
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

    /**
     * Checks a replicated envelope write or delete without a clock: its proposal id against the envelope's digest
     * in this member's domain over {@code root}, its binary against {@code blobId}, and its path against the one
     * derived from signed fields (a delete's signed {@code contentPath}). These bindings are checked whatever the
     * setting; the wallet's signature over the digest only when this check is enabled.
     *
     * @throws MutationRejectedException if any of them does not match, or before genesis
     * @throws IllegalStateException if this member cannot verify signatures
     */
    public void requireEnvelope(OakEnvelope envelope, NodeState root, String proposalId, String path,
                                String blobId, String signature) {
        OakEnvelope.Domain domain = OakEnvelope.Domain.current(root);
        if (domain == null) {
            throw new MutationRejectedException("Envelope entry before genesis: no domain salt");
        }
        String digest = envelope.digest(domain);
        if (!digest.equalsIgnoreCase(proposalId)) {
            throw new MutationRejectedException("proposalId " + proposalId + " is not the envelope digest " + digest);
        }
        if (envelope.kind() == OakEnvelope.Kind.WRITE) {
            envelope.requireBinary(blobId);
        }
        String signedPath = envelope.kind() == OakEnvelope.Kind.WRITE
            ? envelope.writePath(RecordContract.collection(root, envelope.contentType()), proposalId)
            : envelope.contentPath();
        if (!signedPath.equals(path)) {
            throw new MutationRejectedException("Path " + path + " is not the signed path " + signedPath);
        }
        if (!enabled) {
            return;
        }
        if (!EthereumSignatureVerifier.isFullVerificationAvailable()) {
            throw new IllegalStateException("Cannot verify replicated signatures: "
                + EthereumSignatureVerifier.getAvailabilityReason());
        }
        if (!EthereumSignatureVerifier.verifyDigestSignature(
                HexFormat.of().parseHex(digest.substring(2)), signature, envelope.wallet())) {
            throw new MutationRejectedException("Envelope signature verification failed for wallet "
                + envelope.wallet());
        }
    }
}

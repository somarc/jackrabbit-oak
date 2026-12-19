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
package org.apache.jackrabbit.oak.segment.http.server.handlers;

import org.apache.jackrabbit.oak.spi.blob.BlobOptions;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueuePolicy;
import org.apache.jackrabbit.oak.segment.consensus.security.EthereumSignatureVerifier;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.segment.consensus.validation.ValidationResult;
import org.apache.jackrabbit.oak.segment.consensus.validation.WalletValidator;
import org.apache.jackrabbit.oak.segment.consensus.genesis.CanonicalGenesisContent;
import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.model.ClientRegistration;
import org.apache.jackrabbit.oak.segment.http.server.util.ApiErrorUtil;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Handler for write proposals (`/v1/propose-write`).
 */
public class WriteProposalHandler {

    private static final Logger log = LoggerFactory.getLogger(WriteProposalHandler.class);
    private static final int CAPABILITY_VALIDATOR_HOSTED_BINARY = 1 << 0;

    private final ServerContext context;
    private final LongSupplier clock;

    public WriteProposalHandler(ServerContext context) {
        this(context, System::currentTimeMillis);
    }

    WriteProposalHandler(ServerContext context, LongSupplier clock) {
        this.context = context;
        this.clock = clock;
    }

    /**
     * Handle POST /v1/propose-write - Signed write transaction endpoint.
     */
    public void handleProposeWrite(HttpServletRequest request, HttpServletResponse response) throws IOException {
        // Check if Aeron consensus engine is configured (ONLY mode supported)
        if (context.aeronConsensusEngine == null) {
            ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Aeron consensus engine not configured");
            return;
        }

        if (ProposalRequestSupport.rejectIfUnhealthy(context, "proposal", response)) {
            return;
        }

        // Shard routing decides which cluster owns the wallet prefix. Within that
        // cluster, only the current leader may originate Aeron proposals. Followers
        // must redirect the caller to the leader rather than sending ingress with a
        // potentially stale term.

        try {
            // ============================================================
            // MULTIPART FORM DATA SUPPORT
            // Handles binary uploads elegantly without base64 encoding
            // ============================================================
            String wallet = null;
            String signature = null;
            String message = null;
            String contentType = null;
            String ethereumTxHash = null;
            String clientProposalId = null;
            String organization = null;  // ADR 037: Organization-scoped content paths
            String rawNamespace = null;   // Enterprise namespace a listed writer writes into (federated only)
            String removedBinaryField = null; // ipfsCid / intentToken: binary references are no longer accepted
            jakarta.servlet.http.Part binaryPart = null;
            byte[] binaryBytes = null;
            String mimeType = null;
            String fileName = null;
            // Signed admission envelope (EIP-712): present when envelopeVersion is sent
            String envelopeVersion = null;
            String createdAt = null;
            String deadline = null;
            String envelopeSalt = null;
            String signedMimeType = null;

            String requestContentType = request.getContentType();
            boolean isMultipart = requestContentType != null && requestContentType.toLowerCase().startsWith("multipart/");

            if (isMultipart) {
                log.debug("📦 Processing MULTIPART form data upload");

                // Parse multipart request
                java.util.Collection<jakarta.servlet.http.Part> parts = request.getParts();
                for (jakarta.servlet.http.Part part : parts) {
                    String partName = part.getName();

                    if (part.getSubmittedFileName() != null) {
                        // This is a file upload
                        fileName = part.getSubmittedFileName();
                        mimeType = part.getContentType();

                        // Streamed into the blob store later; the container spools large parts to disk.
                        binaryPart = part;
                        log.debug("📎 Received file: {} ({} bytes, {})", fileName, part.getSize(), mimeType);

                    } else {
                        // This is a form field
                        String value = new String(part.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

                        switch (partName) {
                            case "walletAddress": case "wallet": wallet = value; break;
                            case "signature": signature = value; break;
                            case "message": message = value; break;
                            case "contentType": contentType = value; break;
                            case "ethereumTxHash": ethereumTxHash = value; break;
                            case "proposalId": clientProposalId = value; break;
                            case "organization": organization = value; break;  // ADR 037
                            case "namespace": rawNamespace = value; break;
                            case "envelopeVersion": envelopeVersion = value; break;
                            case "createdAt": createdAt = value; break;
                            case "deadline": deadline = value; break;
                            case "salt": envelopeSalt = value; break;
                            case "mimeType": signedMimeType = value; break;
                            case "ipfsCid": case "intentToken":
                                if (!value.trim().isEmpty()) {
                                    removedBinaryField = partName;
                                }
                                break;
                        }
                    }
                }
            } else {
                // Standard URL-encoded form (existing path)
                wallet = request.getParameter("walletAddress");
                if (wallet == null || wallet.isEmpty()) {
                    wallet = request.getParameter("wallet"); // Fallback for backward compatibility
                }
                signature = request.getParameter("signature");
                message = request.getParameter("message");
                contentType = request.getParameter("contentType");
                ethereumTxHash = request.getParameter("ethereumTxHash");
                clientProposalId = request.getParameter("proposalId");
                organization = request.getParameter("organization");  // ADR 037
                rawNamespace = request.getParameter("namespace");
                envelopeVersion = request.getParameter("envelopeVersion");
                createdAt = request.getParameter("createdAt");
                deadline = request.getParameter("deadline");
                envelopeSalt = request.getParameter("salt");
                signedMimeType = request.getParameter("mimeType");
                for (String field : new String[] {"ipfsCid", "intentToken"}) {
                    String value = request.getParameter(field);
                    if (value != null && !value.trim().isEmpty()) {
                        removedBinaryField = field;
                    }
                }

                // Legacy base64 binary (for backward compatibility, but discouraged)
                String binaryData = request.getParameter("binaryData");
                if (binaryData != null && !binaryData.isEmpty()) {
                    log.debug("⚠️  Using legacy base64 binary upload (consider multipart for large files)");
                    mimeType = request.getParameter("mimeType");
                    try {
                        String cleanedBase64 = binaryData.replace(' ', '+').replaceAll("\\s", "");
                        binaryBytes = java.util.Base64.getDecoder().decode(cleanedBase64);
                    } catch (IllegalArgumentException e) {
                        log.warn("⚠️  Invalid base64 binary data: {}", e.getMessage());
                    }
                }
            }

            // ✅ REFACTORED: Validate Ethereum address using WalletValidator
            ValidationResult<String> walletValidation = WalletValidator.validate(wallet);
            if (!walletValidation.isValid()) {
                log.warn("❌ API REJECTED: {}", walletValidation.getError());
                reject(response, walletValidation.getHttpStatus(), null, walletValidation.getError());
                return;
            }
            String normalizedWallet = walletValidation.getNormalizedValue();

            if (CanonicalGenesisContent.isReservedMutation(normalizedWallet, null)) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_FORBIDDEN,
                    "genesis_namespace_reserved", "The zero-wallet namespace is reserved for canonical genesis.");
                return;
            }

            String namespace = ProposalRequestSupport.resolveNamespace(rawNamespace, normalizedWallet, response);
            if (namespace != null && CanonicalGenesisContent.isReservedMutation(namespace, null)) {
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_FORBIDDEN,
                    "genesis_namespace_reserved", "The zero-wallet namespace is reserved for canonical genesis.");
                return;
            }
            if (namespace == null || !ProposalRequestSupport.allowShardAndLeader(
                    context, normalizedWallet, namespace, "/v1/propose-write", response)) {
                return;
            }

            // ============================================================
            // ORGANIZATION VALIDATION (ADR 037)
            // ============================================================
            // Optional: allows multi-brand wallets (one wallet, multiple orgs)
            String orgValidationError = WalletPathUtil.validateOrganization(organization);
            if (orgValidationError != null) {
                log.warn("❌ API REJECTED: Invalid organization '{}': {}", organization, orgValidationError);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null, orgValidationError);
                return;
            }
            if (organization != null && !organization.isEmpty()) {
                log.debug("🏢 Organization: {} (wallet: {})", organization, normalizedWallet.substring(0, 10) + "...");
            }

            // PATH ENFORCEMENT: wallet address is the primary identifier, clientId is secondary
            ProposalRequestSupport.ClientLookup lookup =
                ProposalRequestSupport.lookupClient(context, request, normalizedWallet);
            ClientRegistration clientReg = lookup.registration;
            String clientId = lookup.clientId;

            if (clientReg == null) {
                log.warn("🚫 Write rejected: Wallet {} not registered", normalizedWallet);
                ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_FORBIDDEN,
                    String.format("Wallet %s not registered. Please register via /v1/register-client with walletAddress=%s before writing.",
                        normalizedWallet, normalizedWallet));
                return;
            }

            // Verify wallet matches registered client's wallet (double-check)
            if (clientReg.walletAddress != null && !clientReg.walletAddress.isEmpty()) {
                String registeredWallet = clientReg.walletAddress.toLowerCase();
                if (!normalizedWallet.equals(registeredWallet)) {
                    log.warn("🚫 Write rejected: Wallet mismatch for client {}", clientId);
                    log.warn("   Requested wallet: {}", normalizedWallet);
                    log.warn("   Registered wallet: {}", registeredWallet);
                    String registeredShard = WalletPathUtil.getShardRoot(registeredWallet);
                    String attemptedShard = WalletPathUtil.getShardRoot(normalizedWallet);
                    ApiErrorUtil.sendJsonError(response, HttpServletResponse.SC_FORBIDDEN,
                        String.format("Path enforcement violation: Client %s can only write to shard %s, " +
                                     "but attempted to write to shard %s",
                                     clientId, registeredShard, attemptedShard));
                    return;
                }
            } else {
                // Client registered but no wallet address - this shouldn't happen, but log warning
                log.warn("⚠️  Client {} registered without wallet address - allowing write but path enforcement not possible", clientId);
            }

            // Set clientId if not already set
            if (clientId == null) {
                clientId = clientReg.clientId;
            }

            log.debug("Client lookup: wallet={}, clientId={}, registeredClients.size()={}",
                normalizedWallet, clientId, context.registeredClients.size());

            // Binaries travel only as the validator-hosted payload of this request (ADR 059).
            if (removedBinaryField != null) {
                reject(response, HttpServletResponse.SC_BAD_REQUEST, "binary_reference_unsupported",
                    removedBinaryField + " is no longer supported. Send the binary as the multipart file "
                    + "or base64 binaryData of this write proposal.");
                return;
            }
            long binaryLength = binaryPart != null ? binaryPart.getSize() : binaryBytes != null ? binaryBytes.length : 0;
            boolean hasBinaryPayload = binaryLength > 0;

            // The signature covers the message as submitted, so the validator never supplies one.
            if (message == null || message.isEmpty()) {
                reject(response, HttpServletResponse.SC_BAD_REQUEST, "message_required",
                    "message is required: sign it and send it exactly as signed.");
                return;
            }
            boolean envelopeRequest = ProposalRequestSupport.isEnvelopeRequest(envelopeVersion);
            if (!envelopeRequest) {
                if (contentType == null || contentType.isEmpty()) {
                    contentType = "page";
                }
                String contentTypeError = WalletPathUtil.validateContentType(contentType);
                if (contentTypeError != null) {
                    reject(response, HttpServletResponse.SC_BAD_REQUEST, "invalid_content_type", contentTypeError);
                    return;
                }
            }

            // ============================================================
            // SIGNATURE VALIDATION (strict even in MOCK mode for testing)
            // ============================================================
            if (signature == null || signature.isEmpty()) {
                log.warn("❌ API REJECTED: Missing signature");
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Missing signature. All writes require a signature (even in mock mode for testing).");
                return;
            }

            // Validate signature format: must start with 0x and be hex
            signature = signature.trim();
            if (!signature.startsWith("0x")) {
                log.warn("❌ API REJECTED: Signature must start with '0x': {}", signature);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Invalid signature format: must start with '0x'");
                return;
            }

            // Validate signature is valid hex after 0x prefix
            String sigHex = signature.substring(2);
            if (sigHex.isEmpty()) {
                log.warn("❌ API REJECTED: Signature too short: {}", signature);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Invalid signature: too short (need hex data after 0x)");
                return;
            }

            if (!sigHex.matches("[a-fA-F0-9]+")) {
                log.warn("❌ API REJECTED: Signature contains non-hex characters: {}", signature);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Invalid signature format: must be valid hexadecimal after '0x'");
                return;
            }

            log.debug("🔐 WALLET-BASED WRITE: client={}, wallet={}, contentType={}", clientId, wallet, contentType);

            // ============================================================
            // CRYPTOGRAPHIC SIGNATURE VERIFICATION
            // Verifies that the signature was created by the claimed wallet
            // ============================================================
            if (!EthereumSignatureVerifier.isFullVerificationAvailable()) {
                log.error("❌ Full Ethereum signature verification unavailable: {}",
                    EthereumSignatureVerifier.getAvailabilityReason());
                reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, null,
                    "Full Ethereum signature verification unavailable. Validator is missing required Bouncy Castle support.");
                return;
            }

            OakEnvelope envelope = null;
            String proposalId = null;
            if (envelopeRequest) {
                OakEnvelope.Domain domain = ProposalRequestSupport.envelopeDomain(context, envelopeVersion, response);
                if (domain == null) {
                    return;
                }
                // The binary is hashed as received, before anything is stored.
                String binarySha256 = OakEnvelope.NO_BINARY;
                if (hasBinaryPayload) {
                    MessageDigest digest = OakEnvelope.sha256Digest();
                    try (InputStream in = new DigestInputStream(binaryPart != null
                            ? binaryPart.getInputStream() : new java.io.ByteArrayInputStream(binaryBytes), digest)) {
                        binaryLength = in.transferTo(java.io.OutputStream.nullOutputStream());
                    }
                    binarySha256 = "0x" + HexFormat.of().formatHex(digest.digest());
                }
                String signedMime = signedMimeType != null ? signedMimeType : "";
                if (hasBinaryPayload == signedMime.isEmpty()) {
                    reject(response, HttpServletResponse.SC_BAD_REQUEST, "invalid_envelope",
                        "mimeType must be signed with a binary and empty without one.");
                    return;
                }
                try {
                    envelope = OakEnvelope.write(normalizedWallet, rawNamespace, organization, contentType,
                        OakEnvelope.messageHash(message), binarySha256, binaryLength, signedMime,
                        OakEnvelope.parseUint64(createdAt, "createdAt"), OakEnvelope.parseUint64(deadline, "deadline"),
                        envelopeSalt);
                } catch (IllegalArgumentException e) {
                    ProposalRequestSupport.rejectInvalidEnvelope(context, response, e.getMessage());
                    return;
                }
                proposalId = ProposalRequestSupport.admitEnvelope(context, envelope, domain, clientProposalId,
                    signature, clock.getAsLong(), response);
                if (proposalId == null) {
                    return;
                }
                contentType = envelope.contentType();
                mimeType = envelope.mimeType();
            } else {
                if (ProposalRequestSupport.rejectLegacy(context, response)) {
                    return;
                }
                // The client signs the message exactly as submitted
                if (!EthereumSignatureVerifier.verifySignature(message, signature, wallet)) {
                    log.warn("❌ API REJECTED: Signature verification failed for wallet {}", wallet);
                    reject(response, HttpServletResponse.SC_UNAUTHORIZED, null,
                        "Signature verification failed. The signature does not match the claimed wallet address.");
                    return;
                }
            }
            log.debug("✅ Signature cryptographically verified for wallet {}", wallet);

            // ============================================================
            // TRANSACTION HASH VALIDATION
            // ============================================================
            if (ethereumTxHash == null || ethereumTxHash.isEmpty()) {
                log.warn("❌ API REJECTED: Missing ethereumTxHash");
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Missing ethereumTxHash parameter. Must provide Ethereum transaction hash from authorizeWrite() call.");
                return;
            }

            // Validate tx hash format: must start with 0x and be valid hex
            ethereumTxHash = ethereumTxHash.trim();
            if (!ethereumTxHash.startsWith("0x")) {
                log.warn("❌ API REJECTED: Transaction hash must start with '0x': {}", ethereumTxHash);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Invalid ethereumTxHash format: must start with '0x'");
                return;
            }

            String txHex = ethereumTxHash.substring(2);
            if (txHex.length() < 8) {  // Minimum reasonable tx hash length
                log.warn("❌ API REJECTED: Transaction hash too short: {}", ethereumTxHash);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Invalid ethereumTxHash: too short (expected at least 8 hex characters)");
                return;
            }

            if (!txHex.matches("[a-fA-F0-9]+")) {
                log.warn("❌ API REJECTED: Transaction hash contains non-hex characters: {}", ethereumTxHash);
                reject(response, HttpServletResponse.SC_BAD_REQUEST, null,
                    "Invalid ethereumTxHash format: must be valid hexadecimal");
                return;
            }

            // ADR 059: Validator-hosted binary uploads are governed by explicit backend policy.
            if (hasBinaryPayload && !ProposalQueuePolicy.isValidatorHostedBinaryUploadEnabled()) {
                reject(response, HttpServletResponse.SC_FORBIDDEN, "validator_binary_upload_disabled",
                    "Validator-hosted binary upload is currently disabled on this validator.");
                return;
            }

            // Build wallet-scoped content path (with optional organization - ADR 037)
            String[] shardLevels = WalletPathUtil.getShardLevels(namespace);
            String shardId = String.join("-", shardLevels);
            String contentRoot = WalletPathUtil.getContentPath(namespace, organization);
            log.debug("🪣 Using wallet shard: {} (org: {}, contentRoot: {})", shardId,
                organization != null ? organization : "none", contentRoot);

            if (envelope == null) {
                String proposalIdError = ProposalRequestSupport.proposalIdError(clientProposalId,
                    "authorize/payment contract");
                if (proposalIdError != null) {
                    reject(response, HttpServletResponse.SC_BAD_REQUEST, null, proposalIdError);
                    return;
                }
                proposalId = ProposalRequestSupport.normalizeProposalId(clientProposalId.trim());
            }
            if (ProposalRequestSupport.rejectDuplicate(context, proposalId, response)) {
                return;
            }

            // Fields are projected onto the record exactly as every member will apply them.
            NodeState authoritativeRoot = context.authoritativeRoot();
            String fieldError = RecordContract.validate(authoritativeRoot, contentType, message);
            if (fieldError != null) {
                reject(response, HttpServletResponse.SC_BAD_REQUEST, "invalid_fields", fieldError);
                return;
            }
            String collection = RecordContract.collection(authoritativeRoot, contentType);

            // Millisecond time alone collides for concurrent writes; the proposalId prefix keeps names unique.
            // An envelope write takes its time from the signed createdAt, so every member derives the same path.
            String fullPath = envelope != null ? envelope.writePath(collection, proposalId)
                : contentRoot + "/" + collection + "/" + contentType + "-" + clock.getAsLong() + "-"
                    + proposalId.substring(2, 10).toLowerCase(java.util.Locale.ROOT);

            // Check if proposal queue manager is available
            if (context.proposalQueueManager == null) {
                reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, null,
                    "Proposal queue unavailable. Clients must use queued verification.");
                return;
            }

            // 📦 Store the binary only once the request is otherwise valid, and before it is queued.
            String blobId = null;
            if (hasBinaryPayload) {
                if (context.blobStore == null) {
                    reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "binary_upload_failed",
                        "No blob store is available, so the write was not queued.");
                    return;
                }
                try (java.io.InputStream binaryStream = binaryPart != null
                        ? binaryPart.getInputStream() : new java.io.ByteArrayInputStream(binaryBytes)) {
                    // Synchronous, so the bytes are in the store before the proposal is queued.
                    blobId = context.blobStore.writeBlob(binaryStream,
                        new BlobOptions().setUpload(BlobOptions.UploadType.SYNCHRONOUS));
                } catch (Exception e) {
                    log.error("❌ Failed to store binary ({} bytes): {}", binaryLength, e.getMessage(), e);
                    reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "binary_upload_failed",
                        "The binary could not be stored, so the write was not queued. Retry later.");
                    return;
                }
                log.debug("✅ Binary stored: {} ({} bytes, mime: {})",
                    blobId, binaryLength, mimeType != null ? mimeType : "unknown");
                if (envelope != null) {
                    try {
                        envelope.requireBinary(blobId);
                    } catch (MutationRejectedException e) {
                        log.error("❌ Stored binary {} is not the signed binary: {}", blobId, e.getMessage());
                        reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "binary_upload_failed",
                            "The stored binary does not match the signed hash, so the write was not queued.");
                        return;
                    }
                }
            }

            // Queue proposal (waiting for Ethereum confirmation)
            log.debug("📥 Queuing proposal {} (tx: {}, blobId: {}), waiting for Ethereum confirmation",
                proposalId, ethereumTxHash, blobId != null ? blobId : "none");

            if (envelope != null) {
                context.proposalQueueManager.queueEnvelopeWrite(proposalId, ethereumTxHash, normalizedWallet,
                    fullPath, message, signature, blobId, mimeType, envelope);
            } else {
                context.proposalQueueManager.queueProposal(
                    proposalId,
                    ethereumTxHash,
                    normalizedWallet,
                    fullPath,
                    contentType,
                    message,
                    signature, // Already validated - no fallback needed
                    blobId,
                    mimeType != null ? mimeType : "application/octet-stream"
                );
            }
            if (blobId != null && !blobId.isEmpty()) {
                log.debug("📎 Binary blob attached to proposal {}: blobId={}, mimeType={}",
                    proposalId, blobId, mimeType);
            } else {
                log.debug("📝 Text-only proposal {} (no binary)", proposalId);
            }

            // Track API acceptance (proposal successfully queued)
            context.apiAcceptedRequests.incrementAndGet();

            // Return queued status (202 Accepted)
            response.setContentType("application/json");
            Map<String, Object> resultPayload = ProposalRequestSupport.acceptedEnvelope(proposalId);
            resultPayload.put("state", "PENDING");
            resultPayload.put("message", "Proposal queued, waiting for Ethereum confirmation");
            resultPayload.put("ethereumTxHash", ethereumTxHash);
            resultPayload.put("proposalIdSource", envelope != null ? "envelope" : "client");
            resultPayload.put("timeoutTimestamp", System.currentTimeMillis() + ProposalQueuePolicy.confirmationTimeoutMs());
            resultPayload.put("wallet", wallet);
            resultPayload.put("storagePath", fullPath);
            resultPayload.put("contentType", contentType);
            JsonOutputUtil.write(response, HttpServletResponse.SC_ACCEPTED, resultPayload);
            log.debug("✅ Proposal {} queued successfully", proposalId);

        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("❌ Proposal queue overloaded: {}", e.getMessage());
            reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "queue_overloaded",
                "Proposal queue overloaded. Retry in a few seconds.");
        } catch (Exception e) {
            log.error("❌ Test write failed", e);
            ApiErrorUtil.sendFailure(response, e, "Test write failed");
        }
    }

    private void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        context.apiRejectedRequests.incrementAndGet();
        ApiErrorUtil.sendJsonError(response, status, code, message);
    }
}

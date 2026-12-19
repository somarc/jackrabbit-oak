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
package org.apache.jackrabbit.oak.segment.consensus.service;

import org.agrona.concurrent.AgentTerminationException;
import org.apache.jackrabbit.oak.api.PropertyState;
import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.plugins.blob.BlobStoreBlob;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.consensus.federation.NamespaceAuthority;
import org.apache.jackrabbit.oak.segment.consensus.genesis.CanonicalGenesisContent;
import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.segment.consensus.security.ReplicatedSignatureCheck;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.state.NodeBuilder;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

/**
 * Service responsible for applying replicated writes to the Oak FileStore.
 * 
 * <p>Extracted from ConsensusApiHandler to isolate write application logic
 * and improve testability. This service is called from AeronConsensusEngine
 * after Aeron replicates the write to all nodes.
 * 
 * <p><strong>Deterministic State Machine:</strong>
 * All nodes execute the same writes in the same order, producing identical HEADs.
 * This is guaranteed by Aeron's Raft consensus.
 * 
 * <p><strong>Responsibilities:</strong>
 * <ul>
 *   <li>Apply write proposals to Oak NodeStore</li>
 *   <li>Handle binary content with BlobStore</li>
 *   <li>Enrich wallet nodes with metadata</li>
 *   <li>Extract organization from paths (ADR 037)</li>
 * </ul>
 */
public class WriteApplicationService {
    
    private static final Logger log = LoggerFactory.getLogger(WriteApplicationService.class);
    
    private final FileStore fileStore;
    private final Supplier<NodeStore> nodeStoreSupplier;
    private final Supplier<BlobStore> blobStoreSupplier;
    private final FileStoreFlushService flushService;
    
    // Optional callbacks for integration
    private HeadUpdateCallback headUpdateCallback;
    private SSEEventCallback sseEventCallback;
    private DurabilityCallback durabilityCallback;
    private ReplicatedSignatureCheck signatureCheck = ReplicatedSignatureCheck.OFF;
    
    public WriteApplicationService(
            @NotNull FileStore fileStore,
            @NotNull Supplier<NodeStore> nodeStoreSupplier,
            @NotNull Supplier<BlobStore> blobStoreSupplier,
            @NotNull FileStoreFlushService flushService) {
        this.fileStore = fileStore;
        this.nodeStoreSupplier = nodeStoreSupplier;
        this.blobStoreSupplier = blobStoreSupplier;
        this.flushService = flushService;
    }
    
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Callback Setters
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    
    public void setHeadUpdateCallback(HeadUpdateCallback callback) {
        this.headUpdateCallback = callback;
    }
    
    public void setSseEventCallback(SSEEventCallback callback) {
        this.sseEventCallback = callback;
    }
    
    public void setDurabilityCallback(DurabilityCallback callback) {
        this.durabilityCallback = callback;
    }

    public void setSignatureCheck(@NotNull ReplicatedSignatureCheck signatureCheck) {
        this.signatureCheck = signatureCheck;
    }
    
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Main Write Application
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    
    /**
     * Apply a replicated write to the FileStore.
     * 
     * <p>This method is called from AeronConsensusEngine.onSessionMessage() after
     * Aeron replicates the write to all nodes via Raft consensus.
     * 
     * <p><strong>Deterministic:</strong> All nodes execute this identically,
     * producing the same HEAD.
     * 
     * @param walletAddress Ethereum wallet address (normalized)
     * @param path Full Oak path for the content
     * @param contentType Content type (e.g., "page", "asset")
     * @param message Content message/body
     * @param signature Cryptographic signature (required)
     * @param blobId Blob ID for binary content
     * @param mimeType MIME type for binary content
     * @param auditMetadata proposal id (durability tracking, ADR 026), command time and applied log position
     * @return The new HEAD after the write
     * @throws MutationRejectedException if the write is rejected deterministically (e.g. null signature)
     * @throws RuntimeException if write fails
     */
    @NotNull
    public String applyWriteWithAuditMetadata(
            @NotNull String walletAddress,
            @NotNull String path,
            @Nullable String contentType,
            @Nullable String message,
            @NotNull String signature,
            @Nullable String blobId,
            @Nullable String mimeType,
            @Nullable MutationAuditMetadata auditMetadata) {
        String proposalId = auditMetadata != null ? auditMetadata.getProposalId() : null;
        // Replicated writes carry Aeron's command timestamp; only legacy direct calls fall back to the local clock.
        Long commandTimestamp = auditMetadata != null ? auditMetadata.getAppliedAt() : null;
        long appliedAt = commandTimestamp != null ? commandTimestamp : System.currentTimeMillis();
        
        try {
            CanonicalGenesisContent.requireMutable(walletAddress, path);
            log.debug("✈️  APPLYING REPLICATED WRITE: wallet={}, path={}, blobId={}", walletAddress, path, blobId);
            NodeStore nodeStore = MutationApplySupport.requireNodeStore(nodeStoreSupplier);
            NodeState root = nodeStore.getRoot();
            if (AppliedProposalIndex.find(root, proposalId) != null) {
                return acknowledgeDuplicateReplay(proposalId);
            }
            // Federated clusters decide ownership from the committed directory; null means unfederated
            NamespaceAuthority.requireWritable(root, walletAddress, path);
            BlobStore blobStore = blobStoreSupplier.get();
            
            // Validate path format
            String[] pathParts = path.split("/");
            if (pathParts.length < 4) {
                log.error("❌ Invalid path format: {} (expected: /oak-chain/{shard}/content/...)", path);
                throw new MutationRejectedException("Invalid path format: " + path);
            }
            
            // Security check: signature must not be null
            if (signature == null) {
                throw new MutationRejectedException(
                    "SECURITY VIOLATION: Signature is null in replicated write. " +
                    "This indicates Aeron message corruption or validation bypass. " +
                    "Path: " + path + ", Wallet: " + walletAddress
                );
            }
            if (auditMetadata != null && auditMetadata.getEnvelope() != null) {
                signatureCheck.requireEnvelope(auditMetadata.getEnvelope(), root, proposalId, path, blobId, signature);
            } else {
                signatureCheck.require(message != null ? message : "", signature, walletAddress);
            }
            
            // Build node structure
            NodeBuilder rootBuilder = root.builder();
            NodeBuilder current = rootBuilder;
            
            // Navigate to parent path, tracking wallet node
            NodeBuilder walletNode = null;
            String walletNodeName = null;
            
            for (int i = 1; i < pathParts.length - 1; i++) {
                if (!pathParts[i].isEmpty()) {
                    current = current.child(pathParts[i]);
                    if (current.getProperty("jcr:primaryType") == null) {
                        current.setProperty("jcr:primaryType", WalletPathUtil.CONTAINER_TYPE, Type.NAME);
                    }
                    
                    // Detect wallet node (matches pattern: 0x[a-f0-9]{40})
                    if (MutationApplySupport.WALLET_NODE_NAME.matcher(pathParts[i]).matches()) {
                        walletNode = current;
                        walletNodeName = pathParts[i];
                    }
                }
            }
            
            // Create content node
            String contentId = pathParts[pathParts.length - 1];
            boolean contentNodeExists = current.hasChildNode(contentId);
            NodeBuilder contentNode = current.child(contentId);

            if (isDuplicateProposalReplay(contentNode, contentNodeExists, proposalId)) {
                return acknowledgeDuplicateReplay(proposalId);
            }

            // Enrich wallet node with metadata
            if (walletNode != null && walletNodeName != null) {
                enrichWalletNode(walletNode, walletNodeName, !contentNodeExists, appliedAt);
            }
            
            // Set properties
            String storedType = contentType != null && !contentType.isEmpty() ? contentType : "page";
            String storedMessage = message != null ? message : "";
            RecordContract.stamp(contentNode, storedType, storedMessage, signature, walletAddress,
                MutationApplySupport.extractOrganizationFromPath(path), proposalId, appliedAt);
            RecordContract.project(root, storedType, storedMessage, contentNode);
            
            // Handle binary content (ADR 059: validator-hosted storage)
            if (blobId != null && !blobId.isEmpty()) {
                handleBinaryContent(contentNode, blobStore, blobId, mimeType, appliedAt);
                // Registers the binary for binary GC, which never releases an entry referenced at or after its mark.
                ReplicatedBinaryIndex.record(rootBuilder, blobId);
                ReplicatedBinaryIndex.stamp(rootBuilder, blobId,
                    auditMetadata != null ? auditMetadata.getAppliedLogPosition() : null, appliedAt);
            }
            
            AppliedProposalIndex.record(rootBuilder, proposalId, MutationAuditMetadata.Operation.WRITE, path, appliedAt);

            // Commit (deterministic on all nodes)
            MutationApplySupport.mergeReplicated(
                nodeStore, rootBuilder, "aeron-replication",
                auditMetadata != null ? auditMetadata.getAppliedLogPosition() : null, "Failed to commit write");
            flushService.onChangeApplied(MutationApplySupport.durabilityRunnable(durabilityCallback, fileStore, proposalId));
            
            // Get new HEAD
            String newHead = fileStore.getHead().getRecordId().toString10();
            log.debug("✅ Write applied, HEAD: {}...", MutationApplySupport.truncate(newHead, 20));
            
            // Update HEAD cache
            if (headUpdateCallback != null) {
                headUpdateCallback.updateHead(newHead);
            }
            
            // Emit SSE event
            if (sseEventCallback != null) {
                String extractedOrg = MutationApplySupport.extractOrganizationFromPath(path);
                if (blobId != null && !blobId.isEmpty()) {
                    sseEventCallback.emitBinaryUpload(path, walletAddress, extractedOrg, message, blobId, mimeType);
                } else {
                    sseEventCallback.emitContentWrite(path, walletAddress, extractedOrg, message, signature, contentType);
                }
            }
            
            log.debug("✅ Deterministic write applied successfully");
            return newHead;
            
        } catch (AgentTerminationException e) {
            throw e;
        } catch (Exception e) {
            if (durabilityCallback != null && proposalId != null && !proposalId.isEmpty()) {
                durabilityCallback.onFailure(proposalId, e.getMessage());
            }
            throw MutationApplySupport.applyFailure(log, "write", e);
        }
    }

    private boolean isDuplicateProposalReplay(NodeBuilder contentNode,
                                              boolean contentNodeExists,
                                              @Nullable String proposalId) {
        if (!contentNodeExists || proposalId == null || proposalId.isEmpty()) {
            return false;
        }
        PropertyState existingProposalId = contentNode.getProperty(RecordContract.PROPOSAL_ID);
        return existingProposalId != null && proposalId.equals(existingProposalId.getValue(Type.STRING));
    }

    /**
     * The proposal has already taken effect (it is in the {@link AppliedProposalIndex}, or an older entry left its
     * node at the same path), so nothing is mutated. Its durability is still reported after the next flush: the
     * engine skips a report the log already holds, and once the durability tally no longer tracks the proposal a
     * re-sent duplicate is the only way it is decided again.
     */
    @NotNull
    private String acknowledgeDuplicateReplay(@Nullable String proposalId) {
        flushService.onChangeApplied(MutationApplySupport.durabilityRunnable(durabilityCallback, fileStore, proposalId));
        String currentHead = fileStore.getHead().getRecordId().toString10();
        if (headUpdateCallback != null) {
            headUpdateCallback.updateHead(currentHead);
        }
        log.info("♻️ Duplicate write proposal acknowledged without mutating Oak: proposalId={}", proposalId);
        return currentHead;
    }
    
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Helper Methods
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    
    /**
     * Puts the binary in the record's {@code file} child.
     *
     * <p>A missing BlobStore is node-local wiring, not a property of the replicated entry: writing anything else
     * would make this member's state differ from the others, so the apply fails and the member stops.
     */
    private void handleBinaryContent(NodeBuilder contentNode, BlobStore blobStore, String blobId, String mimeType,
                                     long appliedAt) {
        if (blobStore == null) {
            throw new IllegalStateException("BlobStore unavailable on this member: cannot apply replicated binary "
                + "write for blobId " + blobId + " (node-local failure; stopping instead of diverging)");
        }
        RecordContract.file(contentNode, new BlobStoreBlob(blobStore, blobId), mimeType, appliedAt);
        log.info("✅ Binary stored: blobId={}", blobId);
    }

    /** Dates the wallet root on its first write and counts its records and writes. */
    private void enrichWalletNode(NodeBuilder walletNode, String walletNodeName, boolean newContentNode, long appliedAt) {
        String applied = RecordContract.date(appliedAt);
        if (!walletNode.hasProperty("jcr:created")) {
            log.info("🆕 Creating new wallet node: {}", walletNodeName);
            walletNode.setProperty("jcr:created", applied, Type.DATE);
        }
        PropertyState contentCount = walletNode.getProperty(RecordContract.CONTENT_COUNT);
        PropertyState totalWrites = walletNode.getProperty(RecordContract.TOTAL_WRITES);
        walletNode.setProperty(RecordContract.CONTENT_COUNT,
            (contentCount != null ? contentCount.getValue(Type.LONG) : 0L) + (newContentNode ? 1L : 0L));
        walletNode.setProperty(RecordContract.TOTAL_WRITES, (totalWrites != null ? totalWrites.getValue(Type.LONG) : 0L) + 1L);
        walletNode.setProperty("jcr:lastModified", applied, Type.DATE);
    }
    
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Callback Interfaces
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    
    /**
     * Callback for HEAD updates.
     */
    @FunctionalInterface
    public interface HeadUpdateCallback {
        void updateHead(String newHead);
    }
    
    /**
     * Callback for SSE events.
     */
    public interface SSEEventCallback {
        void emitContentWrite(String path, String wallet, String org, String message, String signature, String contentType);
        void emitBinaryUpload(String path, String wallet, String org, String message, String blobId, String mimeType);
    }
    
    /**
     * Callback for durability confirmation (ADR 026).
     */
    public interface DurabilityCallback {
        void onDurable(String proposalId, String durableHead);
        void onFailure(String proposalId, String error);
    }
}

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
package org.apache.jackrabbit.oak.segment.consensus.aeron;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.AgentTerminationException;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.service.AppliedLogPosition;
import org.apache.jackrabbit.oak.segment.consensus.service.MutationAuditMetadata;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Service responsible for dispatching incoming Aeron messages to appropriate handlers.
 * 
 * <p>Extracted from AeronConsensusEngine to reduce complexity and improve testability.
 * This service handles message parsing, validation, and routing based on SBE template IDs.
 * 
 * <p><strong>Responsibilities:</strong>
 * <ul>
 *   <li>Parse SBE-encoded messages from DirectBuffer</li>
 *   <li>Validate message structure and required fields</li>
 *   <li>Route messages to appropriate callbacks</li>
 *   <li>Handle HEAD broadcasts, writes, deletes, and batches</li>
 * </ul>
 */
public class MessageDispatcher {
    
    private static final Logger log = LoggerFactory.getLogger(MessageDispatcher.class);

    static final class ReplicatedApplyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ReplicatedApplyException(String message, Throwable cause) {
            super(message, cause);
        }
    }
    
    /**
     * Callback interface for write operations.
     */
    public interface WriteCallback {
        default void applyWrite(String walletAddress, String path, String contentType,
                                String message, String signature,
                                String blobId, String mimeType,
                                MutationAuditMetadata auditMetadata) {
            throw new UnsupportedOperationException("Write callback must implement applyWrite");
        }

        default void applyDelete(String walletAddress, String path, String signature,
                                 MutationAuditMetadata auditMetadata) {
            throw new UnsupportedOperationException("Write callback must implement applyDelete");
        }
    }
    
    /**
     * Applies the replicated federation commands; a rejection throws {@link MutationRejectedException}.
     */
    public interface FederationCallback {
        void applyCharter(Map<String, Object> command, AppliedLogPosition position);

        void applyDirectory(Map<String, Object> command, AppliedLogPosition position);
    }

    /**
     * Applies a replicated BINARY_RELEASE; a rejection throws {@link MutationRejectedException}.
     */
    public interface BinaryReleaseCallback {
        void applyBinaryRelease(Map<String, Object> command, AppliedLogPosition position);
    }

    /**
     * Callback interface for per-member durability reports (ADR 026).
     */
    public interface DurabilityCallback {
        /**
         * @param clusterTime timestamp of the log entry
         */
        void onSegmentPersisted(String proposalId, int memberId, String durableHead, boolean success, String error,
                                long clusterTime);
    }

    
    private WriteCallback writeCallback;
    private DurabilityCallback durabilityCallback;
    private FederationCallback federationCallback;
    private BinaryReleaseCallback binaryReleaseCallback;
    private LongSupplier termProvider;
    private String paymentMode;
    private boolean chainBacked;
    private BooleanSupplier envelopeRequired = () -> false;
    private AppliedLogPosition replayFloor = AppliedLogPosition.NONE;
    private static final AtomicBoolean RETIRED_GC_ENTRY_LOGGED = new AtomicBoolean();
    private static final long STALE_TERM_LOG_INTERVAL_MS = 5000;
    private final AtomicLong lastStaleTermLogMs = new AtomicLong(0);
    private final AtomicInteger staleTermSuppressed = new AtomicInteger(0);
    
    /**
     * Create a message dispatcher without a write callback.
     */
    public MessageDispatcher() {
        this(null);
    }
    
    /**
     * Create a new message dispatcher with callbacks (for programmatic use).
     * 
     * @param writeCallback callback for write/delete operations
     */
    public MessageDispatcher(WriteCallback writeCallback) {
        this.writeCallback = writeCallback;
        this.durabilityCallback = null;
    }
    
    /**
     * The payment mode of this member. A write, delete, charter, directory update or binary release stamped with
     * another mode stops this member instead of being applied: content admitted under one payment mode must not
     * become the state of a member in another. So does a charter for another mode. Null turns the check off.
     * <p>
     * Entries without a stamp were written before stamping: a mock member still applies them. A chain-backed member
     * stops on them, and on a write or delete whose admission stamp is missing or unknown: every member writes both
     * stamps, so such an entry came from a build from before stamping, and its legacy signature binds neither the
     * chain nor the path.
     */
    public void setPaymentMode(String paymentMode) {
        this.paymentMode = paymentMode;
        this.chainBacked = paymentMode != null && BlockchainConfig.Mode.fromString(paymentMode).isChainBacked();
    }

    /**
     * Whether this member requires the signed admission envelope. While it does, a write or delete stamped
     * {@code "admission":"legacy"} stops this member instead of being applied, so a leader configured more loosely
     * cannot weaken admission. Entries without the stamp (written before stamping) are applied, except that a
     * chain-backed member stops on them ({@link #setPaymentMode}).
     */
    public void setEnvelopeRequired(BooleanSupplier envelopeRequired) {
        this.envelopeRequired = envelopeRequired != null ? envelopeRequired : () -> false;
    }

    public void setDurabilityCallback(DurabilityCallback durabilityCallback) {
        this.durabilityCallback = durabilityCallback;
        log.info("✅ MessageDispatcher durability callback set");
    }

    public void setFederationCallback(FederationCallback federationCallback) {
        this.federationCallback = federationCallback;
    }

    public void setBinaryReleaseCallback(BinaryReleaseCallback binaryReleaseCallback) {
        this.binaryReleaseCallback = binaryReleaseCallback;
    }

    public void setTermProvider(LongSupplier termProvider) {
        this.termProvider = termProvider;
        log.info("✅ MessageDispatcher term provider set");
    }
    
    /**
     * Dispatch an incoming Aeron message to the appropriate handler.
     * 
     * <p>Uses {@link SimpleMessageHeader} to decode the SBE header format:
     * <ul>
     *   <li>Bytes 0-1: blockLength (payload size)</li>
     *   <li>Bytes 2-3: templateId (message type)</li>
     *   <li>Bytes 4-5: schemaId</li>
     *   <li>Bytes 6-7: version</li>
     * </ul>
     * 
     * @param timestamp message timestamp
     * @param buffer message buffer
     * @param offset buffer offset
     * @param length message length
     * @return true if message was successfully processed
     */
    public boolean dispatch(long timestamp, DirectBuffer buffer, int offset, int length) {
        return dispatch(timestamp, -1L, buffer, offset, length);
    }

    /**
     * Sets the applied watermark read from the Oak store at startup. Oak mutations of log entries at or below
     * it are already in the store, so replay skips them: WRITE_PROPOSAL, DELETE_PROPOSAL, WRITE_BATCH items and
     * GENESIS_PROPOSAL, CHARTER, DIRECTORY_UPDATE and BINARY_RELEASE, which record the watermark in their own merge.
     * Entries that rebuild in-memory or derived state are always processed: SEGMENT_PERSISTED. Retired entries
     * (QUEUE_SEGMENT, ACK_SEGMENT_PERSISTED and the paid-GC market's GC_PROPOSAL, GC_VOTE and GC_EXECUTE) are
     * accepted and ignored at any position, so they have no floor to respect.
     */
    public void setReplayFloor(AppliedLogPosition floor) {
        this.replayFloor = floor != null ? floor : AppliedLogPosition.NONE;
        log.info("Replay floor set from Oak store: {}", replayFloor);
    }

    public AppliedLogPosition getReplayFloor() {
        return replayFloor;
    }

    /**
     * The watermark to record with the Oak mutation of item {@code itemIndex} of the entry ending at
     * {@code logPosition}, or null when the position is unknown (direct calls outside the cluster log).
     */
    AppliedLogPosition entryPosition(long logPosition, int itemIndex) {
        if (logPosition < 0) {
            return null;
        }
        return new AppliedLogPosition(logPosition, itemIndex, termProvider != null ? termProvider.getAsLong() : -1L);
    }

    boolean isAlreadyApplied(AppliedLogPosition entry) {
        if (entry == null || !replayFloor.covers(entry.position(), entry.item())) {
            return false;
        }
        log.debug("Skipping replayed entry already in the Oak store: {} (floor {})", entry, replayFloor);
        return true;
    }

    /**
     * @param logPosition Aeron log position at the end of the entry ({@code Header.position()}), identical on
     *                    every member; -1 when unknown, which disables the watermark
     */
    public boolean dispatch(long timestamp, long logPosition, DirectBuffer buffer, int offset, int length) {
        // Validate minimum message length for SBE header
        if (length < SimpleMessageHeader.ENCODED_LENGTH) {
            log.warn("⚠️  Message too short: {} bytes (minimum {} for SBE header)", 
                length, SimpleMessageHeader.ENCODED_LENGTH);
            return false;
        }
        
        // Decode SBE header using SimpleMessageHeader
        SimpleMessageHeader.HeaderInfo header = SimpleMessageHeader.decode(buffer, offset);
        
        log.debug("📬 Received message: templateId={}, blockLength={}, length={}", 
            header.templateId, header.blockLength, length);
        
        // Validate payload length matches header
        int payloadLength = length - SimpleMessageHeader.ENCODED_LENGTH;
        if (payloadLength < header.blockLength) {
            log.warn("⚠️  Message payload shorter than header blockLength: {} < {}", 
                payloadLength, header.blockLength);
            return false;
        }
        
        // Decode the whole frame: blockLength is 16 bits and wraps for JSON payloads over 64 KiB
        int payloadOffset = offset + SimpleMessageHeader.ENCODED_LENGTH;
        
        switch (header.templateId) {
            case SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL:
                return handleWriteProposal(timestamp, logPosition, buffer, payloadOffset, payloadLength);
                
            case SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL:
                return handleDeleteProposal(timestamp, logPosition, buffer, payloadOffset, payloadLength);
                
            case SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH:
                return handleWriteBatch(timestamp, logPosition, buffer, payloadOffset, payloadLength);
                
            case SimpleMessageHeader.TEMPLATE_ID_GC_PROPOSAL:
            case SimpleMessageHeader.TEMPLATE_ID_GC_VOTE:
            case SimpleMessageHeader.TEMPLATE_ID_GC_EXECUTE:
                ignoreRetiredGcEntry(header.templateId);
                return true;
                
            case SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED:
                return handleControl(durabilityCallback, "Durability", "segment persisted", buffer, payloadOffset,
                    payloadLength, json -> applySegmentPersisted(json, timestamp));
                
            case SimpleMessageHeader.TEMPLATE_ID_QUEUE_SEGMENT:
            case SimpleMessageHeader.TEMPLATE_ID_ACK_SEGMENT_PERSISTED:
                // No longer sent: durability is decided from SEGMENT_PERSISTED; older logs may still hold them
                log.debug("Ignoring legacy durability entry templateId={}", header.templateId);
                return true;

            case SimpleMessageHeader.TEMPLATE_ID_CHARTER:
                return handleFederation(logPosition, buffer, payloadOffset, payloadLength, "charter",
                    (callback, json, entry) -> {
                        requireCharterInPaymentMode(json);
                        callback.applyCharter(json, entry);
                    });

            case SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE:
                return handleFederation(logPosition, buffer, payloadOffset, payloadLength, "directory update",
                    (callback, json, entry) -> callback.applyDirectory(json, entry));

            case SimpleMessageHeader.TEMPLATE_ID_BINARY_RELEASE:
                return handleStoreCommand(binaryReleaseCallback, logPosition, buffer, payloadOffset, payloadLength,
                    "binary release", (json, entry) -> binaryReleaseCallback.applyBinaryRelease(json, entry));

            default:
                log.warn("Unknown template ID: {}", header.templateId);
                return false;
        }
    }
    
    /**
     * Handle WRITE_PROPOSAL message (template ID 100).
     * 
     * @param buffer message buffer
     * @param payloadOffset offset to JSON payload (after SBE header)
     * @param payloadLength length of JSON payload
     */
    private boolean handleWriteProposal(long timestamp, long logPosition, DirectBuffer buffer,
                                        int payloadOffset, int payloadLength) {
        AppliedLogPosition entry = entryPosition(logPosition, 0);
        if (isAlreadyApplied(entry)) {
            return true;
        }
        Map<String, Object> json = readPayloadOrNull(buffer, payloadOffset, payloadLength, "write proposal");
        if (json == null) {
            return false;
        }
        log.debug("✈️  Processing write proposal: {} bytes", payloadLength);
        return applyWriteItem(json, timestamp, entry, "write proposal");
    }
    
    /**
     * Handle DELETE_PROPOSAL message (template ID 101).
     * 
     * @param buffer message buffer
     * @param payloadOffset offset to JSON payload (after SBE header)
     * @param payloadLength length of JSON payload
     */
    private boolean handleDeleteProposal(long timestamp, long logPosition, DirectBuffer buffer,
                                         int payloadOffset, int payloadLength) {
        AppliedLogPosition entry = entryPosition(logPosition, 0);
        if (isAlreadyApplied(entry)) {
            return true;
        }
        Map<String, Object> json = readPayloadOrNull(buffer, payloadOffset, payloadLength, "delete proposal");
        if (json == null) {
            return false;
        }
        log.debug("🗑️  Processing delete proposal: {} bytes", payloadLength);
        return applyDeleteItem(json, timestamp, entry, "delete proposal");
    }
    
    /**
     * Handle WRITE_BATCH message (template ID 106).
     * 
     * @param buffer message buffer
     * @param payloadOffset offset to JSON payload (after SBE header)
     * @param payloadLength length of JSON payload
     * @return number of proposals successfully processed
     */
    private boolean handleWriteBatch(long timestamp, long logPosition, DirectBuffer buffer,
                                     int payloadOffset, int payloadLength) {
        if (logPosition >= 0 && logPosition < replayFloor.position()) {
            return true;
        }
        Map<String, Object> json = readPayloadOrNull(buffer, payloadOffset, payloadLength, "write batch");
        if (json == null) {
            return false;
        }
        log.debug("📦 Processing write batch: {} bytes", payloadLength);
        
        // Parse batch JSON: {"batch":[{...},{...}]}
        Object batch = json.get("batch");
        if (!(batch instanceof List)) {
            log.error("❌ Invalid batch format: missing batch array");
            return false;
        }
        List<?> proposals = (List<?>) batch;
        
        log.debug("   Batch contains {} proposals", proposals.size());
        
        // Each item stands alone: an invalid item is skipped on every member; a node-local failure propagates
        // and stops this member before any later item is applied.
        int successCount = 0;
        for (int itemIndex = 0; itemIndex < proposals.size(); itemIndex++) {
            Object entry = proposals.get(itemIndex);
            AppliedLogPosition itemPosition = entryPosition(logPosition, itemIndex);
            if (isAlreadyApplied(itemPosition)) {
                continue;
            }
            if (!(entry instanceof Map)) {
                log.warn("Invalid proposal in batch: not a JSON object");
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> proposalJson = (Map<String, Object>) entry;
            // Items carry "operation"; items without it decode as writes
            boolean applied = "DELETE".equals(stringField(proposalJson, "operation"))
                ? applyDeleteItem(proposalJson, timestamp, itemPosition, "batch item " + itemIndex)
                : applyWriteItem(proposalJson, timestamp, itemPosition, "batch item " + itemIndex);
            if (applied) {
                successCount++;
            }
        }
        
        log.debug("✅ Batch processed: {}/{} proposals successful", successCount, proposals.size());
        return successCount > 0;
    }

    private boolean applyWriteItem(Map<String, Object> json, long timestamp, AppliedLogPosition entry, String what) {
        String walletAddress = stringField(json, "walletAddress");
        String path = stringField(json, "path");
        String contentType = stringField(json, "contentType");
        String message = stringField(json, "message");
        String signature = stringField(json, "signature");
        String blobId = stringField(json, "blobId");
        String mimeType = stringField(json, "mimeType");
        MutationAuditMetadata auditMetadata = extractAuditMetadata(
            json,
            MutationAuditMetadata.Operation.WRITE,
            stringField(json, "proposalId")
        ).withAppliedAt(timestamp).withAppliedLogPosition(entry);

        if (walletAddress == null || path == null) {
            log.warn("Invalid {}: missing required fields (wallet={}, path={})", what,
                walletAddress != null, path != null);
            return false;
        }
        requireSamePaymentMode(stringField(json, "paymentMode"), what);
        requireStampsOnChain(json, true, what);
        requireAdmission(stringField(json, "admission"), what);
        if (isStaleTerm(longField(json, "term"))) {
            return false;
        }
        try {
            auditMetadata = auditMetadata.withEnvelope(readEnvelope(json, OakEnvelope.Kind.WRITE, walletAddress,
                path, contentType, message, blobId, mimeType));
        } catch (IllegalArgumentException e) {
            log.warn("❌ Rejected {} with an invalid envelope: {}", what, e.getMessage());
            return false;
        }
        log.debug("✅ Applying write: wallet={}, path={}", walletAddress, path);
        try {
            requireWriteCallback().applyWrite(walletAddress, path, contentType, message, signature,
                blobId, mimeType, auditMetadata);
        } catch (RuntimeException e) {
            return rejectIfInvalid(e, what);
        }
        return true;
    }

    private boolean applyDeleteItem(Map<String, Object> json, long timestamp, AppliedLogPosition entry, String what) {
        String walletAddress = stringField(json, "walletAddress");
        String path = stringField(json, "path");
        String signature = stringField(json, "signature");
        MutationAuditMetadata auditMetadata = extractAuditMetadata(
            json,
            MutationAuditMetadata.Operation.DELETE,
            stringField(json, "proposalId")
        ).withAppliedAt(timestamp).withAppliedLogPosition(entry);

        if (walletAddress == null || path == null) {
            log.warn("Invalid {}: missing required fields", what);
            return false;
        }
        requireSamePaymentMode(stringField(json, "paymentMode"), what);
        requireStampsOnChain(json, true, what);
        requireAdmission(stringField(json, "admission"), what);
        if (isStaleTerm(longField(json, "term"))) {
            return false;
        }
        try {
            auditMetadata = auditMetadata.withEnvelope(readEnvelope(json, OakEnvelope.Kind.DELETE, walletAddress,
                path, null, null, null, null));
        } catch (IllegalArgumentException e) {
            log.warn("❌ Rejected {} with an invalid envelope: {}", what, e.getMessage());
            return false;
        }
        log.info("🗑️  Applying delete: wallet={}, path={}", walletAddress, path);
        try {
            requireWriteCallback().applyDelete(walletAddress, path, signature, auditMetadata);
        } catch (RuntimeException e) {
            return rejectIfInvalid(e, what);
        }
        return true;
    }

    private interface FederationApply {
        void apply(FederationCallback callback, Map<String, Object> json, AppliedLogPosition entry);
    }

    /** Charter and directory entries change the Oak store, so they follow the write rules: watermark and rejection. */
    private boolean handleFederation(long logPosition, DirectBuffer buffer, int payloadOffset, int payloadLength,
                                     String what, FederationApply apply) {
        return handleStoreCommand(federationCallback, logPosition, buffer, payloadOffset, payloadLength, what,
            (json, entry) -> apply.apply(federationCallback, json, entry));
    }

    /**
     * A command that changes the Oak store and records the watermark in its own merge: skipped below the replay
     * floor, rejected identically on every member, and a node-local failure (including a missing callback) stops
     * the member.
     */
    private boolean handleStoreCommand(Object callback, long logPosition, DirectBuffer buffer, int payloadOffset,
                                       int payloadLength, String what,
                                       BiConsumer<Map<String, Object>, AppliedLogPosition> apply) {
        AppliedLogPosition entry = entryPosition(logPosition, 0);
        if (isAlreadyApplied(entry)) {
            return true;
        }
        if (callback == null) {
            throw new ReplicatedApplyException("Callback unavailable - cannot apply " + what, null);
        }
        Map<String, Object> json = readPayloadOrNull(buffer, payloadOffset, payloadLength, what);
        if (json == null) {
            return false;
        }
        requireSamePaymentMode(stringField(json, "paymentMode"), what);
        requireStampsOnChain(json, false, what);
        try {
            apply.accept(json, entry);
        } catch (RuntimeException e) {
            return rejectIfInvalid(e, what);
        }
        return true;
    }

    /** A missing callback is node-local wiring, not a property of the entry: fail rather than skip it. */
    private WriteCallback requireWriteCallback() {
        if (writeCallback == null) {
            throw new ReplicatedApplyException("Write callback unavailable - cannot apply replicated mutation", null);
        }
        return writeCallback;
    }

    /**
     * A deterministic rejection ({@link MutationRejectedException}) skips the entry on every member. Any other
     * failure may be node-local: it propagates as {@link ReplicatedApplyException} and the engine stops this member.
     */
    private static boolean rejectIfInvalid(RuntimeException e, String what) {
        if (e instanceof AgentTerminationException || e instanceof ReplicatedApplyException) {
            throw e;
        }
        if (!MutationRejectedException.isCauseOf(e)) {
            throw new ReplicatedApplyException("Failed to apply committed " + what, e);
        }
        log.warn("❌ Rejected invalid {}: {}", what, e.getMessage());
        return false;
    }

    /** Parsing is a pure function of the replicated bytes, so a parse failure is the same on every member. */
    private static Map<String, Object> readPayloadOrNull(DirectBuffer buffer, int payloadOffset, int payloadLength,
                                                       String what) {
        try {
            return readPayload(buffer, payloadOffset, payloadLength);
        } catch (RuntimeException e) {
            log.warn("❌ Rejected unparseable {}: {}", what, e.getMessage());
            return null;
        }
    }
    
    private void requireSamePaymentMode(String admittedIn, String what) {
        if (paymentMode == null || admittedIn == null || paymentMode.equals(admittedIn)) {
            return;
        }
        String reason = "This member runs in payment mode '" + paymentMode + "' but the " + what
            + " was admitted in mode '" + admittedIn + "'. A member never applies a command admitted under another "
            + "payment mode, so it stops; run every member of the cluster in the same mode.";
        log.error("❌ {}", reason);
        throw new ReplicatedApplyException(reason, null);
    }

    /**
     * On a chain-backed member, an entry without the stamps every member writes (the payment mode and, for a write or
     * delete, its admission) stops this member like a stamp of another mode. Every member stamps what it appends, so
     * such an entry was written by a build from before payment stamps; skipping it would let this member diverge from
     * members that applied it. The result depends on the entry and this member's payment mode, which is the same on
     * every running member (a member in another mode stops on the first stamped entry), and on nothing node-local.
     * Entries below the replay floor never reach this check. A {@code legacy} admission stamp is left to
     * {@link #requireAdmission}.
     */
    private void requireStampsOnChain(Map<String, Object> json, boolean mutation, String what) {
        if (!chainBacked) {
            return;
        }
        String admission = stringField(json, "admission");
        String missing = stringField(json, "paymentMode") == null ? "payment mode stamp"
            : mutation && !OakEnvelope.ADMISSION_ENVELOPE.equals(admission)
                && !OakEnvelope.ADMISSION_LEGACY.equals(admission) ? "admission stamp" : null;
        if (missing == null) {
            return;
        }
        String reason = "This member runs in payment mode '" + paymentMode + "' but the " + what + " has no "
            + missing + ": it was appended by a build from before payment stamps. A chain-backed member never applies "
            + "an unstamped command, so it stops; recreate the store and Aeron log of every member if they were "
            + "written before payment stamps, and run the same build on every member.";
        log.error("❌ {}", reason);
        throw new ReplicatedApplyException(reason, null);
    }

    /** A charter for another payment mode never becomes this member's charter, stamped or not: it stops. */
    private void requireCharterInPaymentMode(Map<String, Object> command) {
        Object charter = command.get("charter");
        String charterMode = charter instanceof Map ? stringField((Map<?, ?>) charter, "mode") : null;
        if (paymentMode == null || charterMode == null || paymentMode.equals(charterMode)) {
            return;
        }
        String reason = "This member runs in payment mode '" + paymentMode + "' but the replicated charter is for "
            + "mode '" + charterMode + "'. A member never commits a charter of another payment mode, so it stops; "
            + "run every member of the cluster in the charter's mode.";
        log.error("❌ {}", reason);
        throw new ReplicatedApplyException(reason, null);
    }

    private void requireAdmission(String admittedAs, String what) {
        if (!OakEnvelope.ADMISSION_LEGACY.equals(admittedAs) || !envelopeRequired.getAsBoolean()) {
            return;
        }
        String reason = "This member requires the signed admission envelope but the " + what + " was admitted "
            + "without one. A member never applies a command admitted under weaker admission, so it stops; set "
            + "admission.envelope alike on every member of the cluster.";
        log.error("❌ {}", reason);
        throw new ReplicatedApplyException(reason, null);
    }

    /**
     * The envelope of an entry, rebuilt from its replicated fields: the message hash from the replicated message,
     * the mime type only alongside a binary, and a delete's contentPath from its path. Null for a legacy entry.
     *
     * @throws IllegalArgumentException if the envelope or its admission stamp is malformed
     */
    static OakEnvelope readEnvelope(Map<String, Object> json, OakEnvelope.Kind kind, String wallet, String path,
                                    String contentType, String message, String blobId, String mimeType) {
        Object value = json.get("envelope");
        boolean stampedEnvelope = OakEnvelope.ADMISSION_ENVELOPE.equals(stringField(json, "admission"));
        if (value == null) {
            if (stampedEnvelope) {
                throw new IllegalArgumentException("admitted with an envelope but carries none");
            }
            return null;
        }
        if (!(value instanceof Map) || (stringField(json, "admission") != null && !stampedEnvelope)) {
            throw new IllegalArgumentException("malformed envelope or admission stamp");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> envelope = (Map<String, Object>) value;
        if (!Long.valueOf(OakEnvelope.VERSION).equals(longField(envelope, "v"))) {
            throw new IllegalArgumentException("unsupported envelope version " + envelope.get("v"));
        }
        String namespace = stringField(envelope, "namespace");
        long deadline = requiredLong(envelope, "deadline");
        String salt = stringField(envelope, "salt");
        if (kind == OakEnvelope.Kind.DELETE) {
            return OakEnvelope.delete(wallet, namespace, path, deadline, salt);
        }
        boolean hasBinary = blobId != null && !blobId.isEmpty();
        return OakEnvelope.write(wallet, namespace, stringField(envelope, "organization"), contentType,
            OakEnvelope.messageHash(message), stringField(envelope, "binarySha256"),
            requiredLong(envelope, "binarySize"), hasBinary && mimeType != null ? mimeType : "",
            requiredLong(envelope, "createdAt"), deadline, salt);
    }

    private static long requiredLong(Map<String, Object> json, String field) {
        Long value = longField(json, field);
        if (value == null) {
            throw new IllegalArgumentException("envelope has no " + field);
        }
        return value;
    }

    private boolean isStaleTerm(Long proposalTerm) {
        if (termProvider == null) {
            return false;
        }
        long currentTerm = termProvider.getAsLong();
        if (proposalTerm == null) {
            log.warn("⚠️  Proposal missing term; accepting for compatibility (currentTerm={})", currentTerm);
            return false;
        }
        if (proposalTerm < currentTerm) {
            logStaleTermRejected(proposalTerm, currentTerm);
            return true;
        }
        return false;
    }

    private void logStaleTermRejected(Long proposalTerm, long currentTerm) {
        long now = System.currentTimeMillis();
        long last = lastStaleTermLogMs.get();
        if ((now - last) >= STALE_TERM_LOG_INTERVAL_MS && lastStaleTermLogMs.compareAndSet(last, now)) {
            int suppressed = staleTermSuppressed.getAndSet(0);
            if (suppressed > 0) {
                log.warn("❌ Rejecting proposal from stale term: proposalTerm={}, currentTerm={} (RATE LIMITED - suppressed {} in last {}ms)",
                    proposalTerm, currentTerm, suppressed, STALE_TERM_LOG_INTERVAL_MS);
            } else {
                log.warn("❌ Rejecting proposal from stale term: proposalTerm={}, currentTerm={} (RATE LIMITED)",
                    proposalTerm, currentTerm);
            }
        } else {
            staleTermSuppressed.incrementAndGet();
        }
    }
    
    private static Map<String, Object> readPayload(DirectBuffer buffer, int payloadOffset, int payloadLength) {
        byte[] jsonBytes = new byte[payloadLength];
        buffer.getBytes(payloadOffset, jsonBytes);
        return JsonParser.parseObject(new String(jsonBytes, StandardCharsets.UTF_8));
    }

    private static String stringField(Map<?, ?> json, String field) {
        Object value = json.get(field);
        return value instanceof String ? (String) value : null;
    }

    private static Long longField(Map<String, Object> json, String field) {
        Object value = json.get(field);
        return value instanceof Long ? (Long) value : null;
    }

    private static Boolean booleanField(Map<String, Object> json, String field) {
        Object value = json.get(field);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    private MutationAuditMetadata extractAuditMetadata(Map<String, Object> json,
                                                      MutationAuditMetadata.Operation defaultOperation,
                                                      String fallbackProposalId) {
        String operationValue = stringField(json, "operation");
        MutationAuditMetadata.Operation operation = defaultOperation;
        if (operationValue != null) {
            try {
                operation = MutationAuditMetadata.Operation.valueOf(operationValue);
            } catch (IllegalArgumentException e) {
                log.debug("Ignoring unknown operation '{}' in replicated payload", operationValue);
            }
        }
        String proposalId = stringField(json, "proposalId");
        return new MutationAuditMetadata(
            operation,
            stringField(json, "transactionId"),
            stringField(json, "correlationId"),
            proposalId != null ? proposalId : fallbackProposalId,
            stringField(json, "ethereumTxHash"),
            longField(json, "confirmedBlockNumber"),
            longField(json, "ethereumObservedEpoch"),
            longField(json, "ethereumFinalizedEpoch")
        );
    }
    
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // CONTROL MESSAGE HANDLERS
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * GC is not paid and not replicated: space is left to Oak's own revision GC on each member. Older logs may still
     * hold the retired GC entries, which are accepted so replay continues and change no state.
     */
    private static void ignoreRetiredGcEntry(int templateId) {
        if (RETIRED_GC_ENTRY_LOGGED.compareAndSet(false, true)) {
            log.info("Ignoring retired GC log entries (templateId {}; GC_PROPOSAL, GC_VOTE and GC_EXECUTE are no "
                + "longer applied)", templateId);
        } else {
            log.debug("Ignoring retired GC log entry templateId={}", templateId);
        }
    }

    /**
     * Shared guard for the durability commands: without a callback the entry is rejected; a
     * parse or callback failure is logged and rejected, except agent termination, which stops the member.
     */
    private boolean handleControl(Object callback, String callbackName, String what, DirectBuffer buffer,
                                  int payloadOffset, int payloadLength, Predicate<Map<String, Object>> apply) {
        if (callback == null) {
            log.warn("⚠️  {} callback not set - cannot process {}", callbackName, what);
            return false;
        }
        try {
            return apply.test(readPayload(buffer, payloadOffset, payloadLength));
        } catch (AgentTerminationException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to handle {}", what, e);
            return false;
        }
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // DURABILITY MESSAGE HANDLERS (ADR 026)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private boolean applySegmentPersisted(Map<String, Object> json, long timestamp) {
        String proposalId = stringField(json, "proposalId");
        Long memberIdLong = longField(json, "memberId");
        String durableHead = stringField(json, "durableHead");
        Boolean success = booleanField(json, "success");
        String error = stringField(json, "error");

        if (proposalId == null || memberIdLong == null || success == null) {
            log.warn("Invalid segment persisted: missing required fields");
            return false;
        }

        durabilityCallback.onSegmentPersisted(
            proposalId,
            memberIdLong.intValue(),
            durableHead,
            success,
            error,
            timestamp
        );
        return true;
    }
}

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

import org.apache.jackrabbit.oak.segment.consensus.queue.QueuedProposal;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.service.MutationAuditMetadata;

import java.util.List;

import static org.apache.jackrabbit.oak.segment.consensus.aeron.AeronIngressPayloadSupport.appendOptional;
import static org.apache.jackrabbit.oak.segment.consensus.aeron.AeronIngressPayloadSupport.escapeJson;

final class AeronIngressWritePayloadBuilder {

    // The payment mode this member admits writes in, stamped on every write and delete so that a member in another
    // mode stops instead of applying them (MessageDispatcher), together with how the entry was admitted
    // ("envelope-v1" or "legacy"), on which a member requiring envelopes stops. Null stamps neither.
    private final String paymentMode;

    AeronIngressWritePayloadBuilder() {
        this(null);
    }

    AeronIngressWritePayloadBuilder(String paymentMode) {
        this.paymentMode = paymentMode;
    }

    AeronEncodedMessage buildWriteProposal(String walletAddress,
                                           String path,
                                           String contentType,
                                           String message,
                                           String signature,
                                           Integer term,
                                           MutationAuditMetadata auditMetadata) {
        return buildWriteProposalWithBinary(walletAddress, path, contentType, message, signature, term,
            null, null, auditMetadata);
    }

    AeronEncodedMessage buildWriteProposalWithBinary(String walletAddress,
                                                     String path,
                                                     String contentType,
                                                     String message,
                                                     String signature,
                                                     Integer term,
                                                     String blobId,
                                                     String mimeType,
                                                     MutationAuditMetadata auditMetadata) {
        StringBuilder json = new StringBuilder();
        json.append("{");
        appendProposalId(json, auditMetadata != null ? auditMetadata.getProposalId() : null);
        appendWriteFields(json, walletAddress, path, contentType, message, signature);
        if (term != null) {
            json.append(",\"term\":").append(term.intValue());
        }
        appendBinary(json, blobId, mimeType);
        appendAuditMetadata(
            json,
            auditMetadata != null ? auditMetadata.withOperation(MutationAuditMetadata.Operation.WRITE) : null
        );
        appendAdmission(json, auditMetadata != null ? auditMetadata.getEnvelope() : null);
        json.append("}");
        return AeronIngressPayloadSupport.encode(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, json.toString());
    }

    AeronEncodedMessage buildDeleteProposal(String walletAddress,
                                            String path,
                                            String signature,
                                            Integer term,
                                            MutationAuditMetadata auditMetadata) {
        StringBuilder json = new StringBuilder();
        json.append("{");
        appendProposalId(json, auditMetadata != null ? auditMetadata.getProposalId() : null);
        json.append("\"walletAddress\":\"").append(escapeJson(walletAddress)).append("\",");
        json.append("\"path\":\"").append(escapeJson(path)).append("\",");
        json.append("\"signature\":\"").append(escapeJson(signature != null ? signature : "")).append("\"");
        if (term != null) {
            json.append(",\"term\":").append(term.intValue());
        }
        appendAuditMetadata(
            json,
            auditMetadata != null ? auditMetadata.withOperation(MutationAuditMetadata.Operation.DELETE) : null
        );
        appendAdmission(json, auditMetadata != null ? auditMetadata.getEnvelope() : null);
        json.append("}");
        return AeronIngressPayloadSupport.encode(SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL, json.toString());
    }

    AeronEncodedMessage buildWriteBatch(List<QueuedProposal> proposals, Integer term) {
        StringBuilder json = new StringBuilder();
        json.append("{\"batch\":[");

        boolean first = true;
        for (QueuedProposal proposal : proposals) {
            if (!first) {
                json.append(",");
            }
            first = false;

            json.append("{");
            appendProposalId(json, proposal.getProposalId());
            if (term != null) {
                json.append("\"term\":").append(term.intValue()).append(",");
            }
            appendWriteFields(json, proposal.getWalletAddress(), proposal.getPath(), proposal.getContentType(),
                proposal.getMessage(), proposal.getSignature());
            appendBinary(json, proposal.getBlobId(), proposal.getMimeType());

            appendAuditMetadata(json, proposal.toAuditMetadata());
            appendAdmission(json, proposal.getEnvelope());

            json.append("}");
        }

        json.append("]}");
        return AeronIngressPayloadSupport.encode(SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, json.toString());
    }

    private static void appendWriteFields(StringBuilder json, String walletAddress, String path, String contentType,
                                          String message, String signature) {
        json.append("\"walletAddress\":\"").append(escapeJson(walletAddress)).append("\",");
        json.append("\"path\":\"").append(escapeJson(path)).append("\",");
        json.append("\"contentType\":\"").append(escapeJson(contentType != null ? contentType : "page")).append("\",");
        json.append("\"message\":\"").append(escapeJson(message != null ? message : "")).append("\",");
        json.append("\"signature\":\"").append(escapeJson(signature != null ? signature : "")).append("\"");
    }

    private static void appendBinary(StringBuilder json, String blobId, String mimeType) {
        if (blobId != null && !blobId.isEmpty()) {
            json.append(",\"blobId\":\"").append(escapeJson(blobId)).append("\"");
            json.append(",\"mimeType\":\"").append(escapeJson(
                mimeType != null ? mimeType : "application/octet-stream")).append("\"");
        }
    }

    private void appendAuditMetadata(StringBuilder json, MutationAuditMetadata auditMetadata) {
        if (auditMetadata == null) {
            return;
        }
        json.append(",\"operation\":\"").append(auditMetadata.getOperation().name()).append("\"");
        appendOptional(json, "transactionId", auditMetadata.getTransactionId());
        appendOptional(json, "correlationId", auditMetadata.getCorrelationId());
        appendOptional(json, "ethereumTxHash", auditMetadata.getEthereumTxHash());
        appendLongField(json, "confirmedBlockNumber", auditMetadata.getConfirmedBlockNumber());
        appendLongField(json, "ethereumObservedEpoch", auditMetadata.getEthereumObservedEpoch());
        appendLongField(json, "ethereumFinalizedEpoch", auditMetadata.getEthereumFinalizedEpoch());
    }

    private static void appendProposalId(StringBuilder json, String proposalId) {
        if (proposalId != null && !proposalId.isEmpty()) {
            json.append("\"proposalId\":\"").append(escapeJson(proposalId)).append("\",");
        }
    }

    /**
     * The envelope's own fields; the wallet, contentType, mimeType, message and (a delete's contentPath) path are the
     * entry's top-level fields.
     */
    private void appendAdmission(StringBuilder json, OakEnvelope envelope) {
        if (envelope != null) {
            json.append(",\"envelope\":{\"v\":").append(OakEnvelope.VERSION);
            appendOptional(json, "namespace", envelope.namespace());
            if (envelope.kind() == OakEnvelope.Kind.WRITE) {
                appendOptional(json, "organization", envelope.organization());
                json.append(",\"createdAt\":").append(envelope.createdAt());
            }
            json.append(",\"deadline\":").append(envelope.deadline());
            appendOptional(json, "salt", envelope.salt());
            if (envelope.kind() == OakEnvelope.Kind.WRITE) {
                appendOptional(json, "binarySha256", envelope.binarySha256());
                json.append(",\"binarySize\":").append(envelope.binarySize());
            }
            json.append("}");
        }
        if (paymentMode != null) {
            appendOptional(json, "paymentMode", paymentMode);
            appendOptional(json, "admission",
                envelope != null ? OakEnvelope.ADMISSION_ENVELOPE : OakEnvelope.ADMISSION_LEGACY);
        }
    }

    private void appendLongField(StringBuilder json, String field, Long value) {
        if (value != null) {
            json.append(",\"").append(field).append("\":").append(value.longValue());
        }
    }
}

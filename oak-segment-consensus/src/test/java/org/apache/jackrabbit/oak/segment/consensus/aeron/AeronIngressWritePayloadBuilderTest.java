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

import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalState;
import org.apache.jackrabbit.oak.segment.consensus.queue.QueuedProposal;
import org.apache.jackrabbit.oak.segment.consensus.service.MutationAuditMetadata;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AeronIngressWritePayloadBuilderTest {

    private final AeronIngressWritePayloadBuilder builder = new AeronIngressWritePayloadBuilder();

    @Test
    public void writeProposalEscapesOptionalFieldsAndEncodesSbeHeader() {
        AeronEncodedMessage encoded = builder.buildWriteProposal(
            "0xabc\\\"def",
            "/content/demo",
            null,
            "line1\nline2",
            "sig\tvalue",
            Integer.valueOf(7),
            MutationAuditMetadata.write(null, null, "proposal-1", null, null, null, null)
        );

        assertEquals(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, encoded.templateId);
        assertTrue(encoded.json.contains("\"term\":7"));
        assertTrue(encoded.json.contains("\"contentType\":\"page\""));
        assertTrue(encoded.json.contains("0xabc\\\\\\\"def"));
        assertTrue(encoded.json.contains("line1\\nline2"));
        assertFalse(encoded.json.contains("\"ipfsCid\""));
        assertTrue(encoded.json.contains("\"operation\":\"WRITE\""));
        assertTrue(encoded.json.contains("\"proposalId\":\"proposal-1\""));
        assertPayloadMatches(encoded);
    }

    @Test
    public void writeProposalEncodesExplicitAuditMetadataFields() {
        AeronEncodedMessage encoded = builder.buildWriteProposal(
            "0xabc",
            "/content/demo",
            "page",
            "body",
            "sig",
            Integer.valueOf(5),
            MutationAuditMetadata.write(
                "tx-1",
                "corr-1",
                "proposal-1",
                "0xeth",
                Long.valueOf(42),
                Long.valueOf(84),
                Long.valueOf(82)
            )
        );

        assertTrue(encoded.json.contains("\"transactionId\":\"tx-1\""));
        assertTrue(encoded.json.contains("\"correlationId\":\"corr-1\""));
        assertTrue(encoded.json.contains("\"ethereumTxHash\":\"0xeth\""));
        assertTrue(encoded.json.contains("\"confirmedBlockNumber\":42"));
        assertTrue(encoded.json.contains("\"ethereumObservedEpoch\":84"));
        assertTrue(encoded.json.contains("\"ethereumFinalizedEpoch\":82"));
        assertPayloadMatches(encoded);
    }

    @Test
    public void writeProposalWithBinaryDefaultsMimeTypeAndIncludesBlobMetadata() {
        AeronEncodedMessage encoded = builder.buildWriteProposalWithBinary(
            "0xabc",
            "/content/binary",
            "asset",
            "hello",
            "sig",
            null,
            "blob-123",
            null,
            MutationAuditMetadata.write(null, null, null, null, null, null, null)
        );

        assertTrue(encoded.json.contains("\"blobId\":\"blob-123\""));
        assertTrue(encoded.json.contains("\"mimeType\":\"application/octet-stream\""));
        assertFalse(encoded.json.contains("\"term\":"));
        assertPayloadMatches(encoded);
    }

    @Test
    public void deleteProposalOmitsAbsentOptionalFields() {
        AeronEncodedMessage encoded = builder.buildDeleteProposal(
            "0xdef",
            "/content/delete",
            null,
            null,
            MutationAuditMetadata.delete(null, null, null, null, null, null, null)
        );

        assertEquals(SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL, encoded.templateId);
        assertTrue(encoded.json.contains("\"operation\":\"DELETE\""));
        assertTrue(encoded.json.contains("\"signature\":\"\""));
        assertFalse(encoded.json.contains("\"term\":"));
        assertFalse(encoded.json.contains("\"proposalId\":"));
        assertPayloadMatches(encoded);
    }

    @Test
    public void writeBatchIncludesBlobFieldsAndNoBinaryReferences() {
        QueuedProposal first = proposal("proposal-1");
        first.setWalletAddress("0xaaa");
        first.setPath("/content/a");
        first.setContentType(null);
        first.setMessage("hello");
        first.setSignature("sig-a");

        QueuedProposal second = new QueuedProposal("proposal-2", "0xtx", 1L, 2L, ProposalState.PENDING) {
            @Override
            public MutationAuditMetadata toAuditMetadata() {
                return new MutationAuditMetadata(MutationAuditMetadata.Operation.WRITE, "tx-2", "corr-2",
                    getProposalId(), getEthereumTxHash(), getConfirmedBlock(), 21L, 22L);
            }
        };
        second.setWalletAddress("0xbbb");
        second.setPath("/content/b");
        second.setContentType("asset");
        second.setMessage("payload");
        second.setSignature("sig-b");
        second.setBlobId("blob-2");
        second.setMimeType("image/png");
        second.setConfirmedBlock(Long.valueOf(64));
        second.setEpoch(999L);

        AeronEncodedMessage encoded =
            builder.buildWriteBatch(List.of(first, second), Integer.valueOf(11));

        assertEquals(SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, encoded.templateId);
        assertTrue(encoded.json.contains("\"proposalId\":\"proposal-1\""));
        assertFalse(encoded.json.contains("\"intentToken\""));
        assertTrue(encoded.json.contains("\"contentType\":\"page\""));
        assertTrue(encoded.json.contains("\"proposalId\":\"proposal-2\""));
        assertTrue(encoded.json.contains("\"transactionId\":\"tx-2\""));
        assertTrue(encoded.json.contains("\"correlationId\":\"corr-2\""));
        assertTrue(encoded.json.contains("\"blobId\":\"blob-2\""));
        assertTrue(encoded.json.contains("\"mimeType\":\"image/png\""));
        assertFalse(encoded.json.contains("\"ipfsCid\""));
        assertTrue(encoded.json.contains("\"confirmedBlockNumber\":64"));
        assertTrue(encoded.json.contains("\"ethereumObservedEpoch\":21"));
        assertTrue(encoded.json.contains("\"ethereumFinalizedEpoch\":22"));
        assertFalse(encoded.json.contains("\"ethereumObservedEpoch\":999"));
        assertTrue(encoded.json.contains("\"term\":11"));
        assertPayloadMatches(encoded);
    }

    @Test
    public void everyWriteAndDeleteCarriesTheLeadersPaymentMode() {
        AeronIngressWritePayloadBuilder mock = new AeronIngressWritePayloadBuilder("mock");
        QueuedProposal item = proposal("proposal-1");
        item.setWalletAddress("0xaaa");
        item.setPath("/content/a");

        for (AeronEncodedMessage encoded : List.of(
                mock.buildWriteProposal("0xabc", "/content/w", "page", "m", "s", null, null),
                mock.buildDeleteProposal("0xabc", "/content/d", "s", null, null),
                mock.buildWriteBatch(List.of(item, item), null))) {
            assertTrue(encoded.json, encoded.json.contains("\"paymentMode\":\"mock\""));
            assertPayloadMatches(encoded);
        }
        assertEquals(2, mock.buildWriteBatch(List.of(item, item), null).json.split("\"paymentMode\"", -1).length - 1);
        assertFalse(builder.buildWriteProposal("0xabc", "/content/w", "page", "m", "s", null, null).json
            .contains("paymentMode"));
    }

    @Test
    public void escapeJsonNormalizesNullAndControlCharacters() {
        assertEquals("", AeronIngressPayloadSupport.escapeJson(null));
        assertEquals("\\\"quote\\\"\\\\slash\\n", AeronIngressPayloadSupport.escapeJson("\"quote\"\\slash\n"));
    }

    private static QueuedProposal proposal(String proposalId) {
        return new QueuedProposal(proposalId, "0xtx", 1L, 2L, ProposalState.PENDING);
    }

    private static void assertPayloadMatches(AeronEncodedMessage encoded) {
        SimpleMessageHeader.HeaderInfo header = SimpleMessageHeader.decode(encoded.buffer, 0);
        byte[] payload = new byte[encoded.totalLength - SimpleMessageHeader.ENCODED_LENGTH];
        encoded.buffer.getBytes(SimpleMessageHeader.ENCODED_LENGTH, payload);
        assertEquals(encoded.templateId, header.templateId);
        assertEquals(payload.length, header.blockLength);
        assertEquals(encoded.json, new String(payload, StandardCharsets.UTF_8));
    }
}

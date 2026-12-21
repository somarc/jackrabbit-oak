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
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalState;
import org.apache.jackrabbit.oak.segment.consensus.queue.QueuedProposal;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.security.TestEnvelopes;
import org.apache.jackrabbit.oak.segment.consensus.service.AppliedLogPosition;
import org.apache.jackrabbit.oak.segment.consensus.service.MutationAuditMetadata;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MessageDispatcherTest {

    @Test
    public void applicationExceptionsPropagateForWritesDeletesAndBatches() {
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() { });
        String proposal = "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\"}";
        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, proposal));
        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL, proposal));
        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, "{\"batch\":[" + proposal + "]}"));
    }

    @Test
    public void aMemberInAnotherPaymentModeStopsInsteadOfApplying() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("sepolia");
        AeronIngressWritePayloadBuilder mockLeader = new AeronIngressWritePayloadBuilder("mock");

        for (AeronEncodedMessage command : mockAdmittedCommands(mockLeader)) {
            MessageDispatcher.ReplicatedApplyException error = assertThrows(MessageDispatcher.ReplicatedApplyException.class,
                () -> dispatch(dispatcher, command.templateId, command.json));
            assertTrue(error.getMessage(), error.getMessage().contains("runs in payment mode 'sepolia'"));
            assertTrue(error.getMessage(), error.getMessage().contains("admitted in mode 'mock'"));
        }
        assertTrue("nothing admitted in another mode is applied", applied.isEmpty());
    }

    @Test
    public void commandsAdmittedInTheSameModeOrUnstampedAreApplied() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("mock");

        for (AeronEncodedMessage command : mockAdmittedCommands(new AeronIngressWritePayloadBuilder("mock"))) {
            assertTrue(dispatch(dispatcher, command.templateId, command.json));
        }
        for (AeronEncodedMessage command : mockAdmittedCommands(new AeronIngressWritePayloadBuilder())) {
            assertTrue("entries from before stamping are applied", dispatch(dispatcher, command.templateId, command.json));
        }
        assertEquals(List.of("write", "delete", "write", "write", "delete", "write"), applied);
    }

    @Test
    public void withoutAPaymentModeTheStampIsNotChecked() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));

        for (AeronEncodedMessage command : mockAdmittedCommands(new AeronIngressWritePayloadBuilder("sepolia"))) {
            assertTrue(dispatch(dispatcher, command.templateId, command.json));
        }
        assertEquals(3, applied.size());
    }

    @Test
    public void storeCommandsFromAnotherPaymentModeStopTheMember() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = storeCommandDispatcher(applied);
        dispatcher.setPaymentMode("sepolia");

        for (AeronEncodedMessage command : storeCommands(new AeronIngressControlPayloadBuilder("mock"), "sepolia")) {
            MessageDispatcher.ReplicatedApplyException error = assertThrows(
                MessageDispatcher.ReplicatedApplyException.class,
                () -> dispatchAt(dispatcher, command.templateId, command.json, 64));
            assertTrue(error.getMessage(), error.getMessage().contains("runs in payment mode 'sepolia'"));
            assertTrue(error.getMessage(), error.getMessage().contains("admitted in mode 'mock'"));
        }
        assertTrue("no store command admitted in another mode is applied", applied.isEmpty());
    }

    @Test
    public void storeCommandsInTheSameModeOrUnstampedAreApplied() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = storeCommandDispatcher(applied);
        dispatcher.setPaymentMode("mock");

        for (AeronEncodedMessage command : storeCommands(new AeronIngressControlPayloadBuilder("mock"), "mock")) {
            assertTrue(dispatchAt(dispatcher, command.templateId, command.json, 64));
        }
        for (AeronEncodedMessage command : storeCommands(new AeronIngressControlPayloadBuilder(), "mock")) {
            assertTrue("entries from before stamping are applied",
                dispatchAt(dispatcher, command.templateId, command.json, 64));
        }
        assertEquals(List.of("charter", "directory", "release", "charter", "directory", "release"), applied);
    }

    @Test
    public void aCharterForAnotherPaymentModeStopsTheMemberEvenUnstamped() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = storeCommandDispatcher(applied);
        dispatcher.setPaymentMode("mock");
        String sepoliaCharter = "{\"charter\":{\"mode\":\"sepolia\",\"chainId\":11155111}}";

        MessageDispatcher.ReplicatedApplyException error = assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_CHARTER, sepoliaCharter, 64));
        assertTrue(error.getMessage(), error.getMessage().contains("charter is for mode 'sepolia'"));
        assertTrue(applied.isEmpty());

        dispatcher.setPaymentMode(null);
        assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_CHARTER, sepoliaCharter, 64));
        assertEquals(List.of("charter"), applied);
    }

    @Test
    public void aChainBackedMemberStopsOnCommandsNoMemberStamped() {
        for (String mode : List.of("local", "sepolia")) {
            List<String> applied = new ArrayList<>();
            MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
            dispatcher.setPaymentMode(mode);
            for (AeronEncodedMessage command : mockAdmittedCommands(new AeronIngressWritePayloadBuilder())) {
                assertStopsUnstamped(mode, "payment mode stamp",
                    () -> dispatch(dispatcher, command.templateId, command.json));
            }
            MessageDispatcher stores = storeCommandDispatcher(applied);
            stores.setPaymentMode(mode);
            for (AeronEncodedMessage command : storeCommands(new AeronIngressControlPayloadBuilder(), mode)) {
                assertStopsUnstamped(mode, "payment mode stamp",
                    () -> dispatchAt(stores, command.templateId, command.json, 64));
            }
            assertTrue(mode + ": nothing unstamped is applied", applied.isEmpty());
        }
    }

    @Test
    public void aChainBackedMemberStopsOnAWriteOrDeleteWithoutAnAdmissionStamp() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("sepolia");
        dispatcher.setEnvelopeRequired(() -> true);
        String fields = "\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test/a\",\"message\":\"m\","
            + "\"signature\":\"0xsig\",\"paymentMode\":\"sepolia\"";

        for (String admission : List.of("", ",\"admission\":\"envelope-v2\"")) {
            String command = "{" + fields + admission + "}";
            assertStopsUnstamped("sepolia", "admission stamp",
                () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, command));
            assertStopsUnstamped("sepolia", "admission stamp",
                () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL, command));
        }
        assertTrue("a legacy signature never applies on a chain-backed member", applied.isEmpty());
    }

    @Test
    public void aChainBackedMemberAppliesStoreCommandsItsMembersStamped() {
        for (String mode : List.of("local", "sepolia")) {
            List<String> applied = new ArrayList<>();
            MessageDispatcher dispatcher = storeCommandDispatcher(applied);
            dispatcher.setPaymentMode(mode);

            for (AeronEncodedMessage command : storeCommands(new AeronIngressControlPayloadBuilder(mode), mode)) {
                assertTrue(mode + ": " + command.json, dispatchAt(dispatcher, command.templateId, command.json, 64));
            }
            assertEquals(List.of("charter", "directory", "release"), applied);
        }
    }

    @Test
    public void aChainBackedMemberAppliesAMixedBatchItsMembersStampedAndStopsAtAnUnstampedItem() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("local");
        dispatcher.setEnvelopeRequired(() -> true);
        AeronIngressWritePayloadBuilder leader = new AeronIngressWritePayloadBuilder("local");
        QueuedProposal write = batchItem("p1", "/oak-chain/test/a", QueuedProposal.ProposalType.WRITE,
            TestEnvelopes.textWrite("m"));
        QueuedProposal delete = batchItem("p2", "/oak-chain/test/b", QueuedProposal.ProposalType.DELETE,
            TestEnvelopes.delete("/oak-chain/test/b"));

        AeronEncodedMessage batch = leader.buildWriteBatch(List.of(write, delete), null);
        assertTrue(batch.json, dispatchAt(dispatcher, batch.templateId, batch.json, 64));
        assertEquals(List.of("write", "delete"), applied);

        AeronEncodedMessage unstamped = new AeronIngressWritePayloadBuilder().buildWriteBatch(List.of(write), null);
        String mixed = batch.json.substring(0, batch.json.length() - 2) + ","
            + unstamped.json.substring("{\"batch\":[".length());
        assertStopsUnstamped("local", "payment mode stamp",
            () -> dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, mixed, 128));
        assertEquals("the stamped items before it applied", List.of("write", "delete", "write", "delete"), applied);
    }

    @Test
    public void aChainBackedMemberSkipsUnstampedEntriesItAlreadyApplied() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("sepolia");
        dispatcher.setReplayFloor(new AppliedLogPosition(128, 0, 1));
        for (AeronEncodedMessage command : mockAdmittedCommands(new AeronIngressWritePayloadBuilder())) {
            assertTrue(command.json, dispatchAt(dispatcher, command.templateId, command.json, 64));
        }
        MessageDispatcher stores = storeCommandDispatcher(applied);
        stores.setPaymentMode("sepolia");
        stores.setReplayFloor(new AppliedLogPosition(128, 0, 1));
        for (AeronEncodedMessage command : storeCommands(new AeronIngressControlPayloadBuilder(), "sepolia")) {
            assertTrue(command.json, dispatchAt(stores, command.templateId, command.json, 64));
        }
        assertTrue("entries below the replay floor are neither applied nor checked", applied.isEmpty());
    }

    private static void assertStopsUnstamped(String mode, String missing, ThrowingRunnable dispatch) {
        MessageDispatcher.ReplicatedApplyException error =
            assertThrows(MessageDispatcher.ReplicatedApplyException.class, dispatch);
        assertTrue(error.getMessage(), error.getMessage().contains("runs in payment mode '" + mode + "'"));
        assertTrue(error.getMessage(), error.getMessage().contains("has no " + missing));
        assertTrue(error.getMessage(), error.getMessage().contains("before payment stamps"));
    }

    private static QueuedProposal batchItem(String id, String path, QueuedProposal.ProposalType type,
                                            OakEnvelope envelope) {
        QueuedProposal item = new QueuedProposal(id, "0xtx", 1L, 2L, ProposalState.PENDING);
        item.setWalletAddress(TestEnvelopes.WALLET);
        item.setPath(path);
        item.setType(type);
        if (type == QueuedProposal.ProposalType.WRITE) {
            item.setContentType("page");
            item.setMessage("m");
        }
        item.setSignature("0xsig");
        item.setEnvelope(envelope);
        return item;
    }

    @Test
    public void aChainBackedMemberStopsOnALegacyAdmissionStamp() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("sepolia");
        dispatcher.setEnvelopeRequired(() -> true);

        for (AeronEncodedMessage command : mockAdmittedCommands(new AeronIngressWritePayloadBuilder("sepolia"))) {
            MessageDispatcher.ReplicatedApplyException error = assertThrows(MessageDispatcher.ReplicatedApplyException.class,
                () -> dispatch(dispatcher, command.templateId, command.json));
            assertTrue(error.getMessage(), error.getMessage().contains("requires the signed admission envelope"));
        }
        assertTrue(applied.isEmpty());
    }

    @Test
    public void aChainBackedMemberAppliesAnEnvelopeWriteItsMembersStamped() {
        List<String> applied = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(recording(applied));
        dispatcher.setPaymentMode("sepolia");
        dispatcher.setEnvelopeRequired(() -> true);
        AeronEncodedMessage write = new AeronIngressWritePayloadBuilder("sepolia").buildWriteProposal(
            TestEnvelopes.WALLET, "/oak-chain/test/a", "page", "m", "0xsig", 3,
            MutationAuditMetadata.write(null, null, "p1", null, null, null, null)
                .withEnvelope(TestEnvelopes.textWrite("m")));

        assertTrue(write.json, dispatch(dispatcher, write.templateId, write.json));
        assertEquals(List.of("write"), applied);
    }

    private static List<AeronEncodedMessage> storeCommands(AeronIngressControlPayloadBuilder leader, String charterMode) {
        return List.of(
            leader.buildFederation(SimpleMessageHeader.TEMPLATE_ID_CHARTER,
                "{\"charter\":{\"mode\":\"" + charterMode + "\"}}"),
            leader.buildFederation(SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE, "{\"directory\":{}}"),
            leader.buildBinaryRelease(32L, 1L, List.of("blob")));
    }

    private static MessageDispatcher storeCommandDispatcher(List<String> applied) {
        MessageDispatcher dispatcher = new MessageDispatcher();
        dispatcher.setFederationCallback(new MessageDispatcher.FederationCallback() {
            @Override
            public void applyCharter(java.util.Map<String, Object> command, AppliedLogPosition position) {
                applied.add("charter");
            }

            @Override
            public void applyDirectory(java.util.Map<String, Object> command, AppliedLogPosition position) {
                applied.add("directory");
            }
        });
        dispatcher.setBinaryReleaseCallback((command, position) -> applied.add("release"));
        return dispatcher;
    }

    private static List<AeronEncodedMessage> mockAdmittedCommands(AeronIngressWritePayloadBuilder leader) {
        QueuedProposal item = new QueuedProposal("p3", "0xtx", 1L, 2L, ProposalState.PENDING);
        item.setWalletAddress("0xabc");
        item.setPath("/oak-chain/test/c");
        return List.of(
            leader.buildWriteProposal("0xabc", "/oak-chain/test/a", "page", "m", "0xsig", null,
                MutationAuditMetadata.write(null, null, "p1", null, null, null, null)),
            leader.buildDeleteProposal("0xabc", "/oak-chain/test/b", "0xsig", null,
                MutationAuditMetadata.delete(null, null, "p2", null, null, null, null)),
            leader.buildWriteBatch(List.of(item), null));
    }

    private static MessageDispatcher.WriteCallback recording(List<String> applied) {
        return new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String wallet, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
                applied.add("write");
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
                applied.add("delete");
            }
        };
    }

    @Test
    public void testDispatchRejectsShortMessage() {
        MessageDispatcher dispatcher = new MessageDispatcher();
        DirectBuffer buffer = bufferFor(buildMessageBytes(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, ""));

        boolean result = dispatcher.dispatch(System.currentTimeMillis(), buffer, 0, 4);

        assertFalse(result);
    }

    @Test
    public void testWriteProposalDispatchCallsCallback() {
        List<String> calls = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String wallet, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
                calls.add(wallet + "|" + path + "|" + audit.getProposalId());
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });
        dispatcher.setTermProvider(() -> 7L);

        String payload = "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\",\"proposalId\":\"p1\",\"term\":7}";
        DirectBuffer buffer = bufferFor(buildMessageBytes(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, payload));

        boolean result = dispatcher.dispatch(System.currentTimeMillis(), buffer, 0,
            SimpleMessageHeader.ENCODED_LENGTH + payload.getBytes(StandardCharsets.UTF_8).length);

        assertTrue(result);
        assertEquals(1, calls.size());
        assertEquals("0xabc|/oak-chain/test|p1", calls.get(0));
    }

    @Test
    public void testWriteProposalDispatchMapsExplicitAuditMetadata() {
        AtomicReference<MutationAuditMetadata> captured = new AtomicReference<>();
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String walletAddress, String path, String contentType, String message,
                                   String signature, String blobId, String mimeType,
                                   MutationAuditMetadata auditMetadata) {
                captured.set(auditMetadata);
            }
        });
        dispatcher.setTermProvider(() -> 7L);

        String payload = "{"
            + "\"walletAddress\":\"0xabc\","
            + "\"path\":\"/oak-chain/test\","
            + "\"proposalId\":\"p1\","
            + "\"transactionId\":\"tx-1\","
            + "\"correlationId\":\"corr-1\","
            + "\"ethereumTxHash\":\"0xeth\","
            + "\"confirmedBlockNumber\":42,"
            + "\"ethereumObservedEpoch\":84,"
            + "\"ethereumFinalizedEpoch\":82,"
            + "\"operation\":\"WRITE\","
            + "\"term\":7"
            + "}";

        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, payload));
        assertEquals("tx-1", captured.get().getTransactionId());
        assertEquals("corr-1", captured.get().getCorrelationId());
        assertEquals("p1", captured.get().getProposalId());
        assertEquals("0xeth", captured.get().getEthereumTxHash());
        assertEquals(Long.valueOf(42L), captured.get().getConfirmedBlockNumber());
        assertEquals(Long.valueOf(84L), captured.get().getEthereumObservedEpoch());
        assertEquals(Long.valueOf(82L), captured.get().getEthereumFinalizedEpoch());
        assertEquals(MutationAuditMetadata.Operation.WRITE, captured.get().getOperation());
    }

    @Test
    public void testWriteProposalStaleTermRejected() {
        AtomicReference<String> called = new AtomicReference<>(null);
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String wallet, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
                called.set(wallet);
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });
        dispatcher.setTermProvider(() -> 10L);

        String payload = "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\",\"proposalId\":\"p1\",\"term\":7}";
        DirectBuffer buffer = bufferFor(buildMessageBytes(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, payload));

        boolean result = dispatcher.dispatch(System.currentTimeMillis(), buffer, 0,
            SimpleMessageHeader.ENCODED_LENGTH + payload.getBytes(StandardCharsets.UTF_8).length);

        assertFalse(result);
        assertNull(called.get());
    }

    @Test
    public void testWriteProposalMissingTermAcceptedForCompatibility() {
        AtomicReference<String> called = new AtomicReference<>(null);
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String wallet, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
                called.set(wallet + "|" + path);
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });
        dispatcher.setTermProvider(() -> 10L);

        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL,
            "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\"}"));
        assertEquals("0xabc|/oak-chain/test", called.get());
    }

    @Test
    public void testWriteProposalWithoutCallbackFails() {
        MessageDispatcher dispatcher = new MessageDispatcher();
        dispatcher.setTermProvider(() -> 1L);

        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL,
                "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\",\"term\":1}"));
    }

    @Test
    public void testWriteBatchDispatchProcessesAll() {
        List<String> calls = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String wallet, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
                calls.add(path);
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });

        String payload = "{\"batch\":[{\"walletAddress\":\"0x1\",\"path\":\"/a\"},{\"walletAddress\":\"0x2\",\"path\":\"/b\"}]}";
        DirectBuffer buffer = bufferFor(buildMessageBytes(SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, payload));

        boolean result = dispatcher.dispatch(System.currentTimeMillis(), buffer, 0,
            SimpleMessageHeader.ENCODED_LENGTH + payload.getBytes(StandardCharsets.UTF_8).length);

        assertTrue(result);
        assertEquals(2, calls.size());
    }

    @Test
    public void testWriteBatchSkipsInvalidAndStaleEntries() {
        List<String> calls = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String wallet, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
                calls.add(wallet + "|" + path);
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });
        dispatcher.setTermProvider(() -> 9L);

        String payload = "{\"batch\":[" +
            "{\"walletAddress\":\"0x1\",\"path\":\"/ok\",\"term\":9}," +
            "{\"walletAddress\":\"0x2\",\"path\":\"/stale\",\"term\":8}," +
            "{\"walletAddress\":\"0x3\",\"term\":9}" +
            "]}";

        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, payload));
        assertEquals(1, calls.size());
        assertEquals("0x1|/ok", calls.get(0));
    }

    @Test
    public void testWriteBatchRejectsInvalidFormatAndFailsWithoutCallback() {
        MessageDispatcher dispatcher = new MessageDispatcher();

        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH,
                "{\"batch\":[{\"walletAddress\":\"0x1\",\"path\":\"/ok\"}]}"));
        MessageDispatcher withCallback = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String walletAddress, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });

        assertFalse(dispatch(withCallback, SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, "{\"oops\":true}"));
    }

    @Test
    public void testDeleteProposalDispatchCallsCallback() {
        AtomicReference<String> deleted = new AtomicReference<>(null);
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String walletAddress, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
                deleted.set(walletAddress + "|" + path + "|" + audit.getProposalId());
            }
        });
        dispatcher.setTermProvider(() -> 5L);

        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL,
            "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\",\"proposalId\":\"p1\",\"term\":5}"));
        assertEquals("0xabc|/oak-chain/test|p1", deleted.get());
    }

    @Test
    public void testDeleteProposalDispatchMapsExplicitAuditMetadata() {
        AtomicReference<MutationAuditMetadata> captured = new AtomicReference<>();
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyDelete(String walletAddress, String path, String signature,
                                    MutationAuditMetadata auditMetadata) {
                captured.set(auditMetadata);
            }
        });
        dispatcher.setTermProvider(() -> 5L);

        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL,
            "{"
                + "\"walletAddress\":\"0xabc\","
                + "\"path\":\"/oak-chain/test\","
                + "\"proposalId\":\"p1\","
                + "\"transactionId\":\"tx-2\","
                + "\"correlationId\":\"corr-2\","
                + "\"ethereumObservedEpoch\":12,"
                + "\"operation\":\"DELETE\","
                + "\"term\":5"
                + "}"));
        assertEquals(MutationAuditMetadata.Operation.DELETE, captured.get().getOperation());
        assertEquals("tx-2", captured.get().getTransactionId());
        assertEquals("corr-2", captured.get().getCorrelationId());
        assertEquals("p1", captured.get().getProposalId());
        assertEquals(Long.valueOf(12L), captured.get().getEthereumObservedEpoch());
    }

    @Test
    public void testDeleteProposalRejectsMissingFieldsAndFailsWithoutCallback() {
        MessageDispatcher dispatcher = new MessageDispatcher();
        dispatcher.setTermProvider(() -> 5L);

        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL,
                "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\",\"term\":5}"));

        MessageDispatcher withCallback = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String walletAddress, String path, String contentType, String message, String signature,
                                   String blobId, String mimeType, MutationAuditMetadata audit) {
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
            }
        });
        withCallback.setTermProvider(() -> 5L);

        assertFalse(dispatch(withCallback, SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL,
            "{\"walletAddress\":\"0xabc\",\"term\":5}"));
    }

    private static final String RETIRED_GC_PROPOSAL = "{\"proposalId\":\"3f1d2c9e-8a4b-4c1e-9f7a-2b6d5e8c1a0f\","
        + "\"proposerWallet\":\"0x742d35cc6634c0532925a3b844bc454e4438f44e\",\"targetRevision\":\"HEAD\","
        + "\"estimatedReclaimableSizeMB\":128,\"estimatedCostUSDC\":\"12.80\"}";
    private static final String RETIRED_GC_VOTE = "{\"proposalId\":\"3f1d2c9e-8a4b-4c1e-9f7a-2b6d5e8c1a0f\","
        + "\"validatorId\":1,\"approve\":true,\"reason\":\"\"}";
    private static final String RETIRED_GC_EXECUTE = "{\"proposalId\":\"3f1d2c9e-8a4b-4c1e-9f7a-2b6d5e8c1a0f\","
        + "\"executorId\":0}";

    @Test
    public void retiredGcEntriesAreAcceptedAndChangeNoState() {
        MessageDispatcher.WriteCallback writes = mock(MessageDispatcher.WriteCallback.class);
        MessageDispatcher.DurabilityCallback durability = mock(MessageDispatcher.DurabilityCallback.class);
        MessageDispatcher.FederationCallback federation = mock(MessageDispatcher.FederationCallback.class);
        MessageDispatcher dispatcher = new MessageDispatcher(writes);
        dispatcher.setDurabilityCallback(durability);
        dispatcher.setFederationCallback(federation);
        dispatcher.setTermProvider(() -> 4L);
        AppliedLogPosition floor = new AppliedLogPosition(960, 0, 4);
        dispatcher.setReplayFloor(floor);

        for (long position : new long[] {-1L, 640L, 960L, 4096L}) {
            assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_PROPOSAL, RETIRED_GC_PROPOSAL, position));
            assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_VOTE, RETIRED_GC_VOTE, position));
            assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_EXECUTE, RETIRED_GC_EXECUTE, position));
        }
        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_VOTE, "{\"proposalId\":\"gc-3\"}"));
        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_EXECUTE, "not json"));

        Mockito.verifyNoInteractions(writes, durability, federation);
        assertSame(floor, dispatcher.getReplayFloor());

        assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL,
            "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/after-gc\"}", 8192L));
        Mockito.verify(writes).applyWrite(eq("0xabc"), eq("/oak-chain/after-gc"), any(), any(), any(), any(),
            any(), any());
    }

    /** Log entries written before the intent token and IPFS CID were dropped still apply; both fields are ignored. */
    @Test
    public void writeEntriesCarryingLegacyBinaryReferencesStillApply() {
        MessageDispatcher.WriteCallback writes = mock(MessageDispatcher.WriteCallback.class);
        MessageDispatcher dispatcher = new MessageDispatcher(writes);
        String write = "{\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/legacy\",\"contentType\":\"page\","
            + "\"message\":\"m\",\"signature\":\"0xsig\",\"intentToken\":\"intent-legacy\",\"ipfsCid\":\"cid-1\"}";

        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, write));
        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH, "{\"batch\":[" + write + "]}"));

        Mockito.verify(writes, Mockito.times(2)).applyWrite(eq("0xabc"), eq("/oak-chain/legacy"), eq("page"), eq("m"),
            eq("0xsig"), Mockito.isNull(), Mockito.isNull(), any());
    }

    @Test
    public void retiredGcEntriesLogOnceAtInfoThenAtDebug() throws Exception {
        java.lang.reflect.Field logged = MessageDispatcher.class.getDeclaredField("RETIRED_GC_ENTRY_LOGGED");
        logged.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicBoolean) logged.get(null)).set(false);
        ch.qos.logback.classic.Logger logger =
            (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MessageDispatcher.class);
        ch.qos.logback.classic.Level level = logger.getLevel();
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        try {
            MessageDispatcher dispatcher = new MessageDispatcher();
            assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_PROPOSAL, RETIRED_GC_PROPOSAL));
            assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_GC_VOTE, RETIRED_GC_VOTE));
            assertTrue(new MessageDispatcher().dispatch(1L, bufferFor(buildMessageBytes(
                SimpleMessageHeader.TEMPLATE_ID_GC_EXECUTE, RETIRED_GC_EXECUTE)), 0,
                SimpleMessageHeader.ENCODED_LENGTH + RETIRED_GC_EXECUTE.length()));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }

        List<String> info = new ArrayList<>();
        List<String> debug = new ArrayList<>();
        for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
            if (event.getFormattedMessage().contains("retired GC")) {
                (event.getLevel() == ch.qos.logback.classic.Level.INFO ? info : debug).add(event.getFormattedMessage());
            }
        }
        assertEquals(1, info.size());
        assertTrue(info.get(0).contains("templateId 103"));
        assertEquals(2, debug.size());
    }

    @Test
    public void testDurabilitySegmentPersistedDispatchAndLegacyAckIgnored() {
        AtomicReference<String> persisted = new AtomicReference<>(null);
        MessageDispatcher dispatcher = new MessageDispatcher();
        dispatcher.setDurabilityCallback(new MessageDispatcher.DurabilityCallback() {
            @Override
            public void onSegmentPersisted(String proposalId, int memberId, String durableHead, boolean success, String error,
                                           long clusterTime) {
                persisted.set(proposalId + "|" + memberId + "|" + durableHead + "|" + success + "|" + error + "|" + clusterTime);
            }
        });

        String payload = "{\"proposalId\":\"p-2\",\"memberId\":4,\"durableHead\":\"dh1\",\"success\":false,\"error\":\"disk\"}";
        assertTrue(dispatcher.dispatch(42L, bufferFor(buildMessageBytes(SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED, payload)),
            0, SimpleMessageHeader.ENCODED_LENGTH + payload.getBytes(StandardCharsets.UTF_8).length));
        assertTrue(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_ACK_SEGMENT_PERSISTED,
            "{\"proposalId\":\"p-2\",\"success\":true,\"durableHead\":\"dh2\",\"totalMembers\":5,\"requiredAcks\":3}"));

        assertEquals("p-2|4|dh1|false|disk|42", persisted.get());
    }

    @Test
    public void testDurabilityHandlersRejectMissingCallbackAndRequiredFields() {
        MessageDispatcher dispatcher = new MessageDispatcher();

        assertFalse(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED,
            "{\"proposalId\":\"p-1\",\"memberId\":1,\"success\":true}"));

        dispatcher.setDurabilityCallback(new MessageDispatcher.DurabilityCallback() {
            @Override
            public void onSegmentPersisted(String proposalId, int memberId, String durableHead, boolean success, String error,
                                           long clusterTime) {
            }
        });

        assertFalse(dispatch(dispatcher, SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED,
            "{\"proposalId\":\"p-1\",\"memberId\":1}"));
    }

    @Test
    public void testDispatchRejectsPayloadShorterThanHeaderBlockLength() {
        MessageDispatcher dispatcher = new MessageDispatcher();
        byte[] bytes = buildMessageBytes(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL, "{}");
        DirectBuffer buffer = bufferFor(bytes);

        boolean result = dispatcher.dispatch(System.currentTimeMillis(), buffer, 0, SimpleMessageHeader.ENCODED_LENGTH + 1);

        assertFalse(result);
    }

    /** 111-113 were transaction start/commit/abort, never sent; such an entry is skipped the same way everywhere. */
    @Test
    public void retiredTransactionTemplatesAreSkippedWithoutCallbacks() {
        MessageDispatcher.WriteCallback writes = mock(MessageDispatcher.WriteCallback.class);
        MessageDispatcher.DurabilityCallback durability = mock(MessageDispatcher.DurabilityCallback.class);
        MessageDispatcher dispatcher = new MessageDispatcher(writes);
        dispatcher.setDurabilityCallback(durability);
        for (int templateId = 111; templateId <= 113; templateId++) {
            assertFalse(dispatch(dispatcher, templateId, "{\"transactionId\":\"t\"}"));
        }
        Mockito.verifyNoInteractions(writes, durability);
    }

    @Test
    public void testDispatchRejectsUnknownTemplate() {
        MessageDispatcher dispatcher = new MessageDispatcher();

        assertFalse(dispatch(dispatcher, 999, "{}"));
    }

    @Test
    public void testSetterMethodsAreCallable() {
        MessageDispatcher dispatcher = new MessageDispatcher();
        dispatcher.setDurabilityCallback(new MessageDispatcher.DurabilityCallback() {
            @Override
            public void onSegmentPersisted(String proposalId, int memberId, String durableHead, boolean success, String error,
                                           long clusterTime) {
            }
        });
        dispatcher.setTermProvider(() -> 3L);
    }

    @Test
    public void agentTerminationRaisedInsideApplyPropagatesOutOfDispatch() {
        AgentTerminationException termination = new AgentTerminationException("interrupted");
        MessageDispatcher dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String walletAddress, String path, String contentType, String message,
                                   String signature, String blobId, String mimeType,
                                   MutationAuditMetadata auditMetadata) {
                throw termination;
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature,
                                    MutationAuditMetadata auditMetadata) {
                throw termination;
            }
        });
        dispatcher.setDurabilityCallback(new MessageDispatcher.DurabilityCallback() {
            @Override
            public void onSegmentPersisted(String proposalId, int memberId, String durableHead, boolean success,
                                           String error, long clusterTime) {
                throw termination;
            }
        });
        String write = "\"walletAddress\":\"0xabc\",\"path\":\"/oak-chain/test\"";
        String[][] messages = {
            {String.valueOf(SimpleMessageHeader.TEMPLATE_ID_WRITE_PROPOSAL), "{" + write + "}"},
            {String.valueOf(SimpleMessageHeader.TEMPLATE_ID_DELETE_PROPOSAL), "{" + write + "}"},
            {String.valueOf(SimpleMessageHeader.TEMPLATE_ID_WRITE_BATCH), "{\"batch\":[{" + write + "}]}"},
            {String.valueOf(SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED),
                "{\"proposalId\":\"p\",\"memberId\":1,\"success\":true}"},
        };

        for (String[] message : messages) {
            try {
                dispatch(dispatcher, Integer.parseInt(message[0]), message[1]);
                fail("template " + message[0] + " swallowed the AgentTerminationException");
            } catch (AgentTerminationException e) {
                assertSame(termination, e);
            }
        }
    }

    @Test
    public void federationCommandsReachTheCallbackWithTheirLogPosition() {
        List<String> calls = new ArrayList<>();
        MessageDispatcher dispatcher = new MessageDispatcher();
        dispatcher.setTermProvider(() -> 4L);
        dispatcher.setFederationCallback(new MessageDispatcher.FederationCallback() {
            @Override
            public void applyCharter(java.util.Map<String, Object> command, AppliedLogPosition position) {
                calls.add("charter " + command.keySet() + " " + position);
            }

            @Override
            public void applyDirectory(java.util.Map<String, Object> command, AppliedLogPosition position) {
                calls.add("directory " + command.keySet() + " " + position);
            }
        });

        assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_CHARTER, "{\"charter\":{}}", 640));
        assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE, "{\"directory\":{}}", 960));
        assertEquals(List.of("charter [charter] position=640 item=0 term=4",
            "directory [directory] position=960 item=0 term=4"), calls);

        dispatcher.setReplayFloor(new AppliedLogPosition(960, 0, 4));
        assertTrue(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE, "{\"directory\":{}}", 960));
        assertEquals(2, calls.size());
    }

    @Test
    public void federationRejectionsSkipTheEntryAndNodeLocalFailuresStopTheMember() {
        MessageDispatcher dispatcher = new MessageDispatcher();
        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_CHARTER, "{}", 64));
        dispatcher.setFederationCallback(new MessageDispatcher.FederationCallback() {
            @Override
            public void applyCharter(java.util.Map<String, Object> command, AppliedLogPosition position) {
                throw new MutationRejectedException("charter already committed");
            }

            @Override
            public void applyDirectory(java.util.Map<String, Object> command, AppliedLogPosition position) {
                throw new IllegalStateException("disk full");
            }
        });
        assertFalse(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_CHARTER, "{}", 64));
        assertFalse(dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_CHARTER, "not json", 64));
        assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatchAt(dispatcher, SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE, "{}", 64));
    }

    private boolean dispatchAt(MessageDispatcher dispatcher, int templateId, String payload, long logPosition) {
        DirectBuffer buffer = bufferFor(buildMessageBytes(templateId, payload));
        return dispatcher.dispatch(System.currentTimeMillis(), logPosition, buffer, 0,
            SimpleMessageHeader.ENCODED_LENGTH + payload.getBytes(StandardCharsets.UTF_8).length);
    }

    private boolean dispatch(MessageDispatcher dispatcher, int templateId, String payload) {
        DirectBuffer buffer = bufferFor(buildMessageBytes(templateId, payload));
        return dispatcher.dispatch(System.currentTimeMillis(), buffer, 0,
            SimpleMessageHeader.ENCODED_LENGTH + payload.getBytes(StandardCharsets.UTF_8).length);
    }

    private byte[] buildMessageBytes(int templateId, String payload) {
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[SimpleMessageHeader.ENCODED_LENGTH + payloadBytes.length];
        putShortLE(bytes, 0, (short) payloadBytes.length);
        putShortLE(bytes, 2, (short) templateId);
        putShortLE(bytes, 4, (short) 1);
        putShortLE(bytes, 6, (short) 1);
        System.arraycopy(payloadBytes, 0, bytes, SimpleMessageHeader.ENCODED_LENGTH, payloadBytes.length);
        return bytes;
    }

    private DirectBuffer bufferFor(byte[] bytes) {
        DirectBuffer buffer = mock(DirectBuffer.class);
        Mockito.doAnswer(invocation -> {
            int offset = invocation.getArgument(0);
            byte[] dest = invocation.getArgument(1);
            int length = Math.min(dest.length, bytes.length - offset);
            if (length > 0) {
                System.arraycopy(bytes, offset, dest, 0, length);
            }
            return null;
        }).when(buffer).getBytes(Mockito.anyInt(), any(byte[].class));
        when(buffer.getShort(Mockito.anyInt(), Mockito.any(java.nio.ByteOrder.class))).thenAnswer(invocation -> {
            int offset = invocation.getArgument(0);
            java.nio.ByteOrder order = invocation.getArgument(1);
            if (order != java.nio.ByteOrder.LITTLE_ENDIAN) {
                throw new IllegalArgumentException("Unexpected byte order");
            }
            int lo = bytes[offset] & 0xFF;
            int hi = bytes[offset + 1] & 0xFF;
            return (short) ((hi << 8) | lo);
        });
        return buffer;
    }

    private void putShortLE(byte[] bytes, int offset, short value) {
        bytes[offset] = (byte) (value & 0xFF);
        bytes[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }
}

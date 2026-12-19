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

import org.apache.jackrabbit.oak.api.PropertyState;
import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.commons.json.JsopBuilder;
import org.apache.jackrabbit.oak.plugins.blob.datastore.DataStoreBlobStore;
import org.apache.jackrabbit.oak.plugins.blob.datastore.OakFileDataStore;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.segment.consensus.federation.FederationFixtures;
import org.apache.jackrabbit.oak.segment.consensus.security.ReplicatedSignatureCheck;
import org.apache.jackrabbit.oak.segment.consensus.security.TestSigner;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.blob.data.DataStore;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.any;

public class WriteApplicationServiceTest {

    private static final String WALLET = "0x1234567890abcdef1234567890abcdef12345678";
    private static final String PATH = "/oak-chain/aa/bb/cc/" + WALLET + "/Acme/content/doc-1";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void testApplyWriteCreatesWalletAndContentNodesAndInvokesCallbacks() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        doAnswer(invocation -> {
            Runnable callback = invocation.getArgument(0);
            if (callback != null) {
                callback.run();
            }
            return true;
        }).when(flushService).onChangeApplied(any());
        WriteApplicationService service = new WriteApplicationService(fileStore, () -> nodeStore, () -> null, flushService);

        AtomicReference<String> updatedHead = new AtomicReference<>();
        AtomicReference<String> durableProposal = new AtomicReference<>();
        AtomicReference<String> durableHead = new AtomicReference<>();
        AtomicReference<String> sseEvent = new AtomicReference<>();
        service.setHeadUpdateCallback(updatedHead::set);
        service.setDurabilityCallback(new WriteApplicationService.DurabilityCallback() {
            @Override
            public void onDurable(String proposalId, String head) {
                durableProposal.set(proposalId);
                durableHead.set(head);
            }

            @Override
            public void onFailure(String proposalId, String error) {
            }
        });
        service.setSseEventCallback(new WriteApplicationService.SSEEventCallback() {
            @Override
            public void emitContentWrite(String path, String wallet, String org, String message, String signature, String contentType) {
                sseEvent.set("content:" + path + ":" + wallet + ":" + org + ":" + contentType);
            }

            @Override
            public void emitBinaryUpload(String path, String wallet, String org, String message, String blobId, String mimeType) {
                sseEvent.set("binary");
            }
        });

        String newHead = service.applyWriteWithAuditMetadata(
            WALLET,
            PATH,
            "page",
            "{\"title\":\"Hello\",\"body\":\"World\",\"tags\":[\"one\",\"two\"],\"meta\":{\"published\":true},\"payload\":{\"kind\":\"note\"}}",
            "0xsig",
            null,
            null,
            MutationAuditMetadata.write(null, null, "proposal-1", null, null, null, null));

        assertEquals("new-head", newHead);
        assertEquals("new-head", updatedHead.get());
        assertEquals("proposal-1", durableProposal.get());
        assertEquals("new-head", durableHead.get());
        assertEquals("content:" + PATH + ":" + WALLET + ":Acme:page", sseEvent.get());
        verify(flushService).onChangeApplied(any());

        NodeState walletNode = contentNode(nodeStore, "/oak-chain/aa/bb/cc/" + WALLET);
        assertEquals(Type.DATE, walletNode.getProperty("jcr:created").getType());
        assertEquals(1L, longProperty(walletNode, RecordContract.CONTENT_COUNT));
        assertEquals(1L, longProperty(walletNode, RecordContract.TOTAL_WRITES));

        NodeState contentNode = contentNode(nodeStore, PATH);
        assertEquals("page", stringProperty(contentNode, RecordContract.CONTENT_TYPE));
        assertEquals("proposal-1", stringProperty(contentNode, RecordContract.PROPOSAL_ID));
        assertEquals("0xsig", stringProperty(contentNode, RecordContract.SIGNATURE));
        assertEquals("Acme", stringProperty(contentNode, RecordContract.ORGANIZATION));
        assertEquals(WALLET, stringProperty(contentNode, "jcr:createdBy"));
        assertEquals("Hello", stringProperty(contentNode, "jcr:title"));
        assertEquals("only payload fields become properties", "note", stringProperty(contentNode, "kind"));
        for (String topLevel : new String[] {"body", "tags", "meta", "oak:body", "oak:tags", "oak:metaJson", "oak:payloadJson"}) {
            assertFalse(topLevel, contentNode.hasProperty(topLevel));
        }
    }

    @Test
    public void testApplyWriteWithAuditMetadataStillAppliesWhenEpochFieldsAbsent() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        doAnswer(invocation -> {
            Runnable callback = invocation.getArgument(0);
            if (callback != null) {
                callback.run();
            }
            return true;
        }).when(flushService).onChangeApplied(any());
        WriteApplicationService service = new WriteApplicationService(fileStore, () -> nodeStore, () -> null, flushService);

        AtomicReference<String> durableProposal = new AtomicReference<>();
        service.setDurabilityCallback(new WriteApplicationService.DurabilityCallback() {
            @Override
            public void onDurable(String proposalId, String head) {
                durableProposal.set(proposalId);
            }

            @Override
            public void onFailure(String proposalId, String error) {
            }
        });

        String newHead = service.applyWriteWithAuditMetadata(
            WALLET,
            PATH,
            "page",
            "body",
            "0xsig",
            null,
            null,
            MutationAuditMetadata.write("tx-1", "corr-1", "proposal-audit", "0xeth", null, null, null)
        );

        assertEquals("new-head", newHead);
        assertEquals("proposal-audit", durableProposal.get());
        assertEquals("proposal-audit", stringProperty(contentNode(nodeStore, PATH), "oak:proposalId"));
    }

    @Test
    public void writeTypesEveryContainerOnThePathAndTheRecordAsNames() {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        writeService(nodeStore).applyWriteWithAuditMetadata(WALLET, PATH, "page", "hello", "0xsig", null, null, MutationAuditMetadata.write(null, null, null, null, null, null, null));

        NodeState node = nodeStore.getRoot();
        String[] parts = PATH.substring(1).split("/");
        for (int i = 0; i < parts.length; i++) {
            node = node.getChildNode(parts[i]);
            String expected = i < parts.length - 1 ? WalletPathUtil.CONTAINER_TYPE : WalletPathUtil.RECORD_TYPE;
            assertEquals(parts[i], expected, node.getName("jcr:primaryType"));
        }
    }

    @Test
    public void writeKeepsTheTypeOfAnExistingNodeOnThePath() {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        WriteApplicationService service = writeService(nodeStore);
        service.applyWriteWithAuditMetadata(WALLET, PATH, "page", "parent", "0xsig", null, null, MutationAuditMetadata.write(null, null, "proposal-1", null, null, null, null));
        service.applyWriteWithAuditMetadata(WALLET, PATH + "/child", "page", "child", "0xsig", null, null, MutationAuditMetadata.write(null, null, "proposal-2", null, null, null, null));

        assertEquals(WalletPathUtil.RECORD_TYPE, contentNode(nodeStore, PATH).getName("jcr:primaryType"));
        assertEquals(WalletPathUtil.RECORD_TYPE, contentNode(nodeStore, PATH + "/child").getName("jcr:primaryType"));
    }

    private static WriteApplicationService writeService(MemoryNodeStore nodeStore) {
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        doAnswer(invocation -> true).when(flushService).onChangeApplied(any());
        return new WriteApplicationService(fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> null, flushService);
    }

    @Test
    public void testTextWriteCarriesNoBinaryProperties() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        doAnswer(invocation -> true).when(flushService).onChangeApplied(any());
        WriteApplicationService service = new WriteApplicationService(fileStore, () -> nodeStore, () -> null, flushService);

        service.applyWriteWithAuditMetadata(WALLET, PATH, "asset", "plain-text", "0xsig", null, null,
            MutationAuditMetadata.write(null, null, null, null, null, null, null));

        NodeState contentNode = contentNode(nodeStore, PATH);
        for (String property : new String[] {"oak:binaryStorageMode", "jcr:data", "jcr:blobId", "ipfsCid",
                "ipfsGateway", "jcr:intentToken", "jcr:pendingBinary"}) {
            assertFalse(property, contentNode.hasProperty(property));
        }
        assertFalse(contentNode.hasChildNode(RecordContract.FILE));
        assertFalse(nodeStore.getRoot().hasChildNode(ReplicatedBinaryIndex.ROOT));
    }

    @Test
    public void testApplyWriteUsesLateBoundNodeStoreAndEmitsTheBlobIdWithTheBinaryEvent() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        AtomicReference<MemoryNodeStore> nodeStoreRef = new AtomicReference<>();
        doAnswer(invocation -> true).when(flushService).onChangeApplied(any());
        WriteApplicationService service = new WriteApplicationService(
            fileStore,
            nodeStoreRef::get,
            () -> mock(BlobStore.class),
            flushService);

        AtomicReference<String> binaryEvent = new AtomicReference<>();
        service.setSseEventCallback(new WriteApplicationService.SSEEventCallback() {
            @Override
            public void emitContentWrite(String path, String wallet, String org, String message, String signature, String contentType) {
                binaryEvent.set("unexpected-content-event");
            }

            @Override
            public void emitBinaryUpload(String path, String wallet, String org, String message, String blobId, String mimeType) {
                binaryEvent.set(path + "|" + wallet + "|" + org + "|" + blobId + "|" + mimeType);
            }
        });

        MemoryNodeStore authoritativeStore = new MemoryNodeStore();
        nodeStoreRef.set(authoritativeStore);

        String newHead = service.applyWriteWithAuditMetadata(
            WALLET,
            PATH,
            "file",
            "binary-message",
            "0xsig",
            "deadbeef#123",
            "image/jpeg",
            MutationAuditMetadata.write(null, null, "proposal-binary", null, null, null, null));

        assertEquals("new-head", newHead);
        assertEquals(PATH + "|" + WALLET + "|Acme|deadbeef#123|image/jpeg", binaryEvent.get());
        NodeState stored = contentNode(authoritativeStore, PATH).getChildNode(RecordContract.FILE).getChildNode("jcr:content");
        assertEquals("deadbeef#123", stored.getProperty("jcr:data").getValue(Type.BINARY).getContentIdentity());
        assertEquals("image/jpeg", stringProperty(stored, "jcr:mimeType"));
        verify(flushService).onChangeApplied(any());
    }

    @Test
    public void binaryWriteWithoutBlobStoreFailsAsNodeLocalInsteadOfWritingAStringReference() {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> (BlobStore) null, flushService);

        RuntimeException failure = assertThrows(RuntimeException.class, () -> service.applyWriteWithAuditMetadata(
            WALLET, PATH, "file", "m", "0xsig", "deadbeef#123", "image/jpeg", MutationAuditMetadata.write(null, null, "proposal-binary", null, null, null, null)));

        assertFalse("a node-local failure must not be a deterministic rejection",
            MutationRejectedException.isCauseOf(failure));
        assertTrue(failure.getCause() instanceof IllegalStateException);
        assertTrue(failure.getCause().getMessage(), failure.getCause().getMessage().contains("BlobStore unavailable"));
        assertFalse("nothing may be committed", contentNode(nodeStore, PATH).exists());
        verifyNoInteractions(flushService);
    }

    @Test
    public void binaryWriteStoresTheSameContentOnEveryMemberAndNeverAsksTheDataStore() {
        DataStore first = mock(DataStore.class);
        DataStore second = mock(DataStore.class);

        NodeState memberA = applyBinaryWrite(first);
        NodeState memberB = applyBinaryWrite(second);

        assertEquals(nonBinaryProperties(memberA), nonBinaryProperties(memberB));
        NodeState fileA = memberA.getChildNode(RecordContract.FILE);
        assertEquals("nt:file", fileA.getName("jcr:primaryType"));
        assertEquals(nonBinaryProperties(fileA.getChildNode("jcr:content")),
            nonBinaryProperties(memberB.getChildNode(RecordContract.FILE).getChildNode("jcr:content")));
        assertFalse(memberA.hasProperty("ipfsCid"));
        verifyNoInteractions(first, second);
    }

    @Test
    public void binaryWriteRecordsTheBlobInTheReplicatedIndex() {
        String identifier = "ab".repeat(32);
        MemoryNodeStore member = applyIndexedBinaryWrite(identifier + "#3");

        assertTrue(ReplicatedBinaryIndex.contains(member.getRoot(), identifier));
    }

    @Test
    public void writesWithoutAStoredBinaryRecordNothingInTheReplicatedIndex() {
        assertFalse(applyIndexedBinaryWrite("0x010203").getRoot()
            .hasChildNode(ReplicatedBinaryIndex.ROOT));
        assertFalse(applyIndexedBinaryWrite(null).getRoot()
            .hasChildNode(ReplicatedBinaryIndex.ROOT));
    }

    @Test
    public void replayedProposalDoesNotRewriteTheReplicatedIndex() {
        String identifier = "cd".repeat(32);
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        DataStoreBlobStore blobStore = mock(DataStoreBlobStore.class);
        when(blobStore.getDataStore()).thenReturn(mock(DataStore.class));
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> blobStore, mock(FileStoreFlushService.class));
        MutationAuditMetadata audit = MutationAuditMetadata.write(null, null, "p-replay", null, null, null, null)
            .withAppliedAt(1_000L);

        service.applyWriteWithAuditMetadata(WALLET, PATH, "file", "m", "0xsig", identifier + "#3",
            "image/png", audit);
        NodeState afterFirst = nodeStore.getRoot().getChildNode(ReplicatedBinaryIndex.ROOT);
        service.applyWriteWithAuditMetadata(WALLET, PATH, "file", "m", "0xsig", identifier + "#3",
            "image/png", audit);

        assertEquals(afterFirst, nodeStore.getRoot().getChildNode(ReplicatedBinaryIndex.ROOT));
    }

    @Test
    public void testApplyWriteIsIdempotentForDuplicateProposalReplay() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        doAnswer(invocation -> {
            Runnable callback = invocation.getArgument(0);
            if (callback != null) {
                callback.run();
            }
            return true;
        }).when(flushService).onChangeApplied(any());
        WriteApplicationService service = new WriteApplicationService(fileStore, () -> nodeStore, () -> null, flushService);

        AtomicInteger durableCount = new AtomicInteger();
        service.setDurabilityCallback(new WriteApplicationService.DurabilityCallback() {
            @Override
            public void onDurable(String proposalId, String durableHead) {
                durableCount.incrementAndGet();
            }

            @Override
            public void onFailure(String proposalId, String error) {
            }
        });

        service.applyWriteWithAuditMetadata(
            WALLET,
            PATH,
            "page",
            "body",
            "0xsig",
            null,
            null,
            MutationAuditMetadata.write(null, null, "proposal-replay", null, null, null, null));

        service.applyWriteWithAuditMetadata(
            WALLET,
            PATH,
            "page",
            "body",
            "0xsig",
            null,
            null,
            MutationAuditMetadata.write(null, null, "proposal-replay", null, null, null, null));

        NodeState walletNode = contentNode(nodeStore, "/oak-chain/aa/bb/cc/" + WALLET);
        NodeState contentNode = contentNode(nodeStore, PATH);
        assertEquals(1L, longProperty(walletNode, RecordContract.CONTENT_COUNT));
        assertEquals(1L, longProperty(walletNode, RecordContract.TOTAL_WRITES));
        assertEquals("proposal-replay", stringProperty(contentNode, RecordContract.PROPOSAL_ID));
        assertEquals("a duplicate still reports durability; the engine skips reports the log already holds",
            2, durableCount.get());
        verify(flushService, times(2)).onChangeApplied(any());
    }

    @Test
    public void testApplyWriteDeliversDurabilityCallbackWhenDeferredFlushCompletes() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        AtomicReference<Runnable> deferredFlush = new AtomicReference<>();
        doAnswer(invocation -> {
            deferredFlush.set(invocation.getArgument(0));
            return false;
        }).when(flushService).onChangeApplied(any());
        WriteApplicationService service = new WriteApplicationService(fileStore, () -> nodeStore, () -> null, flushService);

        AtomicReference<String> durableProposal = new AtomicReference<>();
        AtomicReference<String> durableHead = new AtomicReference<>();
        service.setDurabilityCallback(new WriteApplicationService.DurabilityCallback() {
            @Override
            public void onDurable(String proposalId, String head) {
                durableProposal.set(proposalId);
                durableHead.set(head);
            }

            @Override
            public void onFailure(String proposalId, String error) {
            }
        });

        String newHead = service.applyWriteWithAuditMetadata(
            WALLET,
            PATH,
            "page",
            "body",
            "0xsig",
            null,
            null,
            MutationAuditMetadata.write(null, null, "proposal-deferred", null, null, null, null));

        assertEquals("new-head", newHead);
        assertNull(durableProposal.get());
        assertNull(durableHead.get());
        assertNotNull(deferredFlush.get());
        deferredFlush.get().run();
        assertEquals("proposal-deferred", durableProposal.get());
        assertEquals("new-head", durableHead.get());
        verify(flushService).onChangeApplied(any());
    }

    @Test
    public void testApplyWriteReportsDurabilityFailureForInvalidPath() {
        FileStore fileStore = fileStoreWithHeads("prev-head", "new-head");
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        FileStoreFlushService flushService = mock(FileStoreFlushService.class);
        WriteApplicationService service = new WriteApplicationService(fileStore, () -> nodeStore, () -> null, flushService);

        AtomicReference<String> failedProposal = new AtomicReference<>();
        AtomicReference<String> failureMessage = new AtomicReference<>();
        service.setDurabilityCallback(new WriteApplicationService.DurabilityCallback() {
            @Override
            public void onDurable(String proposalId, String durableHead) {
            }

            @Override
            public void onFailure(String proposalId, String error) {
                failedProposal.set(proposalId);
                failureMessage.set(error);
            }
        });

        try {
            service.applyWriteWithAuditMetadata(
                WALLET,
                "/invalid/path",
                "page",
                "body",
                "0xsig",
                null,
                null,
                MutationAuditMetadata.write(null, null, "proposal-fail", null, null, null, null));
        } catch (RuntimeException e) {
            assertTrue(e.getMessage().contains("Failed to apply replicated write"));
        }

        assertEquals("proposal-fail", failedProposal.get());
        assertNotNull(failureMessage.get());
        assertTrue(failureMessage.get().contains("Invalid path format"));
    }

    @Test
    public void testExtractOrganizationFromPath() {
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"),
            MemoryNodeStore::new,
            () -> null,
            mock(FileStoreFlushService.class));

        assertEquals("Acme", MutationApplySupport.extractOrganizationFromPath(PATH));
        assertEquals(null, MutationApplySupport.extractOrganizationFromPath("/oak-chain/aa/bb/cc/" + WALLET + "/content/doc-1"));
        assertEquals(null, MutationApplySupport.extractOrganizationFromPath(null));
    }

    @Test
    public void testProjectedPropertiesDecodeEscapedJson() {
        String title = "He said \"hi\" \\ ok\nline \u00e9 \uD83D\uDE00";
        String body = "a } b { \"q\" \t tab \u0001 \u65e5\u672c";
        List<String> tags = Arrays.asList("a\"b", "c\\d", "e\nf", "\uD83D\uDE00", "");
        String meta = "{\"note\":" + JsopBuilder.encode("x \"y\" } \\") + ",\"n\":[1,-2,{\"k\":\"v\"}],"
            + "\"ok\":true,\"z\":null,\"f\":1.5}";
        String payload = "{\"kind\":" + JsopBuilder.encode("note \"q\"\n") + "}";
        StringBuilder tagsJson = new StringBuilder("[");
        for (String tag : tags) {
            tagsJson.append(tagsJson.length() > 1 ? "," : "").append(JsopBuilder.encode(tag));
        }
        String message = "{\"title\":" + JsopBuilder.encode(title) + ",\"body\":" + JsopBuilder.encode(body)
            + ",\"tags\":" + tagsJson + "]" + ",\"meta\":" + meta + ",\"payload\":" + payload + "}";

        NodeState contentNode = applyMessage(message);

        assertEquals(message, stringProperty(contentNode, RecordContract.MESSAGE));
        assertEquals(title, stringProperty(contentNode, "jcr:title"));
        assertEquals("note \"q\"\n", stringProperty(contentNode, "kind"));
        assertFalse("body, tags and meta stay in the message only", contentNode.hasProperty("body"));
    }

    @Test
    public void testProjectionOnlyForTopLevelFieldsOfJsonObjects() {
        for (String message : new String[] {"plain \"title\":\"x\"", "{\"title\":\"unterminated}", "[\"title\"]"}) {
            NodeState contentNode = applyMessage(message);
            assertEquals(message, stringProperty(contentNode, RecordContract.MESSAGE));
            assertNull(message, contentNode.getProperty("jcr:title"));
        }
        NodeState nested = applyMessage("{\"meta\":{\"title\":\"nested\",\"tags\":[\"t\"]}}");
        assertNull(nested.getProperty("jcr:title"));
        assertNull(nested.getProperty("tags"));
    }

    private static NodeState applyMessage(String message) {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> null, mock(FileStoreFlushService.class));
        service.applyWriteWithAuditMetadata(WALLET, PATH, "page", message, "0xsig", null, null, MutationAuditMetadata.write(null, null, "proposal-1", null, null, null, null));
        return contentNode(nodeStore, PATH);
    }

    @Test
    public void federatedWritesFollowTheCommittedDirectory() throws Exception {
        MemoryNodeStore nodeStore = FederationFixtures.store(FederationFixtures.charterA(),
            FederationFixtures.directory(1, FederationFixtures.entryA("ACTIVE"), FederationFixtures.entryB()));
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> null, mock(FileStoreFlushService.class));
        String delegated = FederationFixtures.pathUnder(FederationFixtures.NAMESPACE_A2);

        service.applyWriteWithAuditMetadata(FederationFixtures.WRITER_A, delegated, "page", "{\"t\":1}", "0xsig", null, null, MutationAuditMetadata.write(null, null, "p-1", null, null, null, null));
        assertTrue(contentNode(nodeStore, delegated).exists());
        NodeState walletNode = contentNode(nodeStore, WalletPathUtil.getShardRoot(FederationFixtures.NAMESPACE_A2));
        assertTrue("the namespace, not the delegated writer, owns the wallet node", walletNode.hasProperty("jcr:created"));
        assertEquals("the delegated writer signed the record",
            FederationFixtures.WRITER_A, stringProperty(contentNode(nodeStore, delegated), "jcr:createdBy"));

        for (String[] attempt : new String[][] {
            {FederationFixtures.NAMESPACE_B, FederationFixtures.pathUnder(FederationFixtures.NAMESPACE_B)},
            {FederationFixtures.STRANGER, FederationFixtures.pathUnder(FederationFixtures.NAMESPACE_A)},
            {FederationFixtures.STRANGER, FederationFixtures.pathUnder(FederationFixtures.STRANGER)},
            {FederationFixtures.WRITER_A, "/oak-chain/aa/bb/cc/" + FederationFixtures.NAMESPACE_A + "/content/x"}}) {
            assertThrows(MutationRejectedException.class, () -> service.applyWriteWithAuditMetadata(attempt[0], attempt[1], "page",
                "{\"t\":1}", "0xsig", null, null, MutationAuditMetadata.write(null, null, "p-2", null, null, null, null)));
            assertFalse(contentNode(nodeStore, attempt[1]).exists());
        }
    }

    @Test
    public void signedWriteAppliesWhenSignaturesAreCheckedOnApply() {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> null, mock(FileStoreFlushService.class));
        service.setSignatureCheck(ReplicatedSignatureCheck.ON);
        String path = "/oak-chain/aa/bb/cc/" + TestSigner.ADDRESS + "/Acme/content/doc-1";

        service.applyWriteWithAuditMetadata(TestSigner.ADDRESS, path, "page", "{\"t\":1}", TestSigner.sign("{\"t\":1}"),
            null, null, MutationAuditMetadata.write(null, null, "p-1", null, null, null, null));

        assertTrue(contentNode(nodeStore, path).exists());
    }

    @Test
    public void writeTheWalletDidNotSignIsRejectedOnApplyAndReportedAsFailed() {
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> null, mock(FileStoreFlushService.class));
        service.setSignatureCheck(ReplicatedSignatureCheck.ON);
        AtomicReference<String> failure = new AtomicReference<>();
        service.setDurabilityCallback(new WriteApplicationService.DurabilityCallback() {
            @Override
            public void onDurable(String proposalId, String head) {
            }

            @Override
            public void onFailure(String proposalId, String error) {
                failure.set(proposalId + ": " + error);
            }
        });
        String path = "/oak-chain/aa/bb/cc/" + TestSigner.ADDRESS + "/Acme/content/doc-1";

        assertThrows(MutationRejectedException.class, () -> service.applyWriteWithAuditMetadata(TestSigner.ADDRESS, path,
            "page", "{\"t\":2}", TestSigner.sign("{\"t\":1}"), null, null,
            MutationAuditMetadata.write(null, null, "p-2", null, null, null, null)));

        assertFalse(contentNode(nodeStore, path).exists());
        assertEquals("p-2: Signature verification failed for wallet " + TestSigner.ADDRESS, failure.get());
    }

    private static NodeState applyBinaryWrite(DataStore dataStore) {
        DataStoreBlobStore blobStore = mock(DataStoreBlobStore.class);
        when(blobStore.getDataStore()).thenReturn(dataStore);
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> blobStore, mock(FileStoreFlushService.class));
        service.applyWriteWithAuditMetadata(WALLET, PATH, "file", "m", "0xsig", "blob-1#3", "image/png",
            MutationAuditMetadata.write(null, null, "p-1", null, null, null, null).withAppliedAt(1_000L));
        return contentNode(nodeStore, PATH);
    }

    private static MemoryNodeStore applyIndexedBinaryWrite(String blobId) {
        DataStoreBlobStore blobStore = mock(DataStoreBlobStore.class);
        when(blobStore.getDataStore()).thenReturn(mock(DataStore.class));
        MemoryNodeStore nodeStore = new MemoryNodeStore();
        WriteApplicationService service = new WriteApplicationService(
            fileStoreWithHeads("prev-head", "new-head"), () -> nodeStore, () -> blobStore, mock(FileStoreFlushService.class));
        service.applyWriteWithAuditMetadata(WALLET, PATH, "file", "m", "0xsig", blobId, "image/png",
            MutationAuditMetadata.write(null, null, "p-1", null, null, null, null).withAppliedAt(1_000L));
        return nodeStore;
    }

    private static Map<String, String> nonBinaryProperties(NodeState node) {
        Map<String, String> properties = new TreeMap<>();
        for (PropertyState property : node.getProperties()) {
            if (property.getType() != Type.BINARY) {
                properties.put(property.getName(), property.getValue(Type.STRING));
            }
        }
        return properties;
    }

    @Test
    public void testFollowerSharingTheFileStoreReadsTheBinaryTheLeaderStored() throws Exception {
        File shared = temp.newFolder("cluster-blobs");
        byte[] bytes = new byte[16 * 1024];
        new java.util.Random(7).nextBytes(bytes);
        String blobId = fileBlobStore(shared, temp.newFolder("leader")).writeBlob(new ByteArrayInputStream(bytes));

        BlobStore followerBlobs = fileBlobStore(shared, temp.newFolder("follower"));
        MemoryNodeStore follower = new MemoryNodeStore();
        new WriteApplicationService(fileStoreWithHeads("prev-head", "new-head"), () -> follower, () -> followerBlobs,
            mock(FileStoreFlushService.class)).applyWriteWithAuditMetadata(WALLET, PATH, "file", "m", "0xsig", blobId,
            "application/octet-stream", MutationAuditMetadata.write(null, null, "p-1", null, null, null, null));

        try (InputStream in = contentNode(follower, PATH).getChildNode(RecordContract.FILE).getChildNode("jcr:content")
                .getProperty("jcr:data").getValue(Type.BINARY).getNewStream()) {
            assertArrayEquals(bytes, in.readAllBytes());
        }
    }

    private static BlobStore fileBlobStore(File sharedDirectory, File validatorHome) throws Exception {
        OakFileDataStore dataStore = new OakFileDataStore();
        dataStore.setPath(sharedDirectory.getAbsolutePath());
        dataStore.init(validatorHome.getAbsolutePath());
        return new DataStoreBlobStore(dataStore);
    }

    private static FileStore fileStoreWithHeads(String previousHead, String newHead) {
        FileStore fileStore = mock(FileStore.class, RETURNS_DEEP_STUBS);
        when(fileStore.getHead().getRecordId().toString()).thenReturn(previousHead);
        when(fileStore.getHead().getRecordId().toString10()).thenReturn(newHead);
        return fileStore;
    }

    private static NodeState contentNode(MemoryNodeStore nodeStore, String path) {
        NodeState current = nodeStore.getRoot();
        for (String part : path.substring(1).split("/")) {
            current = current.getChildNode(part);
        }
        return current;
    }

    private static String stringProperty(NodeState node, String name) {
        return node.getProperty(name).getValue(Type.STRING);
    }

    private static long longProperty(NodeState node, String name) {
        return node.getProperty(name).getValue(Type.LONG);
    }
}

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

import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.plugins.blob.datastore.DataStoreBlobStore;
import org.apache.jackrabbit.oak.plugins.blob.datastore.OakFileDataStore;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalState;
import org.apache.jackrabbit.oak.segment.consensus.queue.QueuedProposal;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.security.ReplicatedSignatureCheck;
import org.apache.jackrabbit.oak.segment.consensus.security.TestEnvelopes;
import org.apache.jackrabbit.oak.segment.consensus.security.TestSigner;
import org.apache.jackrabbit.oak.segment.consensus.service.AppliedProposalIndex;
import org.apache.jackrabbit.oak.segment.consensus.service.DeleteApplicationService;
import org.apache.jackrabbit.oak.segment.consensus.service.FileStoreFlushService;
import org.apache.jackrabbit.oak.segment.consensus.service.MutationAuditMetadata;
import org.apache.jackrabbit.oak.segment.consensus.service.WriteApplicationService;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * Envelope writes and deletes built by the leader's real payload builder and applied by real apply services: an
 * envelope entry applies; a replicated message, path, binary or proposal id that does not match the signed envelope
 * is rejected without changing the store.
 */
public class EnvelopeApplyTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static final String MESSAGE = "hello oak";
    private static final String WALLET = TestEnvelopes.WALLET.toLowerCase();
    private static final AeronIngressWritePayloadBuilder LEADER = new AeronIngressWritePayloadBuilder("mock");

    private final OakEnvelope.Domain domain = TestEnvelopes.mockDomain();
    private MemoryNodeStore store;
    private BlobStore blobStore;
    private MessageDispatcher dispatcher;
    private boolean envelopeRequired;
    private ReplicatedSignatureCheck signatureCheck = ReplicatedSignatureCheck.ON;

    @Before
    public void setUp() throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        BlockchainConfig.reset();
        store = TestEnvelopes.storeWithGenesis();
        OakFileDataStore dataStore = new OakFileDataStore();
        dataStore.setPath(folder.newFolder("blobs").getAbsolutePath());
        dataStore.init(folder.getRoot().getAbsolutePath());
        blobStore = new DataStoreBlobStore(dataStore);
        FileStore fileStore = mock(FileStore.class, RETURNS_DEEP_STUBS);
        FileStoreFlushService flush = mock(FileStoreFlushService.class);
        WriteApplicationService writes = new WriteApplicationService(fileStore, () -> store, () -> blobStore, flush);
        DeleteApplicationService deletes = new DeleteApplicationService(fileStore, () -> store, flush);
        dispatcher = new MessageDispatcher(new MessageDispatcher.WriteCallback() {
            @Override
            public void applyWrite(String walletAddress, String path, String contentType, String message,
                                   String signature, String blobId, String mimeType, MutationAuditMetadata audit) {
                writes.setSignatureCheck(signatureCheck);
                writes.applyWriteWithAuditMetadata(walletAddress, path, contentType, message, signature, blobId,
                    mimeType, audit);
            }

            @Override
            public void applyDelete(String walletAddress, String path, String signature, MutationAuditMetadata audit) {
                deletes.setSignatureCheck(signatureCheck);
                deletes.applyDeleteWithAuditMetadata(walletAddress, path, signature, audit);
            }
        });
        dispatcher.setPaymentMode("mock");
        dispatcher.setEnvelopeRequired(() -> envelopeRequired);
    }

    @After
    public void tearDown() {
        BlockchainConfig.reset();
    }

    @Test
    public void envelopeWriteAndDeleteApply() {
        envelopeRequired = true;
        QueuedProposal write = write(TestEnvelopes.textWrite(MESSAGE), null);
        AeronEncodedMessage entry = single(write);
        assertTrue(entry.json, entry.json.contains("\"admission\":\"envelope-v1\""));
        assertTrue(entry.json, entry.json.startsWith("{\"proposalId\":\"" + write.getProposalId() + "\""));
        assertTrue(entry.json, entry.json.contains("\"envelope\":{\"v\":1,\"organization\":\"acme\",\"createdAt\":"
            + TestEnvelopes.CREATED_AT + ",\"deadline\":" + TestEnvelopes.DEADLINE + ",\"salt\":\""
            + TestEnvelopes.SALT + "\",\"binarySha256\":\"" + OakEnvelope.NO_BINARY + "\",\"binarySize\":0}"));

        assertTrue(dispatch(entry));
        assertEquals(MESSAGE, node(write.getPath()).getString(RecordContract.MESSAGE));
        assertEquals(write.getPath(), AppliedProposalIndex.find(store.getRoot(), write.getProposalId()).path());

        OakEnvelope deleteEnvelope = TestEnvelopes.delete(write.getPath());
        QueuedProposal delete = proposal(deleteEnvelope.digest(domain), write.getPath(), deleteEnvelope);
        delete.setType(QueuedProposal.ProposalType.DELETE);
        assertTrue(dispatch(LEADER.buildDeleteProposal(WALLET, delete.getPath(), delete.getSignature(), null,
            delete.toAuditMetadata())));
        assertFalse(node(write.getPath()).exists());
        assertNotNull(AppliedProposalIndex.find(store.getRoot(), delete.getProposalId()));
    }

    @Test
    public void envelopeWriteWithABinaryAppliesAgainstTheStoresBlobId() throws Exception {
        byte[] bytes = {1, 2, 3};
        String blobId = blobStore.writeBlob(new ByteArrayInputStream(bytes));
        QueuedProposal write = write(TestEnvelopes.binaryWrite(MESSAGE, bytes, "image/png"), blobId);

        assertTrue(dispatch(LEADER.buildWriteBatch(List.of(write), null)));

        NodeState bytesNode = node(write.getPath()).getChildNode(RecordContract.FILE).getChildNode("jcr:content");
        assertEquals(blobId, bytesNode.getProperty("jcr:data").getValue(Type.BINARY).getContentIdentity());
        assertEquals("image/png", bytesNode.getString("jcr:mimeType"));
    }

    @Test
    public void anEntryThatDoesNotMatchItsEnvelopeIsRejectedWithoutChangingTheStore() throws Exception {
        byte[] bytes = {1, 2, 3};
        String blobId = blobStore.writeBlob(new ByteArrayInputStream(bytes));
        String otherBlob = blobStore.writeBlob(new ByteArrayInputStream(new byte[] {1, 2, 4}));
        OakEnvelope envelope = TestEnvelopes.binaryWrite(MESSAGE, bytes, "image/png");

        QueuedProposal message = write(envelope, blobId);
        message.setMessage(MESSAGE + "!");
        QueuedProposal path = write(envelope, blobId);
        path.setPath(path.getPath() + "x");
        QueuedProposal binary = write(envelope, otherBlob);
        QueuedProposal mime = write(envelope, blobId);
        mime.setMimeType("text/html");
        QueuedProposal signature = write(envelope, blobId);
        signature.setSignature(TestEnvelopes.signDigest(signature.getProposalId(), TestSigner.wallet(1)));
        QueuedProposal wallet = write(envelope, blobId);
        wallet.setWalletAddress(TestSigner.wallet(1).getAddress().toLowerCase());
        String otherId = TestSigner.proposalId("another id");
        QueuedProposal proposalId = proposal(otherId, envelope.writePath(envelope.contentType(), otherId), envelope);
        proposalId.setMessage(MESSAGE);
        proposalId.setBlobId(blobId);
        proposalId.setMimeType("image/png");

        NodeState before = store.getRoot();
        for (QueuedProposal tampered : List.of(message, path, binary, mime, signature, wallet, proposalId)) {
            assertFalse(tampered.getPath(), dispatch(single(tampered)));
            assertFalse(tampered.getPath(), dispatch(LEADER.buildWriteBatch(List.of(tampered), null)));
        }
        assertEquals("nothing was applied", before, store.getRoot());

        OakEnvelope deleteEnvelope = TestEnvelopes.delete(envelope.writePath(envelope.contentType(), otherId));
        QueuedProposal delete = proposal(deleteEnvelope.digest(domain), envelope.writePath(envelope.contentType(), otherId) + "x",
            deleteEnvelope);
        assertFalse(dispatch(LEADER.buildDeleteProposal(WALLET, delete.getPath(), delete.getSignature(), null,
            delete.toAuditMetadata())));
        assertEquals(before, store.getRoot());
    }

    @Test
    public void withSignaturesOffTheBindingsAreStillChecked() {
        signatureCheck = ReplicatedSignatureCheck.OFF;
        QueuedProposal unsigned = write(TestEnvelopes.textWrite(MESSAGE), null);
        unsigned.setSignature("0x00");
        QueuedProposal moved = write(TestEnvelopes.textWrite(MESSAGE), null);
        moved.setPath(moved.getPath() + "x");

        assertFalse("the path binding does not depend on the signature check", dispatch(single(moved)));
        assertTrue(dispatch(single(unsigned)));
        assertTrue(node(unsigned.getPath()).exists());
    }

    @Test
    public void aMemberRequiringEnvelopesStopsOnALegacyStampedEntryAndAppliesAnUnstampedOne() {
        envelopeRequired = true;
        String path = "/oak-chain/7e/5f/45/" + WALLET + "/content/page-1-legacy00";
        String signature = TestSigner.sign(MESSAGE, TestEnvelopes.SIGNER);
        MutationAuditMetadata audit = MutationAuditMetadata.write(null, null, TestSigner.proposalId("legacy"), null,
            null, null, null);
        AeronEncodedMessage stamped = LEADER.buildWriteProposal(WALLET, path, "page", MESSAGE, signature, null, audit);
        assertTrue(stamped.json, stamped.json.contains("\"admission\":\"legacy\""));
        NodeState before = store.getRoot();

        MessageDispatcher.ReplicatedApplyException stop = assertThrows(MessageDispatcher.ReplicatedApplyException.class,
            () -> dispatch(stamped));
        assertTrue(stop.getMessage(), stop.getMessage().contains("requires the signed admission envelope"));
        assertEquals(before, store.getRoot());

        AeronEncodedMessage unstamped = new AeronIngressWritePayloadBuilder()
            .buildWriteProposal(WALLET, path, "page", MESSAGE, signature, null, audit);
        assertFalse(unstamped.json.contains("admission"));
        assertTrue("entries written before stamping still apply", dispatch(unstamped));
        assertTrue(node(path).exists());

        envelopeRequired = false;
        String next = "/oak-chain/7e/5f/45/" + WALLET + "/content/page-2-legacy00";
        assertTrue("a member admitting both applies legacy entries", dispatch(LEADER.buildWriteProposal(WALLET, next,
            "page", MESSAGE, signature, null, MutationAuditMetadata.write(null, null, TestSigner.proposalId("next"),
                null, null, null, null))));
    }

    @Test
    public void anInconsistentAdmissionStampIsRejected() {
        Map<String, Object> json = new HashMap<>();
        json.put("admission", OakEnvelope.ADMISSION_ENVELOPE);
        assertThrows(IllegalArgumentException.class, () -> MessageDispatcher.readEnvelope(json,
            OakEnvelope.Kind.WRITE, WALLET, "/p", "page", MESSAGE, null, null));
        json.put("envelope", Map.of("v", 1L, "deadline", 1L, "salt", TestEnvelopes.SALT));
        json.put("admission", OakEnvelope.ADMISSION_LEGACY);
        assertThrows(IllegalArgumentException.class, () -> MessageDispatcher.readEnvelope(json,
            OakEnvelope.Kind.DELETE, WALLET, "/p", null, null, null, null));
        json.put("admission", OakEnvelope.ADMISSION_ENVELOPE);
        assertEquals("/p", MessageDispatcher.readEnvelope(json, OakEnvelope.Kind.DELETE, WALLET, "/p", null, null,
            null, null).contentPath());
        json.put("envelope", Map.of("v", 2L, "deadline", 1L, "salt", TestEnvelopes.SALT));
        assertThrows(IllegalArgumentException.class, () -> MessageDispatcher.readEnvelope(json,
            OakEnvelope.Kind.DELETE, WALLET, "/p", null, null, null, null));
        json.put("envelope", Map.of("v", 1L, "salt", TestEnvelopes.SALT));
        assertThrows(IllegalArgumentException.class, () -> MessageDispatcher.readEnvelope(json,
            OakEnvelope.Kind.DELETE, WALLET, "/p", null, null, null, null));
        json.remove("envelope");
        json.remove("admission");
        assertNull(MessageDispatcher.readEnvelope(json, OakEnvelope.Kind.WRITE, WALLET, "/p", "page", MESSAGE, null,
            null));
    }

    @Test
    public void anEnvelopeEntryBeforeGenesisIsRejected() {
        QueuedProposal write = write(TestEnvelopes.textWrite(MESSAGE), null);
        store = new MemoryNodeStore();
        assertFalse(dispatch(single(write)));
        assertFalse(node(write.getPath()).exists());
    }

    /** What the leader queues after admission: proposal id = digest, path from signed fields, signed by the wallet. */
    private QueuedProposal write(OakEnvelope envelope, String blobId) {
        String digest = envelope.digest(domain);
        QueuedProposal proposal = proposal(digest, envelope.writePath(envelope.contentType(), digest), envelope);
        proposal.setContentType(envelope.contentType());
        proposal.setMessage(MESSAGE);
        proposal.setBlobId(blobId);
        proposal.setMimeType(blobId != null ? envelope.mimeType() : null);
        return proposal;
    }

    private QueuedProposal proposal(String proposalId, String path, OakEnvelope envelope) {
        QueuedProposal proposal = new QueuedProposal(proposalId, "0xtx", 1L, 2L, ProposalState.VERIFIED);
        proposal.setWalletAddress(WALLET);
        proposal.setPath(path);
        proposal.setEnvelope(envelope);
        proposal.setSignature(TestEnvelopes.sign(envelope, domain));
        return proposal;
    }

    private static AeronEncodedMessage single(QueuedProposal p) {
        return LEADER.buildWriteProposalWithBinary(p.getWalletAddress(), p.getPath(), p.getContentType(),
            p.getMessage(), p.getSignature(), null, p.getBlobId(), p.getMimeType(), p.toAuditMetadata());
    }

    private boolean dispatch(AeronEncodedMessage message) {
        return dispatcher.dispatch(1_000L, message.buffer, 0, message.totalLength);
    }

    private NodeState node(String path) {
        NodeState current = store.getRoot();
        for (String part : path.substring(1).split("/")) {
            current = current.getChildNode(part);
        }
        return current;
    }
}

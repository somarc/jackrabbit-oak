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

import org.apache.jackrabbit.oak.plugins.blob.datastore.DataStoreBlobStore;
import org.apache.jackrabbit.oak.plugins.blob.datastore.OakFileDataStore;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronConsensusEngine;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueueManagerOptimized;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueueTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.security.TestEnvelopes;
import org.apache.jackrabbit.oak.segment.consensus.security.TestSigner;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.http.server.ServerContext;
import org.apache.jackrabbit.oak.segment.http.server.model.ClientRegistration;
import org.apache.jackrabbit.oak.spi.blob.BlobOptions;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code /v1/propose-write} and {@code /v1/propose-delete} with a signed EIP-712 admission envelope. */
public class EnvelopeAdmissionHandlerTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static final String TX_HASH = "0xabcdef1234567890";
    private static final String MESSAGE = "hello oak";
    private static final String WALLET = TestEnvelopes.WALLET.toLowerCase(Locale.ROOT);

    private final OakEnvelope.Domain domain = TestEnvelopes.mockDomain();
    private ServerContext context;
    private ProposalQueueManagerOptimized queue;

    @Before
    public void setUp() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "mock");
        BlockchainConfig.reset();
        context = context(TestEnvelopes.storeWithGenesis());
    }

    @After
    public void tearDown() {
        BlockchainConfig.reset();
    }

    @Test
    public void envelopeWriteIsQueuedUnderItsDigestAtThePathItsSignedFieldsDerive() throws Exception {
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        String digest = envelope.digest(domain);
        StringWriter body = new StringWriter();

        HttpServletResponse response = write(writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE), body);

        verify(response).setStatus(HttpServletResponse.SC_ACCEPTED);
        String path = "/oak-chain/7e/5f/45/" + WALLET + "/acme/content/page/page-" + TestEnvelopes.CREATED_AT + "-"
            + digest.substring(2, 10);
        verify(queue).queueEnvelopeWrite(eq(digest), eq(TX_HASH), eq(WALLET), eq(path), eq(MESSAGE), anyString(),
            isNull(), eq(""), eq(envelope));
        assertTrue(body.toString(), body.toString().contains("\"proposalIdSource\":\"envelope\""));
        assertTrue(body.toString(), body.toString().contains("\"storagePath\":\"" + path + "\""));
    }

    @Test
    public void aClientProposalIdMustBeTheDigest() throws Exception {
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        String signature = TestEnvelopes.sign(envelope, domain);

        HttpServletRequest same = writeRequest(envelope, signature, MESSAGE);
        when(same.getParameter("proposalId")).thenReturn(envelope.digest(domain).toUpperCase(Locale.ROOT)
            .replace("0X", "0x"));
        verify(write(same, new StringWriter())).setStatus(HttpServletResponse.SC_ACCEPTED);

        StringWriter body = new StringWriter();
        HttpServletRequest replay = writeRequest(envelope, signature, MESSAGE);
        when(replay.getParameter("proposalId")).thenReturn(TestSigner.proposalId("another id"));
        verify(write(replay, body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"proposal_id_mismatch\""));
    }

    @Test
    public void aCapturedSignatureCannotBeReplayedUnderAnotherSalt() throws Exception {
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        HttpServletRequest request = writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE);
        when(request.getParameter("salt")).thenReturn("0x" + "02".repeat(32));
        StringWriter body = new StringWriter();

        verify(write(request, body)).setStatus(HttpServletResponse.SC_UNAUTHORIZED);

        assertTrue(body.toString(), body.toString().contains("\"code\":\"signature_invalid\""));
        verifyNoInteractions(queue);
    }

    @Test
    public void aTamperedMessageIsRefused() throws Exception {
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        StringWriter body = new StringWriter();

        verify(write(writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE + "!"), body))
            .setStatus(HttpServletResponse.SC_UNAUTHORIZED);

        verifyNoInteractions(queue);
        assertEquals(1L, context.apiRejectedRequests.get());
    }

    @Test
    public void aSwappedBinaryIsRefusedBeforeItIsStored() throws Exception {
        byte[] signed = bytes(5000, 1);
        OakEnvelope envelope = TestEnvelopes.binaryWrite(MESSAGE, signed, "image/png");
        BlobStore blobStore = mock(BlobStore.class);
        context.blobStore = blobStore;
        HttpServletRequest request = multipartRequest(envelope, TestEnvelopes.sign(envelope, domain), bytes(5000, 2));

        verify(write(request, new StringWriter())).setStatus(HttpServletResponse.SC_UNAUTHORIZED);

        verify(blobStore, never()).writeBlob(any(InputStream.class), any(BlobOptions.class));
        verifyNoInteractions(queue);
    }

    @Test
    public void aSignedBinaryIsStoredAndQueuedWithTheStoresBlobId() throws Exception {
        config.set(ProposalQueueTuningConfig.class, "validator.hosted.binary.upload.enabled", "true");
        OakFileDataStore dataStore = new OakFileDataStore();
        dataStore.setPath(folder.newFolder("blobs").getAbsolutePath());
        dataStore.init(folder.getRoot().getAbsolutePath());
        context.blobStore = new DataStoreBlobStore(dataStore);
        byte[] binary = bytes(5000, 1);
        OakEnvelope envelope = TestEnvelopes.binaryWrite(MESSAGE, binary, "image/png");
        String digest = envelope.digest(domain);

        verify(write(multipartRequest(envelope, TestEnvelopes.sign(envelope, domain), binary), new StringWriter()))
            .setStatus(HttpServletResponse.SC_ACCEPTED);

        String blobId = envelope.binarySha256().substring(2) + "#5000";
        verify(queue).queueEnvelopeWrite(eq(digest), eq(TX_HASH), eq(WALLET), eq(envelope.writePath(envelope.contentType(), digest)),
            eq(MESSAGE), anyString(), eq(blobId), eq("image/png"), eq(envelope));
    }

    @Test
    public void theMimeTypeIsSignedWithABinaryAndEmptyWithout() throws Exception {
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        HttpServletRequest request = writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE);
        when(request.getParameter("mimeType")).thenReturn("text/plain");
        StringWriter body = new StringWriter();

        verify(write(request, body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"invalid_envelope\""));
    }

    @Test
    public void malformedEnvelopeFieldsAreRefused() throws Exception {
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        String signature = TestEnvelopes.sign(envelope, domain);
        for (String[] field : new String[][] {{"createdAt", "yesterday"}, {"deadline", "-1"}, {"salt", "0x01"},
                {"contentType", "a/b"}}) {
            HttpServletRequest request = writeRequest(envelope, signature, MESSAGE);
            when(request.getParameter(field[0])).thenReturn(field[1]);
            StringWriter body = new StringWriter();
            verify(write(request, body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
            assertTrue(body.toString(), body.toString().contains("\"code\":\"invalid_envelope\""));
        }
        HttpServletRequest version = writeRequest(envelope, signature, MESSAGE);
        when(version.getParameter("envelopeVersion")).thenReturn("2");
        StringWriter body = new StringWriter();
        verify(write(version, body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"unsupported_envelope_version\""));
        verifyNoInteractions(queue);
    }

    @Test
    public void anExpiredDeadlineIsRefused() throws Exception {
        OakEnvelope envelope = OakEnvelope.write(WALLET, "", "acme", "page", OakEnvelope.messageHash(MESSAGE),
            OakEnvelope.NO_BINARY, 0L, "", TestEnvelopes.CREATED_AT, 1_000L, TestEnvelopes.SALT);
        StringWriter body = new StringWriter();

        verify(write(writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE), body))
            .setStatus(HttpServletResponse.SC_BAD_REQUEST);

        assertTrue(body.toString(), body.toString().contains("\"code\":\"envelope_expired\""));
        verifyNoInteractions(queue);
    }

    @Test
    public void beforeGenesisEnvelopesAreAnswered503() throws Exception {
        context = context(new MemoryNodeStore());
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        StringWriter body = new StringWriter();

        verify(write(writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE), body))
            .setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);

        assertTrue(body.toString(), body.toString().contains("\"code\":\"genesis_pending\""));
    }

    @Test
    public void legacyWritesAreAdmittedUnderBothAndRefusedUnderRequired() throws Exception {
        verify(write(legacyWriteRequest(), new StringWriter())).setStatus(HttpServletResponse.SC_ACCEPTED);

        config.set(ProposalQueueTuningConfig.class, "admission.envelope", "required");
        StringWriter body = new StringWriter();
        verify(write(legacyWriteRequest(), body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"envelope_required\""));

        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        verify(write(writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE), new StringWriter()))
            .setStatus(HttpServletResponse.SC_ACCEPTED);
    }

    @Test
    public void anUnknownPolicyValueRequiresTheEnvelope() throws Exception {
        config.set(ProposalQueueTuningConfig.class, "admission.envelope", "legacy");
        StringWriter body = new StringWriter();
        verify(write(legacyWriteRequest(), body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"envelope_required\""));
    }

    @Test
    public void chainModesRequireTheEnvelopeWhateverThePolicy() throws Exception {
        withSepolia();
        config.set(ProposalQueueTuningConfig.class, "admission.envelope", "both");
        StringWriter body = new StringWriter();
        verify(write(legacyWriteRequest(), body)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"envelope_required\""));

        HttpServletRequest delete = deleteRequest(TestEnvelopes.delete(contentPath()), "0x" + "11".repeat(65));
        when(delete.getParameter("envelopeVersion")).thenReturn(null);
        StringWriter deleteBody = new StringWriter();
        verify(delete(delete, deleteBody)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(deleteBody.toString(), deleteBody.toString().contains("\"code\":\"envelope_required\""));

        OakEnvelope.Domain sepolia = OakEnvelope.Domain.of(BlockchainConfig.Mode.SEPOLIA, TestEnvelopes.GENESIS_DIGEST);
        OakEnvelope envelope = TestEnvelopes.textWrite(MESSAGE);
        verify(write(writeRequest(envelope, TestEnvelopes.sign(envelope, domain), MESSAGE), new StringWriter()))
            .setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        verify(write(writeRequest(envelope, TestEnvelopes.sign(envelope, sepolia), MESSAGE), new StringWriter()))
            .setStatus(HttpServletResponse.SC_ACCEPTED);
    }

    @Test
    public void envelopeDeleteIsQueuedUnderItsDigest() throws Exception {
        OakEnvelope envelope = TestEnvelopes.delete(contentPath());
        StringWriter body = new StringWriter();

        verify(delete(deleteRequest(envelope, TestEnvelopes.sign(envelope, domain)), body))
            .setStatus(HttpServletResponse.SC_ACCEPTED);

        verify(queue).queueEnvelopeDelete(envelope.digest(domain), TX_HASH, WALLET, contentPath(),
            TestEnvelopes.sign(envelope, domain), envelope);
        assertTrue(body.toString(), body.toString().contains("\"proposalIdSource\":\"envelope\""));
    }

    @Test
    public void aDeleteSignedForAnotherPathOrAlreadyExpiredIsRefused() throws Exception {
        OakEnvelope other = TestEnvelopes.delete(contentPath() + "-other");
        HttpServletRequest request = deleteRequest(TestEnvelopes.delete(contentPath()), TestEnvelopes.sign(other, domain));
        verify(delete(request, new StringWriter())).setStatus(HttpServletResponse.SC_UNAUTHORIZED);

        OakEnvelope expired = OakEnvelope.delete(WALLET, "", contentPath(), 1_000L, TestEnvelopes.SALT);
        StringWriter body = new StringWriter();
        verify(delete(deleteRequest(expired, TestEnvelopes.sign(expired, domain)), body))
            .setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(body.toString(), body.toString().contains("\"code\":\"envelope_expired\""));

        HttpServletRequest malformed = deleteRequest(TestEnvelopes.delete(contentPath()), "0x00");
        when(malformed.getParameter("deadline")).thenReturn("soon");
        StringWriter malformedBody = new StringWriter();
        verify(delete(malformed, malformedBody)).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertTrue(malformedBody.toString(), malformedBody.toString().contains("\"code\":\"invalid_envelope\""));
        verifyNoInteractions(queue);

        context = context(new MemoryNodeStore());
        StringWriter pending = new StringWriter();
        verify(delete(deleteRequest(TestEnvelopes.delete(contentPath()), "0x00"), pending))
            .setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        verifyNoInteractions(queue);
    }

    @Test
    public void configPublishesTheEnvelopeDomain() throws Exception {
        String mock = config(context);
        assertTrue(mock, mock.contains("\"envelopeDomain\":{\"name\":\"Oak Chain\",\"version\":\"1\",\"salt\":\"0x"
            + TestEnvelopes.GENESIS_DIGEST + "\"}"));

        withSepolia();
        String sepolia = config(context);
        assertTrue(sepolia, sepolia.contains("\"envelopeDomain\":{\"name\":\"Oak Chain\",\"version\":\"1\","
            + "\"chainId\":11155111,\"salt\":\"0x" + TestEnvelopes.GENESIS_DIGEST + "\"}"));

        assertFalse("no domain before genesis", config(context(new MemoryNodeStore())).contains("envelopeDomain"));
        assertFalse(config(new ServerContext(mock(FileStore.class), mock(NodeStore.class), Paths.get("/tmp/store"),
            "http://localhost:8090")).contains("envelopeDomain"));
    }

    private static String config(ServerContext context) throws Exception {
        StringWriter body = new StringWriter();
        new BlockchainConfigApiHandler(context).handle(response(body));
        return body.toString();
    }

    private void withSepolia() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "sepolia");
        config.set(BlockchainConfigTuningConfig.class, "rpc.url", "https://rpc.example.invalid");
        config.set(BlockchainConfigTuningConfig.class, "contract.address", "0x1111111111111111111111111111111111111112");
        BlockchainConfig.reset();
    }

    private HttpServletResponse write(HttpServletRequest request, StringWriter body) throws Exception {
        HttpServletResponse response = response(body);
        new WriteProposalHandler(context).handleProposeWrite(request, response);
        return response;
    }

    private HttpServletResponse delete(HttpServletRequest request, StringWriter body) throws Exception {
        HttpServletResponse response = response(body);
        new DeleteProposalHandler(context).handleDeleteProposal(request, response);
        return response;
    }

    private static HttpServletRequest writeRequest(OakEnvelope envelope, String signature, String message) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("walletAddress")).thenReturn(envelope.wallet());
        when(request.getParameter("signature")).thenReturn(signature);
        when(request.getParameter("message")).thenReturn(message);
        when(request.getParameter("ethereumTxHash")).thenReturn(TX_HASH);
        when(request.getParameter("envelopeVersion")).thenReturn("1");
        when(request.getParameter("organization")).thenReturn(envelope.organization());
        when(request.getParameter("contentType")).thenReturn(envelope.contentType());
        when(request.getParameter("createdAt")).thenReturn(Long.toString(envelope.createdAt()));
        when(request.getParameter("deadline")).thenReturn(Long.toString(envelope.deadline()));
        when(request.getParameter("salt")).thenReturn(envelope.salt());
        return request;
    }

    private static HttpServletRequest multipartRequest(OakEnvelope envelope, String signature, byte[] binary)
            throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getContentType()).thenReturn("multipart/form-data; boundary=test");
        List<Part> parts = new ArrayList<>(Arrays.asList(
            field("walletAddress", envelope.wallet()), field("signature", signature), field("message", MESSAGE),
            field("ethereumTxHash", TX_HASH), field("envelopeVersion", "1"),
            field("organization", envelope.organization()), field("contentType", envelope.contentType()),
            field("mimeType", envelope.mimeType()), field("createdAt", Long.toString(envelope.createdAt())),
            field("deadline", Long.toString(envelope.deadline())), field("salt", envelope.salt())));
        Part file = mock(Part.class);
        when(file.getName()).thenReturn("binary");
        when(file.getSubmittedFileName()).thenReturn("image.png");
        when(file.getContentType()).thenReturn("application/octet-stream");
        when(file.getSize()).thenReturn((long) binary.length);
        when(file.getInputStream()).thenAnswer(invocation -> new ByteArrayInputStream(binary));
        parts.add(file);
        when(request.getParts()).thenReturn(parts);
        return request;
    }

    private static Part field(String name, String value) throws Exception {
        Part part = mock(Part.class);
        when(part.getName()).thenReturn(name);
        when(part.getInputStream()).thenAnswer(
            invocation -> new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)));
        return part;
    }

    private static HttpServletRequest legacyWriteRequest() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("walletAddress")).thenReturn(WALLET);
        when(request.getParameter("signature")).thenReturn(TestSigner.sign(MESSAGE, TestEnvelopes.SIGNER));
        when(request.getParameter("message")).thenReturn(MESSAGE);
        when(request.getParameter("ethereumTxHash")).thenReturn(TX_HASH);
        when(request.getParameter("proposalId")).thenReturn(TestSigner.proposalId("legacy"));
        return request;
    }

    private static HttpServletRequest deleteRequest(OakEnvelope envelope, String signature) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("walletAddress")).thenReturn(envelope.wallet());
        when(request.getParameter("signature")).thenReturn(signature);
        when(request.getParameter("contentPath")).thenReturn(envelope.contentPath());
        when(request.getParameter("ethereumTxHash")).thenReturn(TX_HASH);
        when(request.getParameter("envelopeVersion")).thenReturn("1");
        when(request.getParameter("deadline")).thenReturn(Long.toString(envelope.deadline()));
        when(request.getParameter("salt")).thenReturn(envelope.salt());
        return request;
    }

    private static String contentPath() {
        return "/oak-chain/7e/5f/45/" + WALLET + "/acme/content/page-1-0badc0de";
    }

    private ServerContext context(MemoryNodeStore store) {
        ServerContext context = new ServerContext(mock(FileStore.class), store, Paths.get("/tmp/store"),
            "http://localhost:8090");
        AeronConsensusEngine engine = mock(AeronConsensusEngine.class);
        when(engine.isClusterHealthy()).thenReturn(true);
        when(engine.isLeader()).thenReturn(true);
        when(engine.getCurrentLeader()).thenReturn("http://localhost:8090");
        context.aeronConsensusEngine = engine;
        ClientRegistration registration = new ClientRegistration("client-1", "http://author", WALLET);
        context.registeredClients.put(WALLET, registration);
        context.registeredClients.put("client-1", registration);
        queue = mock(ProposalQueueManagerOptimized.class);
        context.proposalQueueManager = queue;
        return context;
    }

    private static HttpServletResponse response(StringWriter body) throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        return response;
    }

    private static byte[] bytes(int length, int seed) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) (i * 31 + seed);
        }
        return bytes;
    }
}

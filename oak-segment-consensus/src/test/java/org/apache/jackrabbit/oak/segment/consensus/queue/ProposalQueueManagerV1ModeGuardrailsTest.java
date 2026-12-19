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
package org.apache.jackrabbit.oak.segment.consensus.queue;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.eth.BeaconChainClient;
import org.apache.jackrabbit.oak.segment.consensus.economics.ValidatorEarningsTracker;
import org.apache.jackrabbit.oak.segment.consensus.evm.EvmBridge;
import org.apache.jackrabbit.oak.segment.consensus.evm.PaymentProof;
import org.apache.jackrabbit.oak.segment.consensus.queue.QueueTestSupport.NoopRaftAppendCallback;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.security.TestEnvelopes;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.junit.Rule;
import org.junit.Test;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Sign;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.apache.jackrabbit.oak.segment.consensus.queue.QueueTestSupport.waitForCondition;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ProposalQueueManagerV1ModeGuardrailsTest {

    private static final String CONTRACT = "0x1111111111111111111111111111111111111111";
    private static final String WALLET = "0x1234567890abcdef1234567890abcdef12345678";
    private static final String WALLET_ROOT = "/oak-chain/12/34/56/" + WALLET;

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void testVerifierRejectsNonMockProposalIdThatIsNotBytes32() throws Exception {
        String proposalId = "123e4567-e89b-12d3-a456-426614174000";
        EvmBridge evmBridge = runChainBackedVerification(proposalId, null, queueManager -> {
            write(proposalId, "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "page-1").run(queueManager);
            assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
        });
        verifyNoInteractions(evmBridge);
    }

    @Test
    public void testVerifierRejectsMismatchedDeclaredTransactionHashInChainBackedMode() throws Exception {
        String proposalId = "0x1111111111111111111111111111111111111111111111111111111111111111";
        String declaredTxHash = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String confirmedTxHash = "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        assertChainBackedRejection(proposalId,
            new PaymentProof(confirmedTxHash, 123L, WALLET, CONTRACT, proposalId, "1",
                ValidatorEarningsTracker.PaymentTier.STANDARD, PaymentProof.ProposalKind.WRITE,
                PaymentProof.PaymentToken.UNKNOWN, 0, 12),
            write(proposalId, declaredTxHash, "page-2"),
            "does not match declared ethereumTxHash");
    }

    @Test
    public void testVerifierRejectsDeleteWhenProofKindIsWriteInChainBackedMode() throws Exception {
        String proposalId = "0x2222222222222222222222222222222222222222222222222222222222222222";
        String declaredTxHash = "0xcccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
        assertChainBackedRejection(proposalId,
            proof(declaredTxHash, WALLET, CONTRACT, proposalId, "1", PaymentProof.ProposalKind.WRITE),
            queueManager -> queueManager.queueDeleteProposal(proposalId, declaredTxHash, WALLET,
                WALLET_ROOT + "/content/page-delete", "", ValidatorEarningsTracker.PaymentTier.STANDARD),
            "proposal kind does not match");
    }

    @Test
    public void testVerifierRejectsValidatorHostedBinaryWriteWithoutCapabilityInChainBackedMode() throws Exception {
        String proposalId = "0x3333333333333333333333333333333333333333333333333333333333333333";
        String declaredTxHash = "0xdddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
        assertChainBackedRejection(proposalId,
            proof(declaredTxHash, WALLET, CONTRACT, proposalId, "1", PaymentProof.ProposalKind.WRITE),
            queueManager -> queueManager.queueProposal(proposalId, declaredTxHash, WALLET,
                WALLET_ROOT + "/content/page-binary", "page", "message", "",
                ValidatorEarningsTracker.PaymentTier.STANDARD, "blob-1", "application/octet-stream"),
            "CAPABILITY_VALIDATOR_HOSTED_BINARY");
    }

    @Test
    public void testVerifierRejectsPaymentToWrongContractInChainBackedMode() throws Exception {
        String proposalId = "0x4444444444444444444444444444444444444444444444444444444444444444";
        String declaredTxHash = "0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
        assertChainBackedRejection(proposalId,
            proof(declaredTxHash, WALLET, "0x2222222222222222222222222222222222222222", proposalId, "1",
                PaymentProof.ProposalKind.WRITE),
            write(proposalId, declaredTxHash, "page-contract"),
            "Payment to wrong contract");
    }

    @Test
    public void testVerifierRejectsProofFromDifferentWalletInChainBackedMode() throws Exception {
        String proposalId = "0x5555555555555555555555555555555555555555555555555555555555555555";
        String declaredTxHash = "0xffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        assertChainBackedRejection(proposalId,
            proof(declaredTxHash, "0x9999999999999999999999999999999999999999", CONTRACT, proposalId, "1",
                PaymentProof.ProposalKind.WRITE),
            write(proposalId, declaredTxHash, "page-wallet"),
            "does not match proposal wallet");
    }

    @Test
    public void testVerifierRejectsNonPositivePaymentAmountInChainBackedMode() throws Exception {
        String proposalId = "0x6666666666666666666666666666666666666666666666666666666666666666";
        String declaredTxHash = "0x1212121212121212121212121212121212121212121212121212121212121212";
        assertChainBackedRejection(proposalId,
            proof(declaredTxHash, WALLET, CONTRACT, proposalId, "0", PaymentProof.ProposalKind.WRITE),
            write(proposalId, declaredTxHash, "page-amount-zero"),
            "Insufficient payment amount");
    }

    @Test
    public void testVerifierRejectsInvalidPaymentAmountFormatInChainBackedMode() throws Exception {
        String proposalId = "0x7777777777777777777777777777777777777777777777777777777777777777";
        String declaredTxHash = "0x3434343434343434343434343434343434343434343434343434343434343434";
        assertChainBackedRejection(proposalId,
            proof(declaredTxHash, WALLET, CONTRACT, proposalId, "not-a-number", PaymentProof.ProposalKind.WRITE),
            write(proposalId, declaredTxHash, "page-amount-bad"),
            "Invalid payment amount format");
    }

    @Test
    public void testVerifierRejectsWhenFullSignatureVerificationUnavailableInChainBackedMode() throws Exception {
        String proposalId = "0x8888888888888888888888888888888888888888888888888888888888888888";
        String declaredTxHash = "0x5656565656565656565656565656565656565656565656565656565656565656";
        withForcedSignatureVerifierUnavailable("simulated verifier outage", () ->
            assertChainBackedRejection(proposalId,
                proof(declaredTxHash, WALLET, CONTRACT, proposalId, "1", PaymentProof.ProposalKind.WRITE),
                queueManager -> queueManager.queueProposal(proposalId, declaredTxHash, WALLET,
                    WALLET_ROOT + "/content/page-signature-unavailable", "page", "message", "0x" + "1".repeat(130),
                    ValidatorEarningsTracker.PaymentTier.STANDARD),
                "Full Ethereum signature verification unavailable", "simulated verifier outage"));
    }

    @Test
    public void testVerifierAcceptsLegacyDeleteSignedOverContentPath() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999991";
        String contentPath = shardPath("content/page-delete-signed");
        assertSignatureCheckpointPasses("mock", proposalId, PaymentProof.ProposalKind.DELETE, queueManager ->
            queueManager.queueDeleteProposal(proposalId, SIGNED_TX_HASH, signerWallet(), contentPath,
                personalSign(contentPath), ValidatorEarningsTracker.PaymentTier.STANDARD));
    }

    @Test
    public void testVerifierRejectsLegacyDeleteSignedOverEmptyMessage() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999992";
        String contentPath = shardPath("content/page-delete-empty");
        assertSignatureCheckpointRejects("mock", proposalId, PaymentProof.ProposalKind.DELETE, queueManager ->
            queueManager.queueDeleteProposal(proposalId, SIGNED_TX_HASH, signerWallet(), contentPath,
                personalSign(""), ValidatorEarningsTracker.PaymentTier.STANDARD));
    }

    @Test
    public void testVerifierRejectsLegacyDeleteSignedOverDifferentPath() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999993";
        String contentPath = shardPath("content/page-delete-target");
        assertSignatureCheckpointRejects("mock", proposalId, PaymentProof.ProposalKind.DELETE, queueManager ->
            queueManager.queueDeleteProposal(proposalId, SIGNED_TX_HASH, signerWallet(), contentPath,
                personalSign(shardPath("content/page-delete-other")), ValidatorEarningsTracker.PaymentTier.STANDARD));
    }

    @Test
    public void testVerifierAcceptsLegacyWriteSignedOverMessage() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999994";
        assertSignatureCheckpointPasses("mock", proposalId, PaymentProof.ProposalKind.WRITE, queueManager ->
            queueManager.queueProposal(proposalId, SIGNED_TX_HASH, signerWallet(), shardPath("content/page-write-signed"),
                "page", "signed message", personalSign("signed message"),
                ValidatorEarningsTracker.PaymentTier.STANDARD));
    }

    @Test
    public void mockModeVerifierAcceptsWriteSignedOverMessage() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999995";
        assertSignatureCheckpointPasses("mock", proposalId, PaymentProof.ProposalKind.WRITE, queueManager ->
            queueManager.queueProposal(proposalId, SIGNED_TX_HASH, signerWallet(), shardPath("content/page-mock-signed"),
                "page", "signed message", personalSign("signed message"),
                ValidatorEarningsTracker.PaymentTier.STANDARD));
    }

    /** Mock simulates only the payment: the verifier checks the signature as the chain-backed modes do. */
    @Test
    public void mockModeVerifierRejectsWriteSignedOverAnotherMessage() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999996";
        assertSignatureCheckpointRejects("mock", proposalId, PaymentProof.ProposalKind.WRITE, queueManager ->
            queueManager.queueProposal(proposalId, SIGNED_TX_HASH, signerWallet(), shardPath("content/page-mock-forged"),
                "page", "signed message", personalSign("another message"),
                ValidatorEarningsTracker.PaymentTier.STANDARD));
    }

    @Test
    public void mockModeVerifierRejectsProposalIdThatIsNotBytes32() throws Exception {
        String proposalId = "123e4567-e89b-12d3-a456-426614174001";
        EvmBridge evmBridge = runVerification("mock", proposalId, null, queueManager -> {
            write(proposalId, "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "page-mock-id").run(queueManager);
            assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
        });
        verifyNoInteractions(evmBridge);
    }

    /** A queued legacy proposal (e.g. restored after an upgrade) is refused, never replicated as "legacy". */
    @Test
    public void chainBackedVerifierRejectsALegacyProposal() throws Exception {
        String proposalId = "0x9999999999999999999999999999999999999999999999999999999999999997";
        runVerification("sepolia", proposalId, signedProof(proposalId, PaymentProof.ProposalKind.WRITE), queueManager -> {
            queueManager.queueProposal(proposalId, SIGNED_TX_HASH, signerWallet(), shardPath("content/page-legacy"),
                "page", "signed message", personalSign("signed message"), ValidatorEarningsTracker.PaymentTier.STANDARD);
            assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
            assertTrue(queueManager.getProposalStatus(proposalId).getRejectionReason()
                .contains("Admission requires a signed envelope"));
        });
    }

    @Test
    public void chainBackedVerifierAcceptsAnEnvelopeSignedInItsDomain() throws Exception {
        OakEnvelope envelope = signerEnvelope("signed message");
        String digest = envelope.digest(OakEnvelope.Domain.of(BlockchainConfig.Mode.SEPOLIA, TestEnvelopes.GENESIS_DIGEST));
        runVerification("sepolia", digest, signedProof(digest, PaymentProof.ProposalKind.WRITE), queueManager -> {
            queueManager.setCommittedRootSupplier(TestEnvelopes.storeWithGenesis()::getRoot);
            queueManager.queueEnvelopeWrite(digest, SIGNED_TX_HASH, signerWallet(), envelope.writePath(envelope.contentType(), digest),
                "signed message", TestEnvelopes.signDigest(digest, Credentials.create(SIGNER_PRIVATE_KEY)), null, "",
                envelope);
            assertTrue(waitForCondition(() -> verifierSuccessCount(queueManager) == 1L, 5_000L, 25L));
            assertEquals(0L, rejectedCount(queueManager));
        });
    }

    @Test
    public void verifierRejectsAnEnvelopeWhoseMessageOrSignatureOrGenesisDoesNotHold() throws Exception {
        OakEnvelope envelope = signerEnvelope("signed message");
        String digest = envelope.digest(TestEnvelopes.mockDomain());
        String signature = TestEnvelopes.signDigest(digest, Credentials.create(SIGNER_PRIVATE_KEY));
        String[][] cases = {
            {"another message", signature, "genesis", "does not match the envelope's messageHash"},
            {"signed message", personalSign(digest), "genesis", "Envelope signature verification failed"},
            {"signed message", signature, "none", "before genesis"}};
        for (String[] c : cases) {
            runVerification("mock", digest, signedProof(digest, PaymentProof.ProposalKind.WRITE), queueManager -> {
                queueManager.setCommittedRootSupplier("genesis".equals(c[2])
                    ? TestEnvelopes.storeWithGenesis()::getRoot : () -> null);
                queueManager.queueEnvelopeWrite(digest, SIGNED_TX_HASH, signerWallet(), envelope.writePath(envelope.contentType(), digest),
                    c[0], c[1], null, "", envelope);
                assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
                assertTrue(queueManager.getProposalStatus(digest).getRejectionReason(),
                    queueManager.getProposalStatus(digest).getRejectionReason().contains(c[3]));
            });
        }
    }

    @Test
    public void verifierAcceptsAnEnvelopeDeleteAndRejectsOneUnderAnotherProposalId() throws Exception {
        OakEnvelope envelope = OakEnvelope.delete(signerWallet(), "", shardPath("content/page-1-0badc0de"),
            TestEnvelopes.DEADLINE, TestEnvelopes.SALT);
        String digest = envelope.digest(TestEnvelopes.mockDomain());
        String signature = TestEnvelopes.signDigest(digest, Credentials.create(SIGNER_PRIVATE_KEY));
        runVerification("mock", digest, signedProof(digest, PaymentProof.ProposalKind.DELETE), queueManager -> {
            queueManager.setCommittedRootSupplier(TestEnvelopes.storeWithGenesis()::getRoot);
            queueManager.queueEnvelopeDelete(digest, SIGNED_TX_HASH, signerWallet(), envelope.contentPath(),
                signature, envelope);
            assertTrue(waitForCondition(() -> verifierSuccessCount(queueManager) == 1L, 5_000L, 25L));
        });
        String other = "0x9999999999999999999999999999999999999999999999999999999999999998";
        runVerification("mock", other, signedProof(other, PaymentProof.ProposalKind.DELETE), queueManager -> {
            queueManager.setCommittedRootSupplier(TestEnvelopes.storeWithGenesis()::getRoot);
            queueManager.queueEnvelopeDelete(other, SIGNED_TX_HASH, signerWallet(), envelope.contentPath(),
                signature, envelope);
            assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
            assertTrue(queueManager.getProposalStatus(other).getRejectionReason().contains("not the envelope digest"));
        });
    }

    private static OakEnvelope signerEnvelope(String message) {
        return OakEnvelope.write(signerWallet(), "", "", "page", OakEnvelope.messageHash(message),
            OakEnvelope.NO_BINARY, 0L, "", TestEnvelopes.CREATED_AT, TestEnvelopes.DEADLINE, TestEnvelopes.SALT);
    }

    private static final String SIGNER_PRIVATE_KEY = "4c0883a6910395bda8e1ab1b5f9f1cc0aa1f4b3f8718abf3483c796f9649b7fd";
    private static final String SIGNED_TX_HASH = "0x7878787878787878787878787878787878787878787878787878787878787878";

    private static PaymentProof signedProof(String proposalId, PaymentProof.ProposalKind kind) {
        return proof(SIGNED_TX_HASH, signerWallet(), CONTRACT, proposalId, "1", kind);
    }

    private static String signerWallet() {
        return Credentials.create(SIGNER_PRIVATE_KEY).getAddress();
    }

    private static String shardPath(String relativePath) {
        return WalletPathUtil.getShardRoot(signerWallet()) + "/" + relativePath;
    }

    private static String personalSign(String message) {
        Sign.SignatureData signatureData = Sign.signPrefixedMessage(
            message.getBytes(StandardCharsets.UTF_8),
            Credentials.create(SIGNER_PRIVATE_KEY).getEcKeyPair()
        );
        StringBuilder builder = new StringBuilder("0x");
        for (byte[] part : new byte[][] {signatureData.getR(), signatureData.getS(), signatureData.getV()}) {
            for (byte b : part) {
                builder.append(String.format("%02x", b & 0xff));
            }
        }
        return builder.toString();
    }

    private void assertSignatureCheckpointPasses(String proposalId, PaymentProof.ProposalKind kind,
                                                        QueueAction enqueue) throws Exception {
        assertSignatureCheckpointPasses("sepolia", proposalId, kind, enqueue);
    }

    private void assertSignatureCheckpointPasses(String mode, String proposalId, PaymentProof.ProposalKind kind,
                                                        QueueAction enqueue) throws Exception {
        runVerification(mode, proposalId, signedProof(proposalId, kind), queueManager -> {
            enqueue.run(queueManager);
            assertTrue(waitForCondition(() -> verifierSuccessCount(queueManager) == 1L, 5_000L, 25L));
            assertEquals(0L, rejectedCount(queueManager));
        });
    }

    private void assertSignatureCheckpointRejects(String proposalId, PaymentProof.ProposalKind kind,
                                                         QueueAction enqueue) throws Exception {
        assertSignatureCheckpointRejects("sepolia", proposalId, kind, enqueue);
    }

    private void assertSignatureCheckpointRejects(String mode, String proposalId, PaymentProof.ProposalKind kind,
                                                         QueueAction enqueue) throws Exception {
        runVerification(mode, proposalId, signedProof(proposalId, kind), queueManager -> {
            enqueue.run(queueManager);
            assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
            ProposalStatus status = queueManager.getProposalStatus(proposalId);
            assertNotNull(status);
            assertEquals(ProposalState.REJECTED, status.getState());
            assertTrue(status.getRejectionReason().contains("Cryptographic signature verification failed"));
            assertEquals(0L, verifierSuccessCount(queueManager));
        });
    }

    /** Runs {@code scenario} against a started chain-backed (sepolia) queue whose bridge returns {@code proof}. */
    private EvmBridge runChainBackedVerification(String proposalId, PaymentProof proof,
                                                        QueueAction scenario) throws Exception {
        return runVerification("sepolia", proposalId, proof, scenario);
    }

    /** Runs {@code scenario} against a started queue in {@code mode} whose bridge returns {@code proof}. */
    private EvmBridge runVerification(String mode, String proposalId, PaymentProof proof,
                                             QueueAction scenario) throws Exception {
        config.set(BlockchainConfigTuningConfig.class, "mode", mode);

        EvmBridge evmBridge = mock(EvmBridge.class);
        when(evmBridge.getContractAddress()).thenReturn(CONTRACT);
        if (proof != null) {
            when(evmBridge.verifyPayment(proposalId)).thenReturn(proof);
        }

        BeaconChainClient beaconClient = mock(BeaconChainClient.class);
        when(beaconClient.getCachedCurrentEpoch()).thenReturn(10L);
        when(beaconClient.getCachedFinalizedEpoch()).thenReturn(8L);

        ProposalQueueManagerOptimized queueManager = new ProposalQueueManagerOptimized(
            evmBridge,
            new NoopRaftAppendCallback(),
            new BackpressureManager(),
            beaconClient
        );
        queueManager.start();
        try {
            scenario.run(queueManager);
        } finally {
            queueManager.stop();
        }
        return evmBridge;
    }

    /** Queues one proposal against {@code proof} and asserts it is rejected for every given reason fragment. */
    private void assertChainBackedRejection(String proposalId, PaymentProof proof, QueueAction enqueue,
                                                   String... reasonFragments) throws Exception {
        runChainBackedVerification(proposalId, proof, queueManager -> {
            enqueue.run(queueManager);
            assertTrue(waitForCondition(() -> rejectedCount(queueManager) == 1L, 5_000L, 25L));
            assertEquals(1L, rejectedCount(queueManager));
            ProposalStatus status = queueManager.getProposalStatus(proposalId);
            assertNotNull(status);
            assertEquals(ProposalState.REJECTED, status.getState());
            for (String fragment : reasonFragments) {
                assertTrue(status.getRejectionReason(), status.getRejectionReason().contains(fragment));
            }
        });
    }

    private static PaymentProof proof(String txHash, String from, String contract, String proposalId, String amount,
                                      PaymentProof.ProposalKind kind) {
        return new PaymentProof(txHash, 123L, from, contract, proposalId, amount,
            ValidatorEarningsTracker.PaymentTier.STANDARD, kind, PaymentProof.PaymentToken.ETH, 0, 12);
    }

    private static QueueAction write(String proposalId, String txHash, String leaf) {
        return queueManager -> queueManager.queueProposal(proposalId, txHash, WALLET, WALLET_ROOT + "/content/" + leaf,
            "page", "message", "", ValidatorEarningsTracker.PaymentTier.STANDARD);
    }

    private static long verifierSuccessCount(ProposalQueueManagerOptimized queueManager) {
        Object value = queueManager.getQueueStats().get("verifierSuccessCount");
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    @FunctionalInterface
    private interface QueueAction {
        void run(ProposalQueueManagerOptimized queueManager) throws Exception;
    }

    private static long rejectedCount(ProposalQueueManagerOptimized queueManager) {
        Map<String, Object> stats = queueManager.getQueueStats();
        Object value = stats.get("totalRejectedCount");
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static void withForcedSignatureVerifierUnavailable(String reason, ThrowingRunnable runnable)
            throws Exception {
        boolean originalAvailable = readVerifierAvailability();
        String originalReason = readVerifierReason();
        setVerifierAvailability(false);
        setVerifierReason(reason);
        try {
            runnable.run();
        } finally {
            setVerifierAvailability(originalAvailable);
            setVerifierReason(originalReason);
        }
    }

    private static boolean readVerifierAvailability() throws Exception {
        Field field = org.apache.jackrabbit.oak.segment.consensus.security.EthereumSignatureVerifier.class
            .getDeclaredField("bouncyCastleAvailable");
        field.setAccessible(true);
        return field.getBoolean(null);
    }

    private static void setVerifierAvailability(boolean available) throws Exception {
        Field field = org.apache.jackrabbit.oak.segment.consensus.security.EthereumSignatureVerifier.class
            .getDeclaredField("bouncyCastleAvailable");
        field.setAccessible(true);
        field.setBoolean(null, available);
    }

    private static String readVerifierReason() throws Exception {
        Field field = org.apache.jackrabbit.oak.segment.consensus.security.EthereumSignatureVerifier.class
            .getDeclaredField("availabilityReason");
        field.setAccessible(true);
        return (String) field.get(null);
    }

    private static void setVerifierReason(String reason) throws Exception {
        Field field = org.apache.jackrabbit.oak.segment.consensus.security.EthereumSignatureVerifier.class
            .getDeclaredField("availabilityReason");
        field.setAccessible(true);
        field.set(null, reason);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}

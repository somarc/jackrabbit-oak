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
package org.apache.jackrabbit.oak.segment.consensus.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonParser;
import org.junit.Test;

/** Reproduces the golden vectors that ethers 6.15 computed for the four reference envelopes. */
public class OakEnvelopeTest {

    @Test
    public void reproducesEveryGoldenVector() throws IOException {
        Map<String, Object> vectors = vectors();
        List<?> cases = (List<?>) vectors.get("cases");
        assertEquals(4, cases.size());
        String signer = (String) ((Map<?, ?>) vectors.get("signer")).get("address");
        for (Object item : cases) {
            Map<?, ?> vector = (Map<?, ?>) item;
            String name = (String) vector.get("name");
            Map<?, ?> domainJson = (Map<?, ?>) vector.get("domain");
            OakEnvelope.Domain domain = new OakEnvelope.Domain((Long) domainJson.get("chainId"),
                (String) domainJson.get("salt"));
            OakEnvelope envelope = envelope(vector);

            assertEquals(name, vector.get("domainSeparator"), hex(domain.separator()));
            assertEquals(name, vector.get("structHash"), hex(envelope.structHash()));
            assertEquals(name, vector.get("digest"), envelope.digest(domain));
            assertEquals(name, vector.get("proposalId"), envelope.digest(domain));
            byte[] digest = HexFormat.of().parseHex(envelope.digest(domain).substring(2));
            String signature = (String) vector.get("signature");
            assertTrue(name, EthereumSignatureVerifier.verifyDigestSignature(digest, signature, signer));
            assertTrue(name, EthereumSignatureVerifier.verifyDigestSignature(digest, signature,
                (String) vector.get("recovered")));
            assertFalse(name, EthereumSignatureVerifier.verifyDigestSignature(digest, signature,
                "0x1234567890123456789012345678901234567890"));
            assertFalse("a typed-data signature is not a personal_sign of the digest",
                EthereumSignatureVerifier.verifySignature(envelope.digest(domain), signature, signer));
        }
    }

    @Test
    public void mockDomainHasNoChainIdAndChainModesUseTheirs() {
        OakEnvelope.Domain mock = OakEnvelope.Domain.of(BlockchainConfig.Mode.MOCK, TestEnvelopes.GENESIS_DIGEST);
        OakEnvelope.Domain sepolia = OakEnvelope.Domain.of(BlockchainConfig.Mode.SEPOLIA, TestEnvelopes.GENESIS_DIGEST);
        assertNull(mock.chainId());
        assertFalse(mock.toJson().containsKey("chainId"));
        assertEquals(11155111L, sepolia.toJson().get("chainId"));
        assertEquals("0x" + TestEnvelopes.GENESIS_DIGEST, sepolia.toJson().get("salt"));
        assertEquals("Oak Chain", sepolia.toJson().get("name"));
        assertEquals("1", sepolia.toJson().get("version"));
        OakEnvelope envelope = TestEnvelopes.textWrite("hello");
        assertNotEquals("a mock signature never verifies in a chain mode", envelope.digest(mock),
            envelope.digest(sepolia));
        assertNull(OakEnvelope.Domain.current(null));
        assertNull(OakEnvelope.Domain.current(new org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore().getRoot()));
    }

    @Test
    public void writePathIsDerivedFromSignedFields() {
        OakEnvelope envelope = TestEnvelopes.textWrite("hello");
        String id = "0x7233061A" + "00".repeat(28);
        assertEquals("/oak-chain/7e/5f/45/" + TestEnvelopes.WALLET.toLowerCase() + "/acme/content/page/page-"
            + TestEnvelopes.CREATED_AT + "-7233061a", envelope.writePath("page", id));
        OakEnvelope other = OakEnvelope.write(TestEnvelopes.WALLET, " 0x1234567890123456789012345678901234567890 ",
            "", "page", envelope.messageHash(), OakEnvelope.NO_BINARY, 0L, "", 1L, 2L, TestEnvelopes.SALT);
        assertEquals("/oak-chain/12/34/56/0x1234567890123456789012345678901234567890/content/pages/page-1-7233061a",
            other.writePath("pages", id));
    }

    @Test
    public void binaryIsCheckedAgainstStoredAndInlinedBlobIds() {
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        OakEnvelope envelope = TestEnvelopes.binaryWrite("m", bytes, "text/plain");
        String sha = envelope.binarySha256().substring(2);
        envelope.requireBinary(sha + "#3");
        envelope.requireBinary("0x616263#3");
        for (String wrong : new String[] {sha + "#4", "0x616264#3", sha, "", null, "0xzz#3", "#3"}) {
            assertThrows(String.valueOf(wrong), MutationRejectedException.class, () -> envelope.requireBinary(wrong));
        }
        OakEnvelope text = TestEnvelopes.textWrite("m");
        text.requireBinary(null);
        text.requireBinary("");
        assertThrows(MutationRejectedException.class, () -> text.requireBinary(sha + "#3"));
    }

    @Test
    public void malformedFieldsAreRefused() {
        String hash = OakEnvelope.messageHash("m");
        String zero = OakEnvelope.NO_BINARY;
        String salt = TestEnvelopes.SALT;
        String wallet = TestEnvelopes.WALLET;
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write("0x12", "", "", "page", hash, zero, 0, "", 1, 1, salt));
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write(wallet, "", "", "page/x", hash, zero, 0, "", 1, 1, salt));
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write(wallet, "", "", null, hash, zero, 0, "", 1, 1, salt));
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write(wallet, "", "bad org", "page", hash, zero, 0, "", 1, 1, salt));
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write(wallet, "", "", "page", "0x12", zero, 0, "", 1, 1, salt));
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write(wallet, "", "", "page", hash, zero, -1, "", 1, 1, salt));
        assertThrows(IllegalArgumentException.class,
            () -> OakEnvelope.write(wallet, "", "", "page", hash, zero, 0, "", 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> OakEnvelope.delete(wallet, "", "", 1, salt));
        assertThrows(IllegalArgumentException.class, () -> new OakEnvelope.Domain(null, "0x12"));
        for (String value : new String[] {null, "", "-1", "1.5", "0x10", "99999999999999999999", "9223372036854775808"}) {
            assertThrows(String.valueOf(value), IllegalArgumentException.class,
                () -> OakEnvelope.parseUint64(value, "deadline"));
        }
        assertEquals(Long.MAX_VALUE, OakEnvelope.parseUint64(" 9223372036854775807 ", "deadline"));
    }

    @Test
    public void equalEnvelopesAreEqual() {
        assertEquals(TestEnvelopes.textWrite("a"), TestEnvelopes.textWrite("a"));
        assertEquals(TestEnvelopes.textWrite("a").hashCode(), TestEnvelopes.textWrite("a").hashCode());
        assertNotEquals(TestEnvelopes.textWrite("a"), TestEnvelopes.textWrite("b"));
        assertNotEquals(TestEnvelopes.textWrite("a"), TestEnvelopes.delete("/p"));
        assertNotEquals(TestEnvelopes.textWrite("a"), "a");
    }

    private static OakEnvelope envelope(Map<?, ?> vector) {
        Map<?, ?> value = (Map<?, ?>) vector.get("value");
        String wallet = (String) value.get("wallet");
        String namespace = (String) value.get("namespace");
        long deadline = (Long) value.get("deadline");
        String salt = (String) value.get("salt");
        if ("OakDelete".equals(vector.get("primaryType"))) {
            return OakEnvelope.delete(wallet, namespace, (String) value.get("contentPath"), deadline, salt);
        }
        String messageHash = (String) value.get("messageHash");
        assertEquals("keccak256 of the UTF-8 message", messageHash,
            OakEnvelope.messageHash((String) vector.get("message")));
        return OakEnvelope.write(wallet, namespace, (String) value.get("organization"),
            (String) value.get("contentType"), messageHash, (String) value.get("binarySha256"),
            (Long) value.get("binarySize"), (String) value.get("mimeType"), (Long) value.get("createdAt"), deadline,
            salt);
    }

    private static Map<String, Object> vectors() throws IOException {
        try (InputStream in = OakEnvelopeTest.class.getResourceAsStream("oak-envelope-vectors.json")) {
            return JsonParser.parseObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static String hex(byte[] bytes) {
        return "0x" + HexFormat.of().formatHex(bytes);
    }
}

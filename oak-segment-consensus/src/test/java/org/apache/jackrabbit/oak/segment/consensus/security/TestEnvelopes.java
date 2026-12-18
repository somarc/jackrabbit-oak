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

import java.util.HexFormat;

import org.apache.jackrabbit.oak.api.CommitFailedException;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.segment.consensus.genesis.CanonicalGenesisContent;
import org.apache.jackrabbit.oak.spi.commit.CommitInfo;
import org.apache.jackrabbit.oak.spi.commit.EmptyHook;
import org.apache.jackrabbit.oak.spi.state.NodeBuilder;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Sign;

/** Signs admission envelopes the way {@code eth_signTypedData_v4} does, for a store with a fixture genesis. */
public final class TestEnvelopes {

    /** The genesis integrityDigest of the fixture cluster; the golden vectors use it as domain salt. */
    public static final String GENESIS_DIGEST = "2441fb048c5110cc576560f6a339676ab3b6e071662bcc310878ef0fbc9f60de";
    public static final Credentials SIGNER = TestSigner.wallet(0);
    public static final String WALLET = SIGNER.getAddress();
    /** A deadline far in the future (2100-01-01), in seconds. */
    public static final long DEADLINE = 4_102_444_800L;
    public static final long CREATED_AT = 1_797_552_581_159L;
    public static final String SALT = "0x" + "01".repeat(32);

    private TestEnvelopes() {
    }

    /** A store holding only the fixture genesis node with its integrityDigest. */
    public static MemoryNodeStore storeWithGenesis() {
        MemoryNodeStore store = new MemoryNodeStore();
        NodeBuilder root = store.getRoot().builder();
        NodeBuilder node = root;
        for (String name : CanonicalGenesisContent.getGenesisPath().substring(1).split("/")) {
            node = node.child(name);
        }
        node.setProperty("integrityDigest", GENESIS_DIGEST);
        try {
            store.merge(root, EmptyHook.INSTANCE, CommitInfo.EMPTY);
        } catch (CommitFailedException e) {
            throw new IllegalStateException(e);
        }
        return store;
    }

    public static OakEnvelope.Domain mockDomain() {
        return new OakEnvelope.Domain(null, "0x" + GENESIS_DIGEST);
    }

    public static OakEnvelope textWrite(String message) {
        return OakEnvelope.write(WALLET, "", "acme", "page", OakEnvelope.messageHash(message), OakEnvelope.NO_BINARY,
            0L, "", CREATED_AT, DEADLINE, SALT);
    }

    public static OakEnvelope binaryWrite(String message, byte[] binary, String mimeType) {
        return OakEnvelope.write(WALLET, "", "acme", "file", OakEnvelope.messageHash(message),
            OakEnvelope.sha256(binary), binary.length, mimeType, CREATED_AT, DEADLINE, SALT);
    }

    public static OakEnvelope delete(String contentPath) {
        return OakEnvelope.delete(WALLET, "", contentPath, DEADLINE, SALT);
    }

    /** The signer's signature over the envelope's digest in {@code domain}, as r‖s‖v hex. */
    public static String sign(OakEnvelope envelope, OakEnvelope.Domain domain) {
        return signDigest(envelope.digest(domain), SIGNER);
    }

    public static String signDigest(String digest, Credentials signer) {
        Sign.SignatureData sig = Sign.signMessage(HexFormat.of().parseHex(digest.substring(2)),
            signer.getEcKeyPair(), false);
        return "0x" + HexFormat.of().formatHex(sig.getR()) + HexFormat.of().formatHex(sig.getS())
            + HexFormat.of().formatHex(sig.getV());
    }
}

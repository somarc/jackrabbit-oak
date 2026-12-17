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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.web3j.crypto.Credentials;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Sign;

/** A fixed, public test key that signs the way wallets do (EIP-191 personal_sign, r‖s‖v). */
public final class TestSigner {

    private static final Credentials CREDENTIALS =
        Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318");

    public static final String ADDRESS = CREDENTIALS.getAddress();

    private TestSigner() {
    }

    public static String sign(String text) {
        return sign(text, CREDENTIALS);
    }

    /** Distinct deterministic wallets (private keys 1, 2, ...) for tests that need several signers. */
    public static Credentials wallet(int index) {
        return Credentials.create(ECKeyPair.create(BigInteger.valueOf(index + 1L)));
    }

    /** A 0x-prefixed 32-byte proposal id, the format every mode requires, derived from a readable name. */
    public static String proposalId(String name) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            return "0x" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sign(String text, Credentials signer) {
        Sign.SignatureData sig = Sign.signPrefixedMessage(text.getBytes(StandardCharsets.UTF_8),
            signer.getEcKeyPair());
        StringBuilder hex = new StringBuilder("0x");
        for (byte[] part : new byte[][] {sig.getR(), sig.getS(), sig.getV()}) {
            for (byte b : part) {
                hex.append(String.format("%02x", b & 0xff));
            }
        }
        return hex.toString();
    }
}

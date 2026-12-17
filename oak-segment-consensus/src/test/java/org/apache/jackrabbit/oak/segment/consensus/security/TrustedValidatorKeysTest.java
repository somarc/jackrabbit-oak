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

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TrustedValidatorKeysTest {

    @ClassRule
    public static final TemporaryFolder FOLDER = new TemporaryFolder();

    private static ValidatorPqIdentity first;
    private static ValidatorPqIdentity second;

    @BeforeClass
    public static void identities() throws Exception {
        first = ValidatorPqIdentity.createOrLoad(FOLDER.getRoot().toPath().resolve("first"), null);
        second = ValidatorPqIdentity.createOrLoad(FOLDER.getRoot().toPath().resolve("second"), null);
    }

    @Test
    public void parsesMembersAndFindsThemByFingerprint() throws Exception {
        Path file = FOLDER.getRoot().toPath().resolve("trusted.txt");
        Files.write(file, List.of("# cluster members", "", "validator-0 " + first.publicKeyBase64(),
            "  validator-1\t" + second.publicKeyBase64() + "  "), StandardCharsets.UTF_8);
        TrustedValidatorKeys keys = TrustedValidatorKeys.load(file);

        assertEquals(2, keys.size());
        TrustedValidatorKeys.Member member = keys.find(second.fingerprintBytes());
        assertEquals("validator-1", member.label());
        assertArrayEquals(second.publicKey(), member.publicKey());
        assertEquals(second.fingerprintHex(), member.fingerprintHex());
        assertNull(keys.find(new byte[ValidatorPqIdentity.FINGERPRINT_BYTES]));
        assertNull(keys.find(new byte[3]));
    }

    @Test
    public void rejectsEveryMalformedFile() {
        String key = first.publicKeyBase64();
        assertRejected("line 1 is not", "validator-0");
        assertRejected("line 1 is not", "validator-0 " + key + " extra");
        assertRejected("label must match", "bad/label " + key);
        assertRejected("not base64", "validator-0 not*base64");
        assertRejected("1952 bytes", "validator-0 " + Base64.getEncoder().encodeToString(new byte[32]));
        assertRejected("duplicate label", "validator-0 " + key, "validator-0 " + second.publicKeyBase64());
        assertRejected("already listed", "validator-0 " + key, "validator-1 " + key);
        assertRejected("no trusted keys", "# empty");
    }

    @Test
    public void loadNamesTheFile() throws Exception {
        Path file = FOLDER.getRoot().toPath().resolve("broken.txt");
        Files.write(file, List.of("nonsense"), StandardCharsets.UTF_8);
        try {
            TrustedValidatorKeys.load(file);
            fail();
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(file.toString()));
        }
    }

    private static void assertRejected(String message, String... lines) {
        try {
            TrustedValidatorKeys.parse(List.of(lines));
            fail("expected: " + message);
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }
}

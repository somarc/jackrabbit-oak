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

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ValidatorPqIdentityTest {

    private static final byte[] CONTEXT = "test-context".getBytes(StandardCharsets.US_ASCII);

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void plaintextIdentityReloadsTheSameKeyOwnerOnly() throws Exception {
        Path file = folder.getRoot().toPath().resolve("keys/identity.properties");
        ValidatorPqIdentity created = ValidatorPqIdentity.createOrLoad(file, null);
        ValidatorPqIdentity loaded = ValidatorPqIdentity.createOrLoad(file, null);

        assertEquals(ValidatorPqIdentity.PUBLIC_KEY_BYTES, created.publicKey().length);
        assertArrayEquals(created.publicKey(), loaded.publicKey());
        assertEquals(created.fingerprintHex(), loaded.fingerprintHex());
        assertEquals(created.fingerprintHex(), HexFormat.of().formatHex(ValidatorPqIdentity.fingerprint(created.publicKey())));
        assertEquals("plaintext", KeystoreCrypto.load(file).getProperty("format"));
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file));
        }
        try (var siblings = Files.list(file.getParent())) {
            assertEquals("no temporary file is left behind", 1, siblings.count());
        }
    }

    @Test
    public void encryptedIdentityNeedsItsPassphrase() throws Exception {
        Path file = folder.getRoot().toPath().resolve("identity.properties");
        ValidatorPqIdentity created = ValidatorPqIdentity.createOrLoad(file, "pq-pass");
        Properties props = KeystoreCrypto.load(file);
        assertEquals("encrypted-aes256-gcm-pbkdf2-v1", props.getProperty("format"));
        assertFalse(props.containsKey("seed"));
        assertEquals(String.valueOf(KeystoreCrypto.PBKDF2_ITERATIONS), props.getProperty(KeystoreCrypto.KDF_ITERATIONS));

        assertEquals(created.fingerprintHex(), ValidatorPqIdentity.load(file, "pq-pass").fingerprintHex());
        assertLoadFails(file, null, "no passphrase");
        assertLoadFails(file, "", "no passphrase");
        assertLoadFails(file, "wrong", "Wrong passphrase");
    }

    @Test
    public void signaturesAreBoundToKeyContextAndMessage() throws Exception {
        ValidatorPqIdentity identity = ValidatorPqIdentity.createOrLoad(folder.getRoot().toPath().resolve("a"), null);
        ValidatorPqIdentity other = ValidatorPqIdentity.createOrLoad(folder.getRoot().toPath().resolve("b"), null);
        byte[] message = "challenge".getBytes(StandardCharsets.US_ASCII);
        byte[] signature = identity.sign(CONTEXT, message);

        assertEquals(ValidatorPqIdentity.SIGNATURE_BYTES, signature.length);
        assertTrue(ValidatorPqIdentity.verify(identity.publicKey(), CONTEXT, message, signature));
        assertFalse(ValidatorPqIdentity.verify(other.publicKey(), CONTEXT, message, signature));
        assertFalse(ValidatorPqIdentity.verify(identity.publicKey(), "other".getBytes(StandardCharsets.US_ASCII),
            message, signature));
        assertFalse(ValidatorPqIdentity.verify(identity.publicKey(), CONTEXT, "challengf".getBytes(StandardCharsets.US_ASCII),
            signature));
        assertFalse(ValidatorPqIdentity.verify(new byte[10], CONTEXT, message, signature));
        assertFalse(ValidatorPqIdentity.verify(identity.publicKey(), CONTEXT, message, new byte[10]));
        assertNotEquals(identity.fingerprintHex(), other.fingerprintHex());
    }

    @Test
    public void corruptedIdentitiesAreRefused() throws Exception {
        Path file = folder.getRoot().toPath().resolve("identity.properties");
        ValidatorPqIdentity.createOrLoad(file, null);
        Properties original = KeystoreCrypto.load(file);
        String otherKey = ValidatorPqIdentity.createOrLoad(folder.getRoot().toPath().resolve("other"), null).publicKeyBase64();

        assertCorrupted(file, original, "algorithm", "ML-DSA-44", "Not an ML-DSA-65");
        assertCorrupted(file, original, "publicKey", otherKey, "does not match its seed");
        assertCorrupted(file, original, "seed", Base64.getEncoder().encodeToString(new byte[31]), "32 bytes");
        assertCorrupted(file, original, "seed", null, "missing seed");
        assertCorrupted(file, original, "publicKey", null, "does not match its seed");
    }

    @Test
    public void mainPrintsTheTrustedKeysLine() throws Exception {
        Path file = folder.getRoot().toPath().resolve("cli.properties");
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            ValidatorPqIdentity.main(new String[] {file.toString(), "validator-7"});
            ValidatorPqIdentity.main(new String[] {file.toString()});
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        ValidatorPqIdentity identity = ValidatorPqIdentity.load(file, null);
        List<String> lines = Stream.of(captured.toString(StandardCharsets.UTF_8).split("\\R"))
            .filter(line -> line.matches("[A-Za-z0-9._-]+ [A-Za-z0-9+/=]+"))
            .collect(Collectors.toList());
        assertEquals(2, lines.size());
        assertEquals("validator-7 " + identity.publicKeyBase64(), lines.get(0));
        assertEquals(identity.fingerprintHex().substring(0, 16) + " " + identity.publicKeyBase64(), lines.get(1));
        assertEquals(1, TrustedValidatorKeys.parse(lines.subList(0, 1)).size());
    }

    @Test(expected = IllegalArgumentException.class)
    public void mainRefusesAnUnusableLabel() throws Exception {
        PrintStream err = System.err;
        try {
            System.setErr(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            ValidatorPqIdentity.main(new String[] {folder.getRoot().toPath().resolve("x").toString(), "bad label"});
        } finally {
            System.setErr(err);
        }
    }

    private static void assertCorrupted(Path file, Properties original, String key, String value, String message)
            throws Exception {
        Properties props = new Properties();
        props.putAll(original);
        if (value == null) {
            props.remove(key);
        } else {
            props.setProperty(key, value);
        }
        KeystoreCrypto.store(file, props, "test");
        assertLoadFails(file, null, message);
    }

    private static void assertLoadFails(Path file, String passphrase, String message) throws Exception {
        try {
            ValidatorPqIdentity.load(file, passphrase);
            fail("expected: " + message);
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }
}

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

import org.apache.jackrabbit.oak.segment.consensus.config.NodeRuntimeTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Properties;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class KeystoreCryptoTest {

    private static final byte[] SECRET = "validator secret key bytes".getBytes(StandardCharsets.UTF_8);

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void sealsWithTheCurrentIterationCountAndOpens() throws Exception {
        Properties props = new Properties();
        KeystoreCrypto.seal(props, "secret", SECRET, "pass".toCharArray());
        assertEquals("600000", props.getProperty(KeystoreCrypto.KDF_ITERATIONS));
        assertArrayEquals(SECRET, KeystoreCrypto.open(props, "secret", "pass".toCharArray()));
    }

    @Test
    public void opensFilesSealedWithTheLegacyCount() throws Exception {
        Properties withCount = legacySealed(new Properties(), "secret", SECRET, "pass", true);
        assertArrayEquals(SECRET, KeystoreCrypto.open(withCount, "secret", "pass".toCharArray()));
        Properties withoutCount = legacySealed(new Properties(), "secret", SECRET, "pass", false);
        assertArrayEquals(SECRET, KeystoreCrypto.open(withoutCount, "secret", "pass".toCharArray()));
    }

    @Test
    public void refusesBadFields() throws Exception {
        Properties props = new Properties();
        KeystoreCrypto.seal(props, "secret", SECRET, "pass".toCharArray());
        assertOpenFails(props, "wrong", "Wrong passphrase");
        for (String count : new String[] {"1000", "99999999", "many"}) {
            Properties tampered = new Properties();
            tampered.putAll(props);
            tampered.setProperty(KeystoreCrypto.KDF_ITERATIONS, count);
            assertOpenFails(tampered, "pass", KeystoreCrypto.KDF_ITERATIONS + " must be between");
        }
        props.remove(KeystoreCrypto.GCM_IV);
        assertOpenFails(props, "pass", "missing");
    }

    @Test
    public void storeReplacesAtomicallyAndOwnerOnly() throws Exception {
        Path file = folder.getRoot().toPath().resolve("nested/key.properties");
        Properties first = new Properties();
        first.setProperty("v", "1");
        KeystoreCrypto.store(file, first, "first");
        Properties second = new Properties();
        second.setProperty("v", "2");
        KeystoreCrypto.store(file, second, "second");

        assertEquals("2", KeystoreCrypto.load(file).getProperty("v"));
        try (var entries = Files.list(file.getParent())) {
            assertEquals(1, entries.count());
        }
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file));
        }
    }

    @Test
    public void passphraseComesFromTheConfiguration() {
        assertNull(KeystoreCrypto.resolvePassphrase());

        config.set(NodeRuntimeTuningConfig.class, "wallet.passphrase", "from-config");

        assertEquals("from-config", KeystoreCrypto.resolvePassphrase());
    }

    /** Sealed exactly as the wallet did before the count was honoured on read. */
    static Properties legacySealed(Properties props, String property, byte[] secret, String passphrase,
                                   boolean storeCount) throws Exception {
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        salt[0] = 1;
        iv[0] = 2;
        PBEKeySpec spec = new PBEKeySpec(passphrase.toCharArray(), salt, KeystoreCrypto.LEGACY_PBKDF2_ITERATIONS, 256);
        SecretKeySpec key = new SecretKeySpec(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        props.setProperty(KeystoreCrypto.KDF_SALT, HexFormat.of().formatHex(salt));
        props.setProperty(KeystoreCrypto.GCM_IV, HexFormat.of().formatHex(iv));
        if (storeCount) {
            props.setProperty(KeystoreCrypto.KDF_ITERATIONS, String.valueOf(KeystoreCrypto.LEGACY_PBKDF2_ITERATIONS));
        } else {
            props.remove(KeystoreCrypto.KDF_ITERATIONS);
        }
        props.setProperty(property, HexFormat.of().formatHex(cipher.doFinal(secret)));
        return props;
    }

    private static void assertOpenFails(Properties props, String passphrase, String message) throws Exception {
        try {
            KeystoreCrypto.open(props, "secret", passphrase.toCharArray());
            fail("expected: " + message);
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }
}

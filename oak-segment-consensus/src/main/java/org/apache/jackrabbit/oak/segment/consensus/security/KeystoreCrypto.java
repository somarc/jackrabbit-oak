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
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Properties;

/**
 * Passphrase sealing and owner-only atomic storage shared by the validator key files: AES-256-GCM under a
 * PBKDF2-HMAC-SHA256 key. The iteration count is stored with each file and honoured on read, so raising the
 * default never locks out an existing keystore.
 */
final class KeystoreCrypto {

    static final String PASSPHRASE_ENV = "VALIDATOR_WALLET_PASSPHRASE";

    /** OWASP's current minimum for PBKDF2-HMAC-SHA256; applies to files written from now on. */
    static final int PBKDF2_ITERATIONS = 600_000;
    /** The count every encrypted keystore used before it was stored per file. */
    static final int LEGACY_PBKDF2_ITERATIONS = 310_000;
    private static final int MAX_PBKDF2_ITERATIONS = 10_000_000;

    static final String KDF_SALT = "kdfSalt";
    static final String GCM_IV = "gcmIv";
    static final String KDF_ITERATIONS = "kdfIterations";

    private static final int SALT_BYTES = 16;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int AES_KEY_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    private KeystoreCrypto() {
    }

    /** The configured {@code wallet.passphrase}, or null when it is empty. */
    static String resolvePassphrase() {
        String passphrase = ValidatorConfiguration.current().get(NodeRuntimeTuningConfig.class).wallet_passphrase();
        return passphrase.isEmpty() ? null : passphrase;
    }

    /** Encrypts {@code plaintext} into {@code ciphertextProperty} with a fresh salt and IV. */
    static void seal(Properties props, String ciphertextProperty, byte[] plaintext, char[] passphrase)
            throws GeneralSecurityException {
        byte[] salt = new byte[SALT_BYTES];
        byte[] iv = new byte[GCM_IV_BYTES];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, PBKDF2_ITERATIONS), new GCMParameterSpec(GCM_TAG_BITS, iv));
        props.setProperty(KDF_SALT, HexFormat.of().formatHex(salt));
        props.setProperty(GCM_IV, HexFormat.of().formatHex(iv));
        props.setProperty(KDF_ITERATIONS, String.valueOf(PBKDF2_ITERATIONS));
        props.setProperty(ciphertextProperty, HexFormat.of().formatHex(cipher.doFinal(plaintext)));
    }

    /**
     * Decrypts {@code ciphertextProperty} with the file's own salt, IV and iteration count.
     *
     * @throws IllegalStateException if a field is missing or malformed, or the passphrase is wrong
     */
    static byte[] open(Properties props, String ciphertextProperty, char[] passphrase) throws GeneralSecurityException {
        String saltHex = props.getProperty(KDF_SALT);
        String ivHex = props.getProperty(GCM_IV);
        String encryptedHex = props.getProperty(ciphertextProperty);
        if (saltHex == null || ivHex == null || encryptedHex == null) {
            throw new IllegalStateException(
                "Corrupted encrypted keystore: missing " + KDF_SALT + ", " + GCM_IV + ", or " + ciphertextProperty);
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, HexFormat.of().parseHex(saltHex), iterations(props)),
            new GCMParameterSpec(GCM_TAG_BITS, HexFormat.of().parseHex(ivHex)));
        try {
            return cipher.doFinal(HexFormat.of().parseHex(encryptedHex));
        } catch (AEADBadTagException e) {
            throw new IllegalStateException("Wrong passphrase or corrupted keystore: AES-GCM authentication failed", e);
        }
    }

    static Properties load(Path file) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        }
        return props;
    }

    /**
     * Replaces {@code file} atomically: a crash leaves the old or the new file, never a truncated one. The
     * temporary file is created owner-only, so the key is never readable by others, even briefly.
     */
    static void store(Path file, Properties props, String comment) throws IOException {
        Path target = file.toAbsolutePath();
        Path dir = target.getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, target.getFileName() + ".", ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
                props.store(out, comment);
                out.getFD().sync();
            }
            ownerOnly(tmp);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static int iterations(Properties props) {
        String value = props.getProperty(KDF_ITERATIONS);
        if (value == null) {
            return LEGACY_PBKDF2_ITERATIONS;
        }
        try {
            int iterations = Integer.parseInt(value.trim());
            if (iterations >= LEGACY_PBKDF2_ITERATIONS && iterations <= MAX_PBKDF2_ITERATIONS) {
                return iterations;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalStateException("Corrupted encrypted keystore: " + KDF_ITERATIONS + " must be between "
            + LEGACY_PBKDF2_ITERATIONS + " and " + MAX_PBKDF2_ITERATIONS);
    }

    private static SecretKey deriveKey(char[] passphrase, byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, iterations, AES_KEY_BITS);
        try {
            return new SecretKeySpec(
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }

    private static void ownerOnly(Path file) {
        File f = file.toFile();
        f.setReadable(false, false);
        f.setReadable(true, true);
        f.setWritable(false, false);
        f.setWritable(true, true);
    }
}

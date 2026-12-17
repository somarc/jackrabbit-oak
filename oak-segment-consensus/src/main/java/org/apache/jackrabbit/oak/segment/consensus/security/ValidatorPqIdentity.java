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

import org.bouncycastle.crypto.CryptoException;
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator;
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithContext;
import org.bouncycastle.crypto.signers.MLDSASigner;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Properties;

/**
 * A validator's post-quantum identity: an ML-DSA-65 (FIPS 204) key pair, kept as its 32-byte seed in a file
 * sealed like the wallet keystore (encrypted when {@code VALIDATOR_WALLET_PASSPHRASE} is set). Members know each
 * other by the SHA-256 fingerprint of the encoded public key.
 *
 * <p>Run {@code java -cp oak-segment-consensus.jar } this class {@code <identity-file> [label]} to create the
 * identity if it is missing; the last line it prints is the member's line for the trusted keys file (log lines
 * may precede it, so take it with {@code tail -n 1}).</p>
 */
public final class ValidatorPqIdentity {

    private static final Logger log = LoggerFactory.getLogger(ValidatorPqIdentity.class);

    public static final String ALGORITHM = "ML-DSA-65";
    public static final int PUBLIC_KEY_BYTES = 1952;
    public static final int SIGNATURE_BYTES = 3309;
    public static final int FINGERPRINT_BYTES = 32;

    private static final MLDSAParameters PARAMETERS = MLDSAParameters.ml_dsa_65;
    private static final int SEED_BYTES = 32;
    private static final String ALGORITHM_PROPERTY = "algorithm";
    private static final String FORMAT_PROPERTY = "format";
    private static final String FORMAT_ENCRYPTED = "encrypted-aes256-gcm-pbkdf2-v1";
    private static final String FORMAT_PLAINTEXT = "plaintext";
    private static final String PUBLIC_KEY_PROPERTY = "publicKey";
    private static final String SEED_PROPERTY = "seed";
    private static final String ENCRYPTED_SEED_PROPERTY = "encryptedSeed";

    private final MLDSAPrivateKeyParameters privateKey;
    private final byte[] publicKey;
    private final byte[] fingerprint;

    private ValidatorPqIdentity(MLDSAPrivateKeyParameters privateKey) {
        this.privateKey = privateKey;
        this.publicKey = privateKey.getPublicKey();
        this.fingerprint = fingerprint(publicKey);
    }

    /** Loads the identity with the configured keystore passphrase. */
    @NotNull
    public static ValidatorPqIdentity load(@NotNull Path file) throws IOException, GeneralSecurityException {
        return load(file, KeystoreCrypto.resolvePassphrase());
    }

    /**
     * @throws IllegalStateException if the file is not a consistent ML-DSA-65 identity or the passphrase does not fit
     */
    @NotNull
    public static ValidatorPqIdentity load(@NotNull Path file, @Nullable String passphrase)
            throws IOException, GeneralSecurityException {
        Properties props = KeystoreCrypto.load(file);
        if (!ALGORITHM.equals(props.getProperty(ALGORITHM_PROPERTY))) {
            throw new IllegalStateException("Not an " + ALGORITHM + " validator identity: " + file);
        }
        byte[] seed;
        if (FORMAT_ENCRYPTED.equals(props.getProperty(FORMAT_PROPERTY))) {
            if (passphrase == null || passphrase.isEmpty()) {
                throw new IllegalStateException("Validator identity " + file + " is encrypted but no passphrase is set "
                    + "(wallet.passphrase)");
            }
            seed = KeystoreCrypto.open(props, ENCRYPTED_SEED_PROPERTY, passphrase.toCharArray());
        } else {
            String seedText = props.getProperty(SEED_PROPERTY);
            if (seedText == null) {
                throw new IllegalStateException("Corrupted validator identity: missing " + SEED_PROPERTY + ": " + file);
            }
            seed = Base64.getDecoder().decode(seedText);
        }
        if (seed.length != SEED_BYTES) {
            throw new IllegalStateException("Corrupted validator identity: seed must be " + SEED_BYTES + " bytes: " + file);
        }
        ValidatorPqIdentity identity = new ValidatorPqIdentity(new MLDSAPrivateKeyParameters(PARAMETERS, seed));
        Arrays.fill(seed, (byte) 0);
        String storedPublicKey = props.getProperty(PUBLIC_KEY_PROPERTY);
        if (storedPublicKey == null || !Arrays.equals(Base64.getDecoder().decode(storedPublicKey), identity.publicKey)) {
            throw new IllegalStateException("Corrupted validator identity: public key does not match its seed: " + file);
        }
        return identity;
    }

    /** Loads the identity, or creates and stores a new one if {@code file} does not exist. */
    @NotNull
    public static ValidatorPqIdentity createOrLoad(@NotNull Path file, @Nullable String passphrase)
            throws IOException, GeneralSecurityException {
        if (Files.exists(file)) {
            return load(file, passphrase);
        }
        MLDSAKeyPairGenerator generator = new MLDSAKeyPairGenerator();
        generator.init(new MLDSAKeyGenerationParameters(new SecureRandom(), PARAMETERS));
        ValidatorPqIdentity identity = new ValidatorPqIdentity(
            (MLDSAPrivateKeyParameters) generator.generateKeyPair().getPrivate());

        Properties props = new Properties();
        props.setProperty(ALGORITHM_PROPERTY, ALGORITHM);
        props.setProperty(PUBLIC_KEY_PROPERTY, identity.publicKeyBase64());
        props.setProperty("fingerprint", identity.fingerprintHex());
        props.setProperty("createdAt", String.valueOf(System.currentTimeMillis()));
        byte[] seed = identity.privateKey.getSeed();
        try {
            if (passphrase != null && !passphrase.isEmpty()) {
                KeystoreCrypto.seal(props, ENCRYPTED_SEED_PROPERTY, seed, passphrase.toCharArray());
                props.setProperty(FORMAT_PROPERTY, FORMAT_ENCRYPTED);
            } else {
                props.setProperty(SEED_PROPERTY, Base64.getEncoder().encodeToString(seed));
                props.setProperty(FORMAT_PROPERTY, FORMAT_PLAINTEXT);
                log.warn("Validator PQ identity {} stored WITHOUT passphrase encryption; set wallet.passphrase to encrypt it",
                    file);
            }
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
        KeystoreCrypto.store(file, props, "Validator " + ALGORITHM + " identity - KEEP SECURE!");
        log.info("Created validator {} identity {} (fingerprint {})", ALGORITHM, file, identity.fingerprintHex());
        return identity;
    }

    /** Signs {@code message} under the FIPS 204 context string {@code context}. */
    @NotNull
    public byte[] sign(@NotNull byte[] context, @NotNull byte[] message) {
        MLDSASigner signer = new MLDSASigner();
        signer.init(true, new ParametersWithContext(privateKey, context));
        signer.update(message, 0, message.length);
        try {
            return signer.generateSignature();
        } catch (CryptoException e) {
            throw new IllegalStateException(ALGORITHM + " signing failed", e);
        }
    }

    /** Whether {@code signature} is an ML-DSA-65 signature of {@code message} under {@code context} by {@code publicKey}. */
    public static boolean verify(@NotNull byte[] publicKey, @NotNull byte[] context, @NotNull byte[] message,
                                 @NotNull byte[] signature) {
        if (publicKey.length != PUBLIC_KEY_BYTES || signature.length != SIGNATURE_BYTES) {
            return false;
        }
        MLDSASigner verifier = new MLDSASigner();
        verifier.init(false, new ParametersWithContext(new MLDSAPublicKeyParameters(PARAMETERS, publicKey), context));
        verifier.update(message, 0, message.length);
        return verifier.verifySignature(signature);
    }

    /** SHA-256 of the encoded public key. */
    @NotNull
    public static byte[] fingerprint(@NotNull byte[] publicKey) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(publicKey);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @NotNull
    public byte[] publicKey() {
        return publicKey.clone();
    }

    @NotNull
    public byte[] fingerprintBytes() {
        return fingerprint.clone();
    }

    @NotNull
    public String fingerprintHex() {
        return HexFormat.of().formatHex(fingerprint);
    }

    @NotNull
    public String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(publicKey);
    }

    /** Creates the identity if missing; prints {@code <label> <base64 public key>} last, for the trusted keys file. */
    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2) {
            System.err.println("Usage: ValidatorPqIdentity <identity-file> [label]");
            System.exit(2);
        }
        if (args.length == 2) {
            TrustedValidatorKeys.checkLabel(args[1]);
        }
        // A command-line tool without the validator's configuration: it reads the variable the configuration refers to.
        ValidatorPqIdentity identity = createOrLoad(Paths.get(args[0]), System.getenv(KeystoreCrypto.PASSPHRASE_ENV));
        String label = args.length == 2 ? args[1] : identity.fingerprintHex().substring(0, 16);
        System.err.println("fingerprint " + identity.fingerprintHex());
        System.out.println(label + " " + identity.publicKeyBase64());
    }
}

/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.jackrabbit.oak.segment.consensus.security;

import org.apache.jackrabbit.oak.segment.consensus.config.NodeRuntimeTuningConfig;
import org.bouncycastle.jce.interfaces.ECPublicKey;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.crypto.Hash;

import java.io.File;
import java.io.IOException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Properties;

/**
 * Real Ethereum wallet for validator identity and cryptographic signing.
 *
 * Uses secp256k1 elliptic curve (Ethereum standard) for:
 * - Validator identity (wallet address derived from public key)
 * - Leadership claim signing
 * - Consensus message authentication
 *
 * Key storage modes:
 * - Encrypted (recommended): AES-256-GCM with PBKDF2WithHmacSHA256 key derivation (600,000
 *   iterations for new files; each file's stored count is honoured). Enable by setting
 *   {@code wallet.passphrase} of {@link NodeRuntimeTuningConfig}, for example to
 *   {@code $[env:VALIDATOR_WALLET_PASSPHRASE]}, before starting the validator.
 *   Existing plaintext keystores are auto-migrated to encrypted format on first load with a
 *   passphrase set.
 * - Plaintext (dev/test only): private key stored as hex. A warning is logged at startup.
 *
 * Key rotation procedure:
 *   1. Call {@link #rotatePassphrase(String)} with the new passphrase. The private key is
 *      unchanged; only the key-encryption key (KEK) is re-derived and the ciphertext is
 *      re-written atomically.
 *   2. Update the configured passphrase before the next node
 *      restart. The in-memory wallet object already uses the new passphrase.
 *   3. Verify the next startup succeeds before discarding the old passphrase.
 *
 * HSM integration path (v2, not implemented):
 *   Replace PBKDF2-derived KEK with an HSM-managed symmetric key. The AES-GCM ciphertext
 *   envelope in the keystore file is the correct abstraction boundary — swap
 *   {@code deriveKey()} for an HSM key-unwrap call (e.g., PKCS#11 via the SunPKCS11
 *   provider, or a cloud KMS SDK such as AWS KMS GenerateDataKey). The keystore file format
 *   and all downstream code are unchanged; only the key material provider differs.
 *
 * Lifecycle:
 * 1. On first start: Generate new key pair → save to disk
 * 2. On subsequent starts: Load existing key pair from disk
 * 3. Wallet address becomes the validator's permanent identity
 */
public class EthereumWallet {
    private static final Logger log = LoggerFactory.getLogger(EthereumWallet.class);

    private static final String BC_PROVIDER = "BC";
    private static final String KEYSTORE_WALLET_ADDRESS_PROPERTY = "walletAddress";
    private static final String KEYSTORE_WALLET_DERIVATION_PROPERTY = "walletAddressDerivation";
    private static final String KEYSTORE_WALLET_DERIVATION_ETHEREUM_KECCAK =
        "ethereum-keccak256-secp256k1";

    // Encryption-at-rest property keys and format identifiers
    private static final String WALLET_FORMAT_PROPERTY = "walletFormat";
    private static final String WALLET_FORMAT_ENCRYPTED = "encrypted-aes256-gcm-pbkdf2-v1";
    private static final String WALLET_FORMAT_PLAINTEXT = "plaintext";
    private static final String ENCRYPTED_PRIVATE_KEY_PROPERTY = "encryptedPrivateKey";

    private final File keystoreFile;
    private final KeyPair keyPair;
    private final String walletAddress;
    private final String publicKeyHex;
    // Non-final to support passphrase rotation without reloading the wallet
    private char[] passphrase;

    /**
     * Create or load an Ethereum wallet from the specified keystore file.
     * The passphrase is {@code wallet.passphrase} of {@link NodeRuntimeTuningConfig}.
     *
     * @param keystorePath Path to the keystore file (e.g., /var/oak-chain/validator-keystore.properties)
     * @throws Exception if key generation or loading fails
     */
    public EthereumWallet(String keystorePath) throws Exception {
        this(keystorePath, KeystoreCrypto.resolvePassphrase());
    }

    /**
     * Create or load with an explicit passphrase (package-private for testing).
     * Pass null or empty string to disable encryption.
     */
    EthereumWallet(String keystorePath, String passphraseStr) throws Exception {
        this.keystoreFile = new File(keystorePath);
        this.passphrase = (passphraseStr != null && !passphraseStr.isEmpty())
            ? passphraseStr.toCharArray() : null;

        if (keystoreFile.exists()) {
            log.info("🔑 Loading existing Ethereum wallet from {}", keystorePath);
            this.keyPair = loadKeyPair();
        } else {
            log.info("🔑 Generating NEW Ethereum wallet (no existing keystore)");
            this.keyPair = generateKeyPair();
            persistKeyPair(this.keyPair, this.passphrase);
        }

        this.walletAddress = deriveWalletAddress(keyPair.getPublic());
        if (keystoreFile.exists()) {
            validateStoredWalletMetadata(this.walletAddress);
        }
        this.publicKeyHex = "0x" + HexFormat.of().formatHex(keyPair.getPublic().getEncoded());

        log.info("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
        log.info("💎 ETHEREUM WALLET LOADED");
        log.info("   Address: {}", walletAddress);
        log.info("   Public Key: {}...", publicKeyHex.substring(0, Math.min(32, publicKeyHex.length())));
        log.info("   Keystore: {}", keystoreFile.getAbsolutePath());
        log.info("   Encrypted: {}", this.passphrase != null);
        log.info("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
    }

    /**
     * Re-encrypt the stored private key with a new passphrase.
     *
     * The private key itself is unchanged; only the key-encryption key (KEK) is
     * re-derived and the ciphertext is rewritten. After rotation, update the configured
     * {@code wallet.passphrase} before the next node restart.
     *
     * @param newPassphraseStr the new passphrase; must not be null or empty
     * @throws IllegalArgumentException if newPassphraseStr is null or empty
     * @throws Exception if re-encryption or file write fails
     */
    public void rotatePassphrase(String newPassphraseStr) throws Exception {
        if (newPassphraseStr == null || newPassphraseStr.isEmpty()) {
            throw new IllegalArgumentException("New passphrase must not be empty");
        }
        char[] newPassphrase = newPassphraseStr.toCharArray();
        persistKeyPair(this.keyPair, newPassphrase);
        if (this.passphrase != null) {
            Arrays.fill(this.passphrase, '\0');
        }
        this.passphrase = newPassphrase;
        log.info("🔐 Passphrase rotated; keystore re-encrypted with new key-encryption key");
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Key generation and persistence
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    private KeyPair generateKeyPair() throws Exception {
        ensureBouncyCastleProvider();
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("EC", BC_PROVIDER);
        ECGenParameterSpec ecSpec = new ECGenParameterSpec("secp256k1");
        keyGen.initialize(ecSpec, new SecureRandom());
        KeyPair kp = keyGen.generateKeyPair();
        log.info("✅ Generated new secp256k1 key pair (provider={})", BC_PROVIDER);
        return kp;
    }

    private void ensureBouncyCastleProvider() {
        if (Security.getProvider(BC_PROVIDER) != null) {
            return;
        }
        try {
            Security.addProvider(new BouncyCastleProvider());
            log.info("✅ Bouncy Castle provider registered (provider={})", BC_PROVIDER);
        } catch (Throwable t) {
            throw new IllegalStateException(
                "Bouncy Castle provider unavailable; cannot create Ethereum secp256k1 wallets", t);
        }
    }

    /**
     * Write a key pair to the keystore file using the given passphrase.
     * If activePassphrase is null, the private key is stored in plaintext.
     */
    private void persistKeyPair(KeyPair kp, char[] activePassphrase) throws Exception {
        Properties props = new Properties();
        props.setProperty("algorithm", kp.getPrivate().getAlgorithm());
        props.setProperty("format", kp.getPrivate().getFormat());
        props.setProperty("publicKey", HexFormat.of().formatHex(kp.getPublic().getEncoded()));
        props.setProperty("createdAt", String.valueOf(System.currentTimeMillis()));

        String address = deriveWalletAddress(kp.getPublic());
        props.setProperty(KEYSTORE_WALLET_ADDRESS_PROPERTY, address);
        props.setProperty(KEYSTORE_WALLET_DERIVATION_PROPERTY, KEYSTORE_WALLET_DERIVATION_ETHEREUM_KECCAK);

        if (activePassphrase != null) {
            KeystoreCrypto.seal(props, ENCRYPTED_PRIVATE_KEY_PROPERTY, kp.getPrivate().getEncoded(), activePassphrase);
            props.setProperty(WALLET_FORMAT_PROPERTY, WALLET_FORMAT_ENCRYPTED);
        } else {
            props.setProperty(WALLET_FORMAT_PROPERTY, WALLET_FORMAT_PLAINTEXT);
            props.setProperty("privateKey", HexFormat.of().formatHex(kp.getPrivate().getEncoded()));
            log.warn("🔓 Keystore stored WITHOUT passphrase encryption. " +
                "Set wallet.passphrase, for example to $[env:VALIDATOR_WALLET_PASSPHRASE], to enable encryption at rest.");
        }

        storeKeystoreProperties(props);
        log.info("✅ Keystore saved to {}", keystoreFile.getAbsolutePath());
        log.info("🔑 Validator wallet address: {}", address);
        log.warn("🔐 IMPORTANT: Back up this file! Loss = permanent validator identity loss");
    }

    /**
     * Load the key pair from disk, auto-migrating plaintext to encrypted if passphrase is set.
     */
    private KeyPair loadKeyPair() throws Exception {
        Properties props = loadKeystoreProperties();
        String walletFormat = props.getProperty(WALLET_FORMAT_PROPERTY, WALLET_FORMAT_PLAINTEXT);
        boolean isEncrypted = WALLET_FORMAT_ENCRYPTED.equals(walletFormat);

        byte[] privateKeyBytes;
        if (isEncrypted) {
            if (this.passphrase == null) {
                throw new IllegalStateException(
                    "Keystore is encrypted but no passphrase provided. " +
                    "Set wallet.passphrase, for example to $[env:VALIDATOR_WALLET_PASSPHRASE].");
            }
            privateKeyBytes = KeystoreCrypto.open(props, ENCRYPTED_PRIVATE_KEY_PROPERTY, this.passphrase);
        } else {
            String privateKeyHex = props.getProperty("privateKey");
            if (privateKeyHex == null) {
                throw new IllegalStateException("Corrupted keystore: missing privateKey");
            }
            privateKeyBytes = HexFormat.of().parseHex(privateKeyHex);
        }

        String publicKeyHexProp = props.getProperty("publicKey");
        if (publicKeyHexProp == null) {
            throw new IllegalStateException("Corrupted keystore: missing publicKey");
        }

        ensureBouncyCastleProvider();
        KeyFactory keyFactory = KeyFactory.getInstance("EC", BC_PROVIDER);
        PrivateKey privateKey = keyFactory.generatePrivate(
            new java.security.spec.PKCS8EncodedKeySpec(privateKeyBytes));
        PublicKey publicKey = keyFactory.generatePublic(
            new java.security.spec.X509EncodedKeySpec(HexFormat.of().parseHex(publicKeyHexProp)));
        KeyPair kp = new KeyPair(publicKey, privateKey);

        if (!isEncrypted && this.passphrase != null) {
            log.info("🔐 Migrating plaintext keystore to encrypted format");
            persistKeyPair(kp, this.passphrase);
        }

        log.info("✅ Loaded existing key pair from keystore");
        return kp;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Ethereum Address Derivation
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * Derive Ethereum wallet address from public key.
     *
     * Ethereum standard:
     * 1. Get uncompressed public key (65 bytes: 0x04 + x + y)
     * 2. Keccak256 hash of the 64-byte key body (strip 0x04 prefix)
     * 3. Take last 20 bytes
     * 4. Add 0x prefix
     */
    private String deriveWalletAddress(PublicKey publicKey) throws Exception {
        try {
            ensureBouncyCastleProvider();
            if (!(publicKey instanceof ECPublicKey)) {
                throw new IllegalStateException(
                    "Expected Bouncy Castle secp256k1 public key but got " + publicKey.getClass().getName());
            }

            byte[] uncompressedPublicKey = ((ECPublicKey) publicKey).getQ().normalize().getEncoded(false);
            if (uncompressedPublicKey.length != 65 || uncompressedPublicKey[0] != 0x04) {
                throw new IllegalStateException(
                    "Expected uncompressed secp256k1 public key (65 bytes, 0x04 prefix)");
            }

            byte[] hash = Hash.sha3(Arrays.copyOfRange(uncompressedPublicKey, 1, uncompressedPublicKey.length));
            byte[] addressBytes = Arrays.copyOfRange(hash, hash.length - 20, hash.length);
            return "0x" + HexFormat.of().formatHex(addressBytes);
        } catch (Exception e) {
            log.error("Failed to derive Ethereum wallet address", e);
            throw e;
        }
    }

    private void validateStoredWalletMetadata(String derivedAddress) throws Exception {
        Properties props = loadKeystoreProperties();
        String storedWalletAddress = props.getProperty(KEYSTORE_WALLET_ADDRESS_PROPERTY);
        if (storedWalletAddress != null && !storedWalletAddress.equalsIgnoreCase(derivedAddress)) {
            throw new IllegalStateException(
                "Legacy validator keystore walletAddress detected. Stored walletAddress="
                    + storedWalletAddress + " but derived Ethereum address=" + derivedAddress
                    + ". Regenerate or migrate the keystore before starting.");
        }

        String storedDerivation = props.getProperty(KEYSTORE_WALLET_DERIVATION_PROPERTY);
        if (!KEYSTORE_WALLET_DERIVATION_ETHEREUM_KECCAK.equals(storedDerivation)
            || storedWalletAddress == null) {
            props.setProperty(KEYSTORE_WALLET_ADDRESS_PROPERTY, derivedAddress);
            props.setProperty(KEYSTORE_WALLET_DERIVATION_PROPERTY, KEYSTORE_WALLET_DERIVATION_ETHEREUM_KECCAK);
            storeKeystoreProperties(props);
        }
    }

    private Properties loadKeystoreProperties() throws IOException {
        return KeystoreCrypto.load(keystoreFile.toPath());
    }

    private void storeKeystoreProperties(Properties props) throws IOException {
        KeystoreCrypto.store(keystoreFile.toPath(), props,
            "Ethereum Validator Wallet - KEEP SECURE! This file identifies this validator.");
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    // Getters
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public String getWalletAddress() {
        return walletAddress;
    }

    public String getPublicKeyHex() {
        return publicKeyHex;
    }

    public PrivateKey getPrivateKey() {
        return keyPair.getPrivate();
    }
}

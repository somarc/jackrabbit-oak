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

import org.apache.jackrabbit.oak.api.PropertyState;
import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;
import org.apache.jackrabbit.oak.segment.consensus.genesis.CanonicalGenesisContent;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.web3j.crypto.Hash;

import java.io.ByteArrayOutputStream;
import java.io.Serializable;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The signed admission envelope (EIP-712, version 1) of a write ({@code OakWrite}) or delete ({@code OakDelete}).
 * Its digest is the proposal id; the wallet signs the digest with {@code eth_signTypedData_v4}. The domain is
 * {@code "Oak Chain"}, version {@code "1"}, the payment mode's chain id (absent in mock) and the cluster's genesis
 * {@code integrityDigest} as salt.
 */
public final class OakEnvelope implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final int VERSION = 1;
    public static final String ADMISSION_ENVELOPE = "envelope-v1";
    public static final String ADMISSION_LEGACY = "legacy";
    public static final String NO_BINARY = "0x" + "00".repeat(32);

    static final String WRITE_TYPE = "OakWrite(address wallet,string namespace,string organization,"
        + "string contentType,bytes32 messageHash,bytes32 binarySha256,uint64 binarySize,string mimeType,"
        + "uint64 createdAt,uint64 deadline,bytes32 salt)";
    static final String DELETE_TYPE = "OakDelete(address wallet,string namespace,string contentPath,uint64 deadline,"
        + "bytes32 salt)";

    private static final Pattern ADDRESS = Pattern.compile("(?i)^0x[0-9a-f]{40}$");
    private static final Pattern BYTES32 = Pattern.compile("(?i)^0x[0-9a-f]{64}$");
    private static final Pattern UINT64 = Pattern.compile("^[0-9]{1,19}$");

    public enum Kind { WRITE, DELETE }

    private final Kind kind;
    private final String wallet;
    private final String namespace;
    private final String organization;
    private final String contentType;
    private final String messageHash;
    private final String binarySha256;
    private final long binarySize;
    private final String mimeType;
    private final long createdAt;
    private final String contentPath;
    private final long deadline;
    private final String salt;

    private OakEnvelope(Kind kind, String wallet, String namespace, String organization, String contentType,
                        String messageHash, String binarySha256, long binarySize, String mimeType, long createdAt,
                        String contentPath, long deadline, String salt) {
        this.kind = kind;
        this.wallet = address(wallet, "wallet");
        this.namespace = namespace != null ? namespace : "";
        this.organization = organization != null ? organization : "";
        this.contentType = contentType;
        this.messageHash = messageHash;
        this.binarySha256 = binarySha256;
        this.binarySize = unsigned(binarySize, "binarySize");
        this.mimeType = mimeType != null ? mimeType : "";
        this.createdAt = unsigned(createdAt, "createdAt");
        this.contentPath = contentPath;
        this.deadline = unsigned(deadline, "deadline");
        this.salt = bytes32(salt, "salt");
        if (kind == Kind.WRITE) {
            bytes32(messageHash, "messageHash");
            bytes32(binarySha256, "binarySha256");
            String contentTypeError = WalletPathUtil.validateContentType(contentType);
            if (contentTypeError != null) {
                throw new IllegalArgumentException(contentTypeError);
            }
            String orgError = WalletPathUtil.validateOrganization(this.organization);
            if (orgError != null) {
                throw new IllegalArgumentException(orgError);
            }
        } else if (contentPath == null || contentPath.isEmpty()) {
            throw new IllegalArgumentException("contentPath is required");
        }
    }

    public static OakEnvelope write(String wallet, String namespace, String organization, String contentType,
                                    String messageHash, String binarySha256, long binarySize, String mimeType,
                                    long createdAt, long deadline, String salt) {
        return new OakEnvelope(Kind.WRITE, wallet, namespace, organization, contentType, lower(messageHash),
            lower(binarySha256), binarySize, mimeType, createdAt, null, deadline, lower(salt));
    }

    public static OakEnvelope delete(String wallet, String namespace, String contentPath, long deadline, String salt) {
        return new OakEnvelope(Kind.DELETE, wallet, namespace, null, null, null, null, 0L, null, 0L, contentPath,
            deadline, lower(salt));
    }

    /** A uint64 request or replicated field given as decimal text, at most {@link Long#MAX_VALUE}. */
    public static long parseUint64(String value, String field) {
        if (value == null || !UINT64.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException(field + " must be a non-negative decimal integer");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " is out of range");
        }
    }

    /** keccak256 of the UTF-8 message, as 0x-prefixed hex. */
    public static String messageHash(String message) {
        return hex(Hash.sha3((message != null ? message : "").getBytes(StandardCharsets.UTF_8)));
    }

    /** SHA-256 of the binary, as 0x-prefixed hex. */
    public static String sha256(byte[] bytes) {
        return hex(sha256Digest().digest(bytes));
    }

    public static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public Kind kind() {
        return kind;
    }

    public String wallet() {
        return wallet;
    }

    /** The namespace as signed: empty for the wallet's own. */
    public String namespace() {
        return namespace;
    }

    public String organization() {
        return organization;
    }

    public String contentType() {
        return contentType;
    }

    public String messageHash() {
        return messageHash;
    }

    public String binarySha256() {
        return binarySha256;
    }

    public long binarySize() {
        return binarySize;
    }

    public String mimeType() {
        return mimeType;
    }

    public long createdAt() {
        return createdAt;
    }

    public String contentPath() {
        return contentPath;
    }

    public long deadline() {
        return deadline;
    }

    public String salt() {
        return salt;
    }

    /** The namespace written into: the signed one, lower-cased, or the wallet's own when none was signed. */
    public String resolvedNamespace() {
        String trimmed = namespace.trim();
        return trimmed.isEmpty() ? wallet : trimmed.toLowerCase(Locale.ROOT);
    }

    /**
     * A write's path, derived from signed fields and genesis:
     * {@code <content root>/<collection>/<contentType>-<createdAt>-<id[2..10]>}, where {@code collection} is the
     * genesis shape's collection for the signed contentType.
     */
    public String writePath(String collection, String proposalId) {
        return WalletPathUtil.getContentPath(resolvedNamespace(), organization) + "/" + collection + "/" + contentType
            + "-" + createdAt + "-" + proposalId.substring(2, 10).toLowerCase(Locale.ROOT);
    }

    public byte[] structHash() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (kind == Kind.WRITE) {
            out.writeBytes(Hash.sha3(WRITE_TYPE.getBytes(StandardCharsets.UTF_8)));
            out.writeBytes(addressWord(wallet));
            out.writeBytes(stringWord(namespace));
            out.writeBytes(stringWord(organization));
            out.writeBytes(stringWord(contentType));
            out.writeBytes(parse(messageHash));
            out.writeBytes(parse(binarySha256));
            out.writeBytes(uintWord(binarySize));
            out.writeBytes(stringWord(mimeType));
            out.writeBytes(uintWord(createdAt));
        } else {
            out.writeBytes(Hash.sha3(DELETE_TYPE.getBytes(StandardCharsets.UTF_8)));
            out.writeBytes(addressWord(wallet));
            out.writeBytes(stringWord(namespace));
            out.writeBytes(stringWord(contentPath));
        }
        out.writeBytes(uintWord(deadline));
        out.writeBytes(parse(salt));
        return Hash.sha3(out.toByteArray());
    }

    /** {@code keccak256(0x1901 ‖ domainSeparator ‖ structHash)}: the proposal id, as 0x-prefixed hex. */
    public String digest(Domain domain) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x19);
        out.write(0x01);
        out.writeBytes(domain.separator());
        out.writeBytes(structHash());
        return hex(Hash.sha3(out.toByteArray()));
    }

    /**
     * Checks a replicated binary reference against the signed hash and size without reading the binary. Blob ids
     * are {@code <sha256 hex>#<length>}, or {@code 0x<content hex>#<length>} for content the data store inlines.
     *
     * @throws MutationRejectedException if {@code blobId} is not the signed binary
     */
    public void requireBinary(String blobId) {
        if (blobId == null || blobId.isEmpty()) {
            if (binarySize != 0 || !NO_BINARY.equals(binarySha256)) {
                throw new MutationRejectedException("The envelope signs a binary but the write carries none");
            }
            return;
        }
        int hash = blobId.lastIndexOf('#');
        String id = hash > 0 ? blobId.substring(0, hash) : "";
        String length = hash > 0 ? blobId.substring(hash + 1) : "";
        String sha256;
        try {
            sha256 = id.startsWith("0x") ? sha256(HexFormat.of().parseHex(id.substring(2))) : "0x" + id;
        } catch (IllegalArgumentException e) {
            sha256 = null;
        }
        if (!binarySha256.equalsIgnoreCase(sha256) || !Long.toString(binarySize).equals(length)) {
            throw new MutationRejectedException("Binary " + blobId + " is not the signed binary (sha256 "
                + binarySha256 + ", " + binarySize + " bytes)");
        }
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof OakEnvelope)) {
            return false;
        }
        OakEnvelope other = (OakEnvelope) o;
        return kind == other.kind && binarySize == other.binarySize && createdAt == other.createdAt
            && deadline == other.deadline && wallet.equals(other.wallet) && namespace.equals(other.namespace)
            && organization.equals(other.organization) && Objects.equals(contentType, other.contentType)
            && Objects.equals(messageHash, other.messageHash) && Objects.equals(binarySha256, other.binarySha256)
            && mimeType.equals(other.mimeType) && Objects.equals(contentPath, other.contentPath)
            && salt.equals(other.salt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, wallet, salt, deadline);
    }

    /** The EIP-712 domain of one cluster in one payment mode. */
    public static final class Domain {
        public static final String NAME = "Oak Chain";
        public static final String VERSION = "1";
        private static final String WITH_CHAIN =
            "EIP712Domain(string name,string version,uint256 chainId,bytes32 salt)";
        private static final String WITHOUT_CHAIN = "EIP712Domain(string name,string version,bytes32 salt)";

        private final Long chainId;
        private final String salt;

        public Domain(Long chainId, String salt) {
            this.chainId = chainId;
            this.salt = bytes32(lower(salt), "domain salt");
        }

        /** Mock has no chain, so its domain has no {@code chainId}. */
        public static Domain of(BlockchainConfig.Mode mode, String integrityDigest) {
            String salt = integrityDigest.startsWith("0x") ? integrityDigest : "0x" + integrityDigest;
            return new Domain(mode.isChainBacked() ? mode.getExpectedChainId() : null, salt);
        }

        /** This member's domain over {@code root}, or null before genesis. */
        public static Domain current(NodeState root) {
            if (root == null) {
                return null;
            }
            PropertyState digest = CanonicalGenesisContent.getGenesisNode(root).getProperty("integrityDigest");
            return digest != null
                ? of(BlockchainConfig.getInstance().getMode(), digest.getValue(Type.STRING)) : null;
        }

        public Long chainId() {
            return chainId;
        }

        public String salt() {
            return salt;
        }

        public byte[] separator() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(Hash.sha3((chainId != null ? WITH_CHAIN : WITHOUT_CHAIN).getBytes(StandardCharsets.UTF_8)));
            out.writeBytes(stringWord(NAME));
            out.writeBytes(stringWord(VERSION));
            if (chainId != null) {
                out.writeBytes(uintWord(chainId));
            }
            out.writeBytes(parse(salt));
            return Hash.sha3(out.toByteArray());
        }

        /** As published by {@code GET /v1/blockchain/config}: name, version, chainId (not in mock) and salt. */
        public Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("name", NAME);
            json.put("version", VERSION);
            if (chainId != null) {
                json.put("chainId", chainId);
            }
            json.put("salt", salt);
            return json;
        }
    }

    private static byte[] addressWord(String address) {
        byte[] word = new byte[32];
        System.arraycopy(parse(address), 0, word, 12, 20);
        return word;
    }

    private static byte[] stringWord(String value) {
        return Hash.sha3(value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] uintWord(long value) {
        byte[] bytes = BigInteger.valueOf(value).toByteArray();
        byte[] word = new byte[32];
        int length = Math.min(bytes.length, 32);
        System.arraycopy(bytes, bytes.length - length, word, 32 - length, length);
        return word;
    }

    private static byte[] parse(String hex) {
        return HexFormat.of().parseHex(hex.substring(2));
    }

    private static String hex(byte[] bytes) {
        return "0x" + HexFormat.of().formatHex(bytes);
    }

    private static String lower(String value) {
        return value != null ? value.trim().toLowerCase(Locale.ROOT) : null;
    }

    private static String address(String value, String field) {
        if (value == null || !ADDRESS.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException(field + " must be a 0x-prefixed 20-byte address");
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String bytes32(String value, String field) {
        if (value == null || !BYTES32.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be 0x-prefixed 32-byte hex");
        }
        return value;
    }

    private static long unsigned(long value, String field) {
        if (value < 0) {
            throw new IllegalArgumentException(field + " must not be negative");
        }
        return value;
    }
}

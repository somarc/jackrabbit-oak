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

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The ML-DSA-65 public keys of the members a validator trusts, one {@code <label> <base64 public key>} per line
 * ({@code #} starts a comment). Any malformed line, duplicate label or duplicate key fails the whole file.
 */
public final class TrustedValidatorKeys {

    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** A trusted member. */
    public static final class Member {
        private final String label;
        private final byte[] publicKey;
        private final String fingerprintHex;

        private Member(String label, byte[] publicKey) {
            this.label = label;
            this.publicKey = publicKey;
            this.fingerprintHex = HexFormat.of().formatHex(ValidatorPqIdentity.fingerprint(publicKey));
        }

        @NotNull
        public String label() {
            return label;
        }

        @NotNull
        public byte[] publicKey() {
            return publicKey.clone();
        }

        @NotNull
        public String fingerprintHex() {
            return fingerprintHex;
        }
    }

    private final Map<String, Member> byFingerprint;

    private TrustedValidatorKeys(Map<String, Member> byFingerprint) {
        this.byFingerprint = Collections.unmodifiableMap(byFingerprint);
    }

    @NotNull
    public static TrustedValidatorKeys load(@NotNull Path file) throws IOException {
        try {
            return parse(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Trusted validator keys " + file + ": " + e.getMessage(), e);
        }
    }

    /** @throws IllegalArgumentException naming the first bad line */
    @NotNull
    public static TrustedValidatorKeys parse(@NotNull List<String> lines) {
        Map<String, Member> byFingerprint = new LinkedHashMap<>();
        Set<String> labels = new HashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\\s+");
            if (parts.length != 2) {
                throw new IllegalArgumentException("line " + (i + 1) + " is not '<label> <base64 public key>'");
            }
            checkLabel(parts[0]);
            byte[] publicKey;
            try {
                publicKey = Base64.getDecoder().decode(parts[1]);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("line " + (i + 1) + ": public key is not base64");
            }
            if (publicKey.length != ValidatorPqIdentity.PUBLIC_KEY_BYTES) {
                throw new IllegalArgumentException("line " + (i + 1) + ": an " + ValidatorPqIdentity.ALGORITHM
                    + " public key has " + ValidatorPqIdentity.PUBLIC_KEY_BYTES + " bytes, not " + publicKey.length);
            }
            if (!labels.add(parts[0])) {
                throw new IllegalArgumentException("line " + (i + 1) + ": duplicate label " + parts[0]);
            }
            Member member = new Member(parts[0], publicKey);
            if (byFingerprint.put(member.fingerprintHex(), member) != null) {
                throw new IllegalArgumentException("line " + (i + 1) + ": key already listed");
            }
        }
        if (byFingerprint.isEmpty()) {
            throw new IllegalArgumentException("no trusted keys");
        }
        return new TrustedValidatorKeys(byFingerprint);
    }

    static void checkLabel(String label) {
        if (!LABEL.matcher(label).matches()) {
            throw new IllegalArgumentException("label must match " + LABEL.pattern() + ": " + label);
        }
    }

    @Nullable
    public Member find(@NotNull byte[] fingerprint) {
        return fingerprint.length == ValidatorPqIdentity.FINGERPRINT_BYTES
            ? byFingerprint.get(HexFormat.of().formatHex(fingerprint)) : null;
    }

    public int size() {
        return byFingerprint.size();
    }
}

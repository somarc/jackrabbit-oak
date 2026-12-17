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
package org.apache.jackrabbit.oak.segment.consensus.aeron;

import io.aeron.security.AuthenticatorSupplier;
import io.aeron.security.CredentialsSupplier;
import org.apache.jackrabbit.oak.segment.consensus.config.RuntimeConfigValueResolver;
import org.apache.jackrabbit.oak.segment.consensus.security.TrustedValidatorKeys;
import org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Post-quantum authentication of Aeron cluster ingress sessions, off by default. With
 * {@value #MODE_PROPERTY}{@code =ml-dsa-65} the consensus module admits only sessions of members listed in the
 * trusted keys file that prove their ML-DSA-65 identity ({@link PqIngressAuthenticator}), and this member's
 * internal client presents its own. Every member must use the same mode and list the same keys; member-to-member
 * consensus channels are not covered and still need network isolation.
 * <p>
 * Unless configured, a member's identity is {@value #DEFAULT_IDENTITY_FILE} in its store directory and the trusted
 * keys are {@value #DEFAULT_TRUSTED_KEYS_FILE} in the directory above, next to {@code cluster-keystore.properties}.
 */
public final class IngressAuth {

    private static final Logger log = LoggerFactory.getLogger(IngressAuth.class);

    public static final String MODE_PROPERTY = "oak.consensus.ingressAuth";
    public static final String MODE_ENV = "OAK_CONSENSUS_INGRESS_AUTH";
    public static final String IDENTITY_PROPERTY = "oak.consensus.ingressAuth.identity";
    public static final String IDENTITY_ENV = "OAK_CONSENSUS_INGRESS_AUTH_IDENTITY";
    public static final String TRUSTED_KEYS_PROPERTY = "oak.consensus.ingressAuth.trustedKeys";
    public static final String TRUSTED_KEYS_ENV = "OAK_CONSENSUS_INGRESS_AUTH_TRUSTED_KEYS";
    public static final String DEFAULT_IDENTITY_FILE = "pq-identity.properties";
    public static final String DEFAULT_TRUSTED_KEYS_FILE = "pq-trusted-keys.txt";
    public static final String MODE_OFF = "off";
    public static final String MODE_ML_DSA_65 = "ml-dsa-65";

    public static final IngressAuth DISABLED = new IngressAuth(null, null);

    private static volatile IngressAuth configured;

    private final ValidatorPqIdentity identity;
    private final TrustedValidatorKeys trusted;

    private IngressAuth(ValidatorPqIdentity identity, TrustedValidatorKeys trusted) {
        this.identity = identity;
        this.trusted = trusted;
    }

    /** Loads this member's setting at startup, defaulting the key files to its store directory. */
    @NotNull
    public static synchronized IngressAuth initialize(@NotNull Path storeDirectory) {
        configured = fromConfig(storeDirectory);
        return configured;
    }

    /** The setting loaded by {@link #initialize}, or, before that, loaded once from explicit settings only. */
    @NotNull
    public static IngressAuth configured() {
        IngressAuth result = configured;
        if (result == null) {
            synchronized (IngressAuth.class) {
                result = configured;
                if (result == null) {
                    result = fromConfig(null);
                    configured = result;
                }
            }
        }
        return result;
    }

    /** Only the mode, without loading key files: {@value #MODE_OFF} or {@value #MODE_ML_DSA_65}. */
    @NotNull
    public static String configuredMode() {
        String value = RuntimeConfigValueResolver.readString(MODE_PROPERTY, MODE_ENV, null);
        if (!RuntimeConfigValueResolver.hasText(value)) {
            return MODE_OFF;
        }
        String mode = value.trim().toLowerCase(Locale.ROOT);
        if (!MODE_OFF.equals(mode) && !MODE_ML_DSA_65.equals(mode)) {
            throw new IllegalArgumentException(MODE_PROPERTY + " must be " + MODE_OFF + " or " + MODE_ML_DSA_65);
        }
        return mode;
    }

    @NotNull
    static IngressAuth fromConfig(@Nullable Path storeDirectory) {
        if (MODE_OFF.equals(configuredMode())) {
            return DISABLED;
        }
        Path store = storeDirectory != null ? storeDirectory.toAbsolutePath() : null;
        Path identityPath = path(IDENTITY_PROPERTY, IDENTITY_ENV, store != null ? store.resolve(DEFAULT_IDENTITY_FILE) : null);
        Path trustedPath = path(TRUSTED_KEYS_PROPERTY, TRUSTED_KEYS_ENV,
            store != null && store.getParent() != null ? store.getParent().resolve(DEFAULT_TRUSTED_KEYS_FILE) : null);
        try {
            ValidatorPqIdentity identity = ValidatorPqIdentity.load(identityPath);
            IngressAuth auth = of(identity, TrustedValidatorKeys.load(trustedPath));
            log.info("🔐 Aeron ingress authentication: {} as {} ({} trusted members)", ValidatorPqIdentity.ALGORITHM,
                identity.fingerprintHex().substring(0, 16), auth.trusted.size());
            return auth;
        } catch (NoSuchFileException e) {
            throw new IllegalStateException("Cannot load Aeron ingress authentication keys: " + e.getFile()
                + " does not exist. Create each member's identity with 'java -cp oak-segment-consensus.jar "
                + ValidatorPqIdentity.class.getName() + " " + identityPath + " <label>' and list every printed line in "
                + trustedPath, e);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Cannot load Aeron ingress authentication keys: " + e.getMessage(), e);
        }
    }

    /** @throws IllegalArgumentException if this member does not trust its own key */
    @NotNull
    static IngressAuth of(@NotNull ValidatorPqIdentity identity, @NotNull TrustedValidatorKeys trusted) {
        if (trusted.find(identity.fingerprintBytes()) == null) {
            throw new IllegalArgumentException("The trusted keys do not list this member's " + ValidatorPqIdentity.ALGORITHM
                + " key " + identity.fingerprintHex() + "; add the line printed by ValidatorPqIdentity for it");
        }
        return new IngressAuth(identity, trusted);
    }

    public boolean isEnabled() {
        return identity != null;
    }

    /** For the consensus module, or null when disabled. */
    @Nullable
    AuthenticatorSupplier authenticatorSupplier() {
        return isEnabled()
            ? () -> new PqIngressAuthenticator(trusted, new SecureRandom(), PqIngressAuthenticator.DEFAULT_TIMEOUT_MS)
            : null;
    }

    /** For this member's internal cluster client, or null when disabled. */
    @Nullable
    CredentialsSupplier credentialsSupplier() {
        return isEnabled() ? new PqIngressCredentials(identity) : null;
    }

    @NotNull
    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("mode", isEnabled() ? MODE_ML_DSA_65 : MODE_OFF);
        if (isEnabled()) {
            status.put("fingerprint", identity.fingerprintHex());
            status.put("trustedMembers", trusted.size());
        }
        return status;
    }

    private static Path path(String property, String env, @Nullable Path defaultPath) {
        String value = RuntimeConfigValueResolver.readString(property, env, null);
        if (RuntimeConfigValueResolver.hasText(value)) {
            return Paths.get(value.trim());
        }
        if (defaultPath == null) {
            throw new IllegalArgumentException(MODE_PROPERTY + "=" + MODE_ML_DSA_65 + " needs " + property + " (" + env + ")");
        }
        return defaultPath;
    }
}

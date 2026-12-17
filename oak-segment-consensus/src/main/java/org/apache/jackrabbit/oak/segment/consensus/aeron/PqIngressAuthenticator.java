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

import io.aeron.security.Authenticator;
import io.aeron.security.SessionProxy;
import org.apache.jackrabbit.oak.segment.consensus.security.TrustedValidatorKeys;
import org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;

/**
 * Admits a cluster ingress session only for a trusted member that proves it holds its ML-DSA-65 key:
 * <ol>
 *   <li>connect: {@code [version][fingerprint]}; an unknown fingerprint is rejected;</li>
 *   <li>challenge: {@code [version][32 random bytes]}, new for every session;</li>
 *   <li>response: {@code [version][fingerprint][signature]}, the member's ML-DSA-65 signature of the challenge
 *       under the context {@link #CONTEXT}; the session is authenticated with the fingerprint as principal.</li>
 * </ol>
 * A session that does not finish within the timeout is rejected. Aeron calls this on the consensus module's
 * single agent thread.
 */
final class PqIngressAuthenticator implements Authenticator {

    private static final Logger log = LoggerFactory.getLogger(PqIngressAuthenticator.class);

    static final byte VERSION = 1;
    static final byte[] CONTEXT = "oak-chain/aeron-ingress/v1".getBytes(StandardCharsets.US_ASCII);
    static final int NONCE_BYTES = 32;
    static final int CREDENTIALS_LENGTH = 1 + ValidatorPqIdentity.FINGERPRINT_BYTES;
    static final int CHALLENGE_LENGTH = 1 + NONCE_BYTES;
    static final int RESPONSE_LENGTH = CREDENTIALS_LENGTH + ValidatorPqIdentity.SIGNATURE_BYTES;
    static final long DEFAULT_TIMEOUT_MS = 10_000;

    private static final class Pending {
        final TrustedValidatorKeys.Member member;
        final byte[] challenge;
        final long deadlineMs;
        boolean challenged;
        Boolean verified;

        Pending(TrustedValidatorKeys.Member member, byte[] challenge, long deadlineMs) {
            this.member = member;
            this.challenge = challenge;
            this.deadlineMs = deadlineMs;
        }
    }

    private final TrustedValidatorKeys trusted;
    private final SecureRandom random;
    private final long timeoutMs;
    private final Map<Long, Pending> sessions = new HashMap<>();

    PqIngressAuthenticator(TrustedValidatorKeys trusted, SecureRandom random, long timeoutMs) {
        this.trusted = trusted;
        this.random = random;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public void onConnectRequest(long sessionId, byte[] encodedCredentials, long nowMs) {
        expire(nowMs);
        TrustedValidatorKeys.Member member = encodedCredentials != null
            && encodedCredentials.length == CREDENTIALS_LENGTH && encodedCredentials[0] == VERSION
            ? trusted.find(Arrays.copyOfRange(encodedCredentials, 1, CREDENTIALS_LENGTH)) : null;
        if (member == null) {
            log.warn("Rejecting ingress session {}: not a trusted {} member", sessionId, ValidatorPqIdentity.ALGORITHM);
            sessions.put(sessionId, new Pending(null, null, nowMs + timeoutMs));
            return;
        }
        byte[] challenge = new byte[CHALLENGE_LENGTH];
        challenge[0] = VERSION;
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        System.arraycopy(nonce, 0, challenge, 1, NONCE_BYTES);
        sessions.put(sessionId, new Pending(member, challenge, nowMs + timeoutMs));
    }

    @Override
    public void onConnectedSession(SessionProxy sessionProxy, long nowMs) {
        Pending pending = sessions.get(sessionProxy.sessionId());
        if (pending == null || pending.member == null || nowMs > pending.deadlineMs) {
            reject(sessionProxy);
        } else if (!pending.challenged) {
            pending.challenged = sessionProxy.challenge(pending.challenge);
        }
    }

    @Override
    public void onChallengeResponse(long sessionId, byte[] encodedCredentials, long nowMs) {
        Pending pending = sessions.get(sessionId);
        if (pending != null && pending.member != null && pending.challenged && pending.verified == null) {
            pending.verified = verifies(pending, encodedCredentials);
            if (!pending.verified) {
                log.warn("Rejecting ingress session {}: bad {} challenge response for member {}",
                    sessionId, ValidatorPqIdentity.ALGORITHM, pending.member.label());
            }
        }
    }

    @Override
    public void onChallengedSession(SessionProxy sessionProxy, long nowMs) {
        Pending pending = sessions.get(sessionProxy.sessionId());
        if (pending != null && Boolean.TRUE.equals(pending.verified)) {
            byte[] principal = HexFormat.of().parseHex(pending.member.fingerprintHex());
            if (sessionProxy.authenticate(principal)) {
                sessions.remove(sessionProxy.sessionId());
                log.info("Ingress session {} authenticated as member {} ({})", sessionProxy.sessionId(),
                    pending.member.label(), pending.member.fingerprintHex().substring(0, 16));
            }
        } else if (pending == null || pending.verified != null || nowMs > pending.deadlineMs) {
            reject(sessionProxy);
        }
    }

    int pendingSessions() {
        return sessions.size();
    }

    private boolean verifies(Pending pending, byte[] response) {
        if (response == null || response.length != RESPONSE_LENGTH || response[0] != VERSION) {
            return false;
        }
        byte[] fingerprint = Arrays.copyOfRange(response, 1, CREDENTIALS_LENGTH);
        if (!HexFormat.of().formatHex(fingerprint).equals(pending.member.fingerprintHex())) {
            return false;
        }
        return ValidatorPqIdentity.verify(pending.member.publicKey(), CONTEXT, pending.challenge,
            Arrays.copyOfRange(response, CREDENTIALS_LENGTH, RESPONSE_LENGTH));
    }

    private void reject(SessionProxy sessionProxy) {
        sessions.remove(sessionProxy.sessionId());
        sessionProxy.reject();
    }

    /** Drops sessions Aeron stopped asking about, so abandoned connects do not accumulate. */
    private void expire(long nowMs) {
        for (Iterator<Pending> it = sessions.values().iterator(); it.hasNext(); ) {
            if (nowMs > it.next().deadlineMs + timeoutMs) {
                it.remove();
            }
        }
    }
}

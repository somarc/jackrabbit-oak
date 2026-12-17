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

import io.aeron.security.SessionProxy;
import org.apache.jackrabbit.oak.segment.consensus.security.TrustedValidatorKeys;
import org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PqIngressAuthenticatorTest {

    @ClassRule
    public static final TemporaryFolder FOLDER = new TemporaryFolder();

    private static final long TIMEOUT_MS = 1_000;

    private static ValidatorPqIdentity member;
    private static ValidatorPqIdentity stranger;
    private static TrustedValidatorKeys trusted;

    @BeforeClass
    public static void identities() throws Exception {
        member = ValidatorPqIdentity.createOrLoad(FOLDER.getRoot().toPath().resolve("member"), null);
        stranger = ValidatorPqIdentity.createOrLoad(FOLDER.getRoot().toPath().resolve("stranger"), null);
        trusted = TrustedValidatorKeys.parse(List.of("validator-0 " + member.publicKeyBase64()));
    }

    /** Records what the authenticator decided; challenge/authenticate succeed unless told otherwise. */
    private static final class Proxy implements SessionProxy {
        final long id;
        byte[] challenge;
        byte[] principal;
        boolean rejected;
        boolean acceptChallenge = true;
        boolean acceptAuthenticate = true;
        int challengeCalls;

        Proxy(long id) {
            this.id = id;
        }

        @Override
        public long sessionId() {
            return id;
        }

        @Override
        public boolean challenge(byte[] encodedChallenge) {
            challengeCalls++;
            if (acceptChallenge) {
                challenge = encodedChallenge;
            }
            return acceptChallenge;
        }

        @Override
        public boolean authenticate(byte[] encodedPrincipal) {
            if (acceptAuthenticate) {
                principal = encodedPrincipal;
            }
            return acceptAuthenticate;
        }

        @Override
        public void reject() {
            rejected = true;
        }
    }

    private static PqIngressAuthenticator authenticator() {
        return new PqIngressAuthenticator(trusted, new SecureRandom(), TIMEOUT_MS);
    }

    @Test
    public void trustedMemberThatSignsTheChallengeIsAuthenticated() {
        PqIngressAuthenticator auth = authenticator();
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        Proxy proxy = new Proxy(7);

        auth.onConnectRequest(7, credentials.encodedCredentials(), 0);
        auth.onConnectedSession(proxy, 1);
        assertEquals(PqIngressAuthenticator.CHALLENGE_LENGTH, proxy.challenge.length);
        auth.onConnectedSession(proxy, 2);
        assertEquals("challenge is sent once", 1, proxy.challengeCalls);

        auth.onChallengedSession(proxy, 3);
        assertNull("no verdict before the response", proxy.principal);
        assertFalse(proxy.rejected);

        auth.onChallengeResponse(7, credentials.onChallenge(proxy.challenge), 4);
        auth.onChallengedSession(proxy, 5);
        assertArrayEquals(member.fingerprintBytes(), proxy.principal);
        assertFalse(proxy.rejected);
        assertEquals(0, auth.pendingSessions());
    }

    @Test
    public void challengesAreFreshPerSession() {
        PqIngressAuthenticator auth = authenticator();
        byte[] credentials = new PqIngressCredentials(member).encodedCredentials();
        Proxy first = new Proxy(1);
        Proxy second = new Proxy(2);
        auth.onConnectRequest(1, credentials, 0);
        auth.onConnectRequest(2, credentials, 0);
        auth.onConnectedSession(first, 0);
        auth.onConnectedSession(second, 0);
        assertFalse(Arrays.equals(first.challenge, second.challenge));
    }

    @Test
    public void responseReplayedOnAnotherSessionIsRejected() {
        PqIngressAuthenticator auth = authenticator();
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        Proxy first = new Proxy(1);
        Proxy second = new Proxy(2);
        auth.onConnectRequest(1, credentials.encodedCredentials(), 0);
        auth.onConnectRequest(2, credentials.encodedCredentials(), 0);
        auth.onConnectedSession(first, 0);
        auth.onConnectedSession(second, 0);

        auth.onChallengeResponse(2, credentials.onChallenge(first.challenge), 1);
        auth.onChallengedSession(second, 2);
        assertTrue(second.rejected);
        assertNull(second.principal);
    }

    @Test
    public void untrustedOrMalformedCredentialsAreRejected() {
        byte[] wrongVersion = new PqIngressCredentials(member).encodedCredentials();
        wrongVersion[0] = 2;
        List<byte[]> bad = Arrays.asList(null, new byte[0], new byte[PqIngressAuthenticator.CREDENTIALS_LENGTH + 1],
            wrongVersion, new PqIngressCredentials(stranger).encodedCredentials());
        long id = 0;
        for (byte[] credentials : bad) {
            PqIngressAuthenticator auth = authenticator();
            Proxy proxy = new Proxy(++id);
            auth.onConnectRequest(id, credentials, 0);
            auth.onConnectedSession(proxy, 1);
            assertTrue(proxy.rejected);
            assertNull(proxy.challenge);
            assertEquals(0, auth.pendingSessions());
        }
    }

    @Test
    public void badResponsesAreRejected() {
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        byte[][] responses = new byte[5][];
        long id = 0;
        for (int i = 0; i < responses.length; i++) {
            PqIngressAuthenticator auth = authenticator();
            Proxy proxy = new Proxy(++id);
            auth.onConnectRequest(id, credentials.encodedCredentials(), 0);
            auth.onConnectedSession(proxy, 0);
            byte[] response = credentials.onChallenge(proxy.challenge);
            switch (i) {
                case 0: response = null; break;
                case 1: response = Arrays.copyOf(response, response.length - 1); break;
                case 2: response[0] = 9; break;
                case 3: response[1] ^= 1; break;
                default: response[response.length - 1] ^= 1; break;
            }
            auth.onChallengeResponse(id, response, 1);
            auth.onChallengedSession(proxy, 2);
            assertTrue("case " + i, proxy.rejected);
            assertNull("case " + i, proxy.principal);
        }
    }

    @Test
    public void onlyTheFirstResponseCounts() {
        PqIngressAuthenticator auth = authenticator();
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        Proxy proxy = new Proxy(1);
        auth.onConnectRequest(1, credentials.encodedCredentials(), 0);
        auth.onConnectedSession(proxy, 0);
        auth.onChallengeResponse(1, new byte[0], 1);
        auth.onChallengeResponse(1, credentials.onChallenge(proxy.challenge), 2);
        auth.onChallengedSession(proxy, 3);
        assertTrue(proxy.rejected);
    }

    @Test
    public void unchallengedOrUnknownSessionsGainNothing() {
        PqIngressAuthenticator auth = authenticator();
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        auth.onChallengeResponse(42, credentials.onChallenge(new byte[PqIngressAuthenticator.CHALLENGE_LENGTH]), 0);

        Proxy unknown = new Proxy(42);
        auth.onConnectedSession(unknown, 0);
        assertTrue(unknown.rejected);
        Proxy unknownChallenged = new Proxy(43);
        auth.onChallengedSession(unknownChallenged, 0);
        assertTrue(unknownChallenged.rejected);
    }

    @Test
    public void slowSessionsAreRejected() {
        PqIngressAuthenticator auth = authenticator();
        byte[] credentials = new PqIngressCredentials(member).encodedCredentials();
        Proxy neverChallenged = new Proxy(1);
        auth.onConnectRequest(1, credentials, 0);
        auth.onConnectedSession(neverChallenged, TIMEOUT_MS + 1);
        assertTrue(neverChallenged.rejected);

        Proxy neverAnswered = new Proxy(2);
        auth.onConnectRequest(2, credentials, 0);
        auth.onConnectedSession(neverAnswered, 0);
        auth.onChallengedSession(neverAnswered, TIMEOUT_MS + 1);
        assertTrue(neverAnswered.rejected);
    }

    @Test
    public void refusedChallengeAndAuthenticateAreRetried() {
        PqIngressAuthenticator auth = authenticator();
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        Proxy proxy = new Proxy(1);
        proxy.acceptChallenge = false;
        auth.onConnectRequest(1, credentials.encodedCredentials(), 0);
        auth.onConnectedSession(proxy, 0);
        auth.onChallengeResponse(1, new byte[0], 0);
        proxy.acceptChallenge = true;
        auth.onConnectedSession(proxy, 1);
        assertEquals(2, proxy.challengeCalls);

        proxy.acceptAuthenticate = false;
        auth.onChallengeResponse(1, credentials.onChallenge(proxy.challenge), 2);
        auth.onChallengedSession(proxy, 3);
        assertEquals("still pending after a refused authenticate", 1, auth.pendingSessions());
        proxy.acceptAuthenticate = true;
        auth.onChallengedSession(proxy, 4);
        assertArrayEquals(member.fingerprintBytes(), proxy.principal);
        assertEquals(0, auth.pendingSessions());
    }

    @Test
    public void abandonedSessionsExpire() {
        PqIngressAuthenticator auth = authenticator();
        byte[] credentials = new PqIngressCredentials(member).encodedCredentials();
        auth.onConnectRequest(1, credentials, 0);
        auth.onConnectRequest(2, credentials, 0);
        assertEquals(2, auth.pendingSessions());
        auth.onConnectRequest(3, credentials, 2 * TIMEOUT_MS + 1);
        assertEquals(1, auth.pendingSessions());
    }

    @Test
    public void credentialsAnswerOnlyWellFormedChallenges() {
        PqIngressCredentials credentials = new PqIngressCredentials(member);
        byte[] expected = new byte[PqIngressAuthenticator.CREDENTIALS_LENGTH];
        expected[0] = PqIngressAuthenticator.VERSION;
        System.arraycopy(member.fingerprintBytes(), 0, expected, 1, ValidatorPqIdentity.FINGERPRINT_BYTES);
        assertArrayEquals(expected, credentials.encodedCredentials());

        byte[] wrongVersion = new byte[PqIngressAuthenticator.CHALLENGE_LENGTH];
        assertEquals(0, credentials.onChallenge(null).length);
        assertEquals(0, credentials.onChallenge(new byte[3]).length);
        assertEquals(0, credentials.onChallenge(wrongVersion).length);

        byte[] challenge = new byte[PqIngressAuthenticator.CHALLENGE_LENGTH];
        challenge[0] = PqIngressAuthenticator.VERSION;
        byte[] response = credentials.onChallenge(challenge);
        assertEquals(PqIngressAuthenticator.RESPONSE_LENGTH, response.length);
        assertTrue(ValidatorPqIdentity.verify(member.publicKey(), PqIngressAuthenticator.CONTEXT, challenge,
            Arrays.copyOfRange(response, PqIngressAuthenticator.CREDENTIALS_LENGTH, response.length)));
        assertEquals(member.fingerprintHex(), HexFormat.of().formatHex(
            Arrays.copyOfRange(response, 1, PqIngressAuthenticator.CREDENTIALS_LENGTH)));
    }
}

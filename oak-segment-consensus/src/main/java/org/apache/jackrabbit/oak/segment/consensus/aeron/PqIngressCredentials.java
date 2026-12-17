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

import io.aeron.security.CredentialsSupplier;
import org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity;

/** The member side of {@link PqIngressAuthenticator}: presents the fingerprint, then signs the challenge. */
final class PqIngressCredentials implements CredentialsSupplier {

    private final ValidatorPqIdentity identity;

    PqIngressCredentials(ValidatorPqIdentity identity) {
        this.identity = identity;
    }

    @Override
    public byte[] encodedCredentials() {
        byte[] credentials = new byte[PqIngressAuthenticator.CREDENTIALS_LENGTH];
        credentials[0] = PqIngressAuthenticator.VERSION;
        System.arraycopy(identity.fingerprintBytes(), 0, credentials, 1, ValidatorPqIdentity.FINGERPRINT_BYTES);
        return credentials;
    }

    @Override
    public byte[] onChallenge(byte[] encodedChallenge) {
        if (encodedChallenge == null || encodedChallenge.length != PqIngressAuthenticator.CHALLENGE_LENGTH
            || encodedChallenge[0] != PqIngressAuthenticator.VERSION) {
            return new byte[0];
        }
        byte[] signature = identity.sign(PqIngressAuthenticator.CONTEXT, encodedChallenge);
        byte[] response = new byte[PqIngressAuthenticator.RESPONSE_LENGTH];
        System.arraycopy(encodedCredentials(), 0, response, 0, PqIngressAuthenticator.CREDENTIALS_LENGTH);
        System.arraycopy(signature, 0, response, PqIngressAuthenticator.CREDENTIALS_LENGTH, signature.length);
        return response;
    }
}

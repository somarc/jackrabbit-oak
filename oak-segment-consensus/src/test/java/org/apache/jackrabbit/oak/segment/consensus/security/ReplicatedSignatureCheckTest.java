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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.config.ConfigProxy;
import org.apache.jackrabbit.oak.segment.consensus.config.NodeRuntimeTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.junit.Rule;
import org.junit.Test;

public class ReplicatedSignatureCheckTest {

    private static final String MESSAGE = "{\"title\":\"Hello\"}";
    private static final String OTHER_WALLET = "0x1234567890abcdef1234567890abcdef12345678";

    private static final String VERIFY = "verify.signatures.on.apply";

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void onByDefault() {
        assertSame(ReplicatedSignatureCheck.ON, ReplicatedSignatureCheck.fromConfig());
    }

    @Test
    public void onlyFalseTurnsItOff() {
        config.set(NodeRuntimeTuningConfig.class, VERIFY, " FALSE ");
        assertFalse(ReplicatedSignatureCheck.fromConfig().isEnabled());
        config.set(NodeRuntimeTuningConfig.class, VERIFY, "true");
        assertTrue(ReplicatedSignatureCheck.fromConfig().isEnabled());
    }

    @Test
    public void aTypoFailsStartupInsteadOfTurningTheCheckOff() {
        assertThrows(IllegalArgumentException.class,
            () -> ConfigProxy.of(NodeRuntimeTuningConfig.class, Map.of(VERIFY, "ture")));
    }

    @Test
    public void acceptsTheWalletsSignatureOverTheText() {
        ReplicatedSignatureCheck.ON.require(MESSAGE, TestSigner.sign(MESSAGE), TestSigner.ADDRESS);
        ReplicatedSignatureCheck.ON.require(MESSAGE, TestSigner.sign(MESSAGE), TestSigner.ADDRESS.toUpperCase());
    }

    @Test
    public void rejectsWhatTheWalletDidNotSign() {
        String signature = TestSigner.sign(MESSAGE);
        assertThrows(MutationRejectedException.class,
            () -> ReplicatedSignatureCheck.ON.require(MESSAGE + " ", signature, TestSigner.ADDRESS));
        assertThrows(MutationRejectedException.class,
            () -> ReplicatedSignatureCheck.ON.require(MESSAGE, signature, OTHER_WALLET));
        assertThrows(MutationRejectedException.class,
            () -> ReplicatedSignatureCheck.ON.require(MESSAGE, "0xsig", TestSigner.ADDRESS));
        assertThrows(MutationRejectedException.class,
            () -> ReplicatedSignatureCheck.ON.require(MESSAGE, null, TestSigner.ADDRESS));
    }

    @Test
    public void offAcceptsAnything() {
        ReplicatedSignatureCheck.OFF.require(MESSAGE, "0xsig", OTHER_WALLET);
    }

    /** Not a rejection: a member that cannot verify must stop rather than skip what the others apply. */
    @Test
    public void aMemberThatCannotVerifyStops() throws Exception {
        Field available = EthereumSignatureVerifier.class.getDeclaredField("bouncyCastleAvailable");
        available.setAccessible(true);
        available.setBoolean(null, false);
        try {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ReplicatedSignatureCheck.ON.require(MESSAGE, TestSigner.sign(MESSAGE), TestSigner.ADDRESS));
            assertFalse(MutationRejectedException.isCauseOf(e));
        } finally {
            available.setBoolean(null, true);
        }
    }
}

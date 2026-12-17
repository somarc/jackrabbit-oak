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
package org.apache.jackrabbit.oak.segment.consensus.queue;

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfigTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ProposalQueueTuningTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void testRequiredConfirmationsDefaultFollowsBlockchainMode() {
        String[][] cases = {{"mock", "1"}, {"local", "1"}, {"sepolia", "3"}};
        for (String[] c : cases) {
            config.set(BlockchainConfigTuningConfig.class, "mode", c[0]);

            assertEquals(c[0], Integer.parseInt(c[1]), ProposalQueueTuning.current().requiredConfirmations());
        }
    }

    @Test
    public void testExplicitRequiredConfirmationsOverrideTheModeDefault() {
        config.set(BlockchainConfigTuningConfig.class, "mode", "sepolia");
        config.set(ProposalQueueTuningConfig.class, "required.confirmations", "2");

        assertEquals(2, ProposalQueueTuning.current().requiredConfirmations());
        assertEquals(5, ProposalQueueTuning.resolveRequiredConfirmations(5));
        assertEquals(3, ProposalQueueTuning.resolveRequiredConfirmations(ProposalQueueTuning.DEFAULT_REQUIRED_CONFIRMATIONS));
    }

    @Test
    public void testPersistenceDefaultsFromConfiguration() {
        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertTrue("Persistence should default to enabled", tuning.persistenceEnabled());
        assertEquals("Default flush interval should match constant",
            ProposalQueueTuning.DEFAULT_PERSISTENCE_FLUSH_INTERVAL_MS,
            tuning.persistenceFlushIntervalMs());
        assertEquals("Default flush batch should match constant",
            ProposalQueueTuning.DEFAULT_PERSISTENCE_FLUSH_BATCH,
            tuning.persistenceFlushBatch());
    }

    @Test
    public void testPersistenceOverridesFromConfiguration() {
        config.set(ProposalQueueTuningConfig.class, "persistence.enabled", "false");
        config.set(ProposalQueueTuningConfig.class, "persistence.flush.interval.ms", "750");
        config.set(ProposalQueueTuningConfig.class, "persistence.flush.batch", "400");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertFalse("Persistence flag should be configurable", tuning.persistenceEnabled());
        assertEquals("Flush interval override should apply", 750L, tuning.persistenceFlushIntervalMs());
        assertEquals("Flush batch override should apply", 400, tuning.persistenceFlushBatch());
    }

    @Test
    public void testReleaseModeDefaultsToAdaptiveActive() {
        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(AdaptiveReleaseMode.ADAPTIVE_ACTIVE, tuning.releaseMode());
    }

    @Test
    public void testRequiredConfirmationsDefaultsToOne() {
        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(1, tuning.requiredConfirmations());
    }

    @Test
    public void testRequiredConfirmationsOverrideApplies() {
        config.set(ProposalQueueTuningConfig.class, "required.confirmations", "3");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(3, tuning.requiredConfirmations());
    }

    @Test
    public void testAnyOtherReleaseModeResolvesToActive() {
        for (String value : new String[] {"adaptive-shadow", "no-such-mode"}) {
            config.set(ProposalQueueTuningConfig.class, "release.mode", value);

            ProposalQueueTuning tuning = ProposalQueueTuning.current();

            assertEquals(value, AdaptiveReleaseMode.ADAPTIVE_ACTIVE, tuning.releaseMode());
        }
    }

    @Test
    public void testReleaseModeOverrideParsesActiveModeAlias() {
        config.set(ProposalQueueTuningConfig.class, "release.mode", "active");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(AdaptiveReleaseMode.ADAPTIVE_ACTIVE, tuning.releaseMode());
    }

    @Test
    public void testReleaseModeEpochAliasFallsBackToAdaptiveActive() {
        config.set(ProposalQueueTuningConfig.class, "release.mode", "epoch");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(AdaptiveReleaseMode.ADAPTIVE_ACTIVE, tuning.releaseMode());
    }

    @Test
    public void testInvalidReleaseModeFallsBackToAdaptiveActive() {
        config.set(ProposalQueueTuningConfig.class, "release.mode", "unknown-mode");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(AdaptiveReleaseMode.ADAPTIVE_ACTIVE, tuning.releaseMode());
    }

    @Test
    public void testValidatorHostedBinaryUploadDefaultsEnabled() {
        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertTrue(tuning.validatorHostedBinaryUploadEnabled());
    }

    @Test
    public void testValidatorHostedBinaryUploadOverrideApplies() {
        config.set(ProposalQueueTuningConfig.class, "validator.hosted.binary.upload.enabled", "false");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertFalse(tuning.validatorHostedBinaryUploadEnabled());
    }

    @Test
    public void testPayloadSpillDefaultsApply() {
        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(ProposalQueueTuning.DEFAULT_PAYLOAD_INLINE_MAX_BYTES, tuning.payloadInlineMaxBytes());
        assertEquals(ProposalQueueTuning.DEFAULT_PAYLOAD_SPILL_SOFT_PENDING, tuning.payloadSpillSoftPending());
        assertEquals(ProposalQueueTuning.DEFAULT_PAYLOAD_SPILL_MAX_BYTES, tuning.payloadSpillMaxBytes());
        assertEquals(ProposalQueueTuning.DEFAULT_HARD_MAX_PENDING_PROPOSALS, tuning.hardMaxPendingProposals());
        assertEquals(ProposalQueueTuning.DEFAULT_PAYLOAD_SPILL_DIR, tuning.payloadSpillDir());
    }

    @Test
    public void testPayloadSpillOverridesApply() {
        config.set(ProposalQueueTuningConfig.class, "payload.inline.max.bytes", "64");
        config.set(ProposalQueueTuningConfig.class, "payload.spill.soft.pending", "32");
        config.set(ProposalQueueTuningConfig.class, "payload.spill.max.bytes", "2048");
        config.set(ProposalQueueTuningConfig.class, "hard.max.pending.proposals", "48");
        config.set(ProposalQueueTuningConfig.class, "payload.spill.dir", "/tmp/oak-spill");

        ProposalQueueTuning tuning = ProposalQueueTuning.current();

        assertEquals(64L, tuning.payloadInlineMaxBytes());
        assertEquals(32L, tuning.payloadSpillSoftPending());
        assertEquals(2048L, tuning.payloadSpillMaxBytes());
        assertEquals(48L, tuning.hardMaxPendingProposals());
        assertEquals("/tmp/oak-spill", tuning.payloadSpillDir());
    }
}

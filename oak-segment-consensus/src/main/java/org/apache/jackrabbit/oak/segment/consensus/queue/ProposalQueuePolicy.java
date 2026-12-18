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

import org.apache.jackrabbit.oak.segment.consensus.config.BlockchainConfig;

/**
 * Public accessors for effective proposal queue runtime policy.
 */
public final class ProposalQueuePolicy {

    private ProposalQueuePolicy() {
    }

    public static int requiredConfirmations() {
        return ProposalQueueTuning.current().requiredConfirmations();
    }

    public static long confirmationTimeoutMs() {
        return ProposalQueueTuning.current().confirmationTimeoutMs();
    }

    public static boolean isValidatorHostedBinaryUploadEnabled() {
        return ProposalQueueTuning.current().validatorHostedBinaryUploadEnabled();
    }

    /** Writes and deletes need a signed envelope: {@code admission.envelope} is required or the mode is chain-backed. */
    public static boolean envelopeRequired() {
        return BlockchainConfig.getInstance().getMode().isChainBacked()
            || ProposalQueueTuning.current().envelopeRequired();
    }
}

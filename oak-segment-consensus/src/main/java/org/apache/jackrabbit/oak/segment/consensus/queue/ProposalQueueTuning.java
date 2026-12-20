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
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;

public record ProposalQueueTuning(long confirmationTimeoutMs,
                           int requiredConfirmations,
                           long restoreTimeoutMs,
                           int maxMessageBatch,
                           int maxRetryCount,
                           int finalizationChunkSize,
                           long finalizationChunkDelayMs,
                           int verifierThreads,
                           long processedRetentionMs,
                           boolean persistenceEnabled,
                           long persistenceFlushIntervalMs,
                           int persistenceFlushBatch,
                           boolean compactCheckpoints,
                           long maxPendingMessages,
                           long backpressureTimeoutMs,
                           long backpressureParkNanos,
                           long counterRotationIntervalMs,
                           AdaptiveReleaseMode releaseMode,
                           boolean validatorHostedBinaryUploadEnabled,
                           long payloadInlineMaxBytes,
                           long payloadSpillSoftPending,
                           long payloadSpillMaxBytes,
                           long hardMaxPendingProposals,
                           String payloadSpillDir,
                           boolean envelopeRequired) {
    public ProposalQueueTuning {
        releaseMode = releaseMode != null ? releaseMode : AdaptiveReleaseMode.ADAPTIVE_ACTIVE;
        payloadSpillDir = payloadSpillDir != null ? payloadSpillDir : "";
    }

    public static final long DEFAULT_CONFIRMATION_TIMEOUT_MS = 300_000;
    /** 0 selects the blockchain mode's default (local 1, sepolia 3, mainnet 1 at or below the finalized tag). */
    public static final int DEFAULT_REQUIRED_CONFIRMATIONS = 0;
    public static final int DEFAULT_MAX_MESSAGE_BATCH = 10;
    public static final int DEFAULT_MAX_RETRY_COUNT = 5;
    public static final int DEFAULT_FINALIZATION_CHUNK_SIZE = 3;
    public static final long DEFAULT_FINALIZATION_CHUNK_DELAY_MS = 0L;
    public static final int DEFAULT_VERIFIER_THREADS = 1;
    public static final long DEFAULT_PROCESSED_RETENTION_MS = 10 * 60 * 1000L;
    public static final boolean DEFAULT_PERSISTENCE_ENABLED = true;
    public static final long DEFAULT_PERSISTENCE_FLUSH_INTERVAL_MS = 250L;
    public static final int DEFAULT_PERSISTENCE_FLUSH_BATCH = 100;
    public static final long DEFAULT_MAX_PENDING_MESSAGES = 10_000L;
    public static final long DEFAULT_BACKPRESSURE_TIMEOUT_MS = 30_000L;
    public static final long DEFAULT_BACKPRESSURE_PARK_NANOS = 1_000_000L;
    public static final long DEFAULT_COUNTER_ROTATION_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    public static final String DEFAULT_RELEASE_MODE = "adaptive-active";
    public static final boolean DEFAULT_VALIDATOR_HOSTED_BINARY_UPLOAD_ENABLED = true;
    public static final long DEFAULT_PAYLOAD_INLINE_MAX_BYTES = 8L * 1024L;
    public static final long DEFAULT_PAYLOAD_SPILL_SOFT_PENDING = DEFAULT_MAX_PENDING_MESSAGES;
    public static final long DEFAULT_PAYLOAD_SPILL_MAX_BYTES = 2L * 1024L * 1024L * 1024L;
    public static final long DEFAULT_HARD_MAX_PENDING_PROPOSALS = DEFAULT_MAX_PENDING_MESSAGES * 2L;
    public static final String DEFAULT_PAYLOAD_SPILL_DIR = "";
    public static final String DEFAULT_ADMISSION_ENVELOPE = "both";

    private record Cached(ValidatorConfiguration configuration, BlockchainConfig blockchain, ProposalQueueTuning tuning) {
    }

    private static volatile Cached cached;

    /** The tuning of the current configuration, derived once per configuration and payment mode. */
    static ProposalQueueTuning current() {
        ValidatorConfiguration configuration = ValidatorConfiguration.current();
        BlockchainConfig blockchain = BlockchainConfig.getInstance();
        Cached current = cached;
        if (current == null || current.configuration() != configuration || current.blockchain() != blockchain) {
            current = new Cached(configuration, blockchain,
                fromConfig(configuration.get(ProposalQueueTuningConfig.class)));
            cached = current;
        }
        return current.tuning();
    }

    static ProposalQueueTuning fromConfig(ProposalQueueTuningConfig config) {
        long confirmationTimeoutMs = Math.max(1L, config.confirmation_timeout_ms());
        int requiredConfirmations = resolveRequiredConfirmations(config.required_confirmations());
        long restoreTimeoutMs = config.restore_timeout_ms() > 0
            ? config.restore_timeout_ms()
            : confirmationTimeoutMs;
        restoreTimeoutMs = Math.max(1L, restoreTimeoutMs);
        int configuredVerifierThreads = config.verifier_threads();
        int effectiveVerifierThreads = configuredVerifierThreads == DEFAULT_VERIFIER_THREADS
            ? defaultVerifierThreads()
            : configuredVerifierThreads;
        return new ProposalQueueTuning(
            confirmationTimeoutMs,
            requiredConfirmations,
            restoreTimeoutMs,
            clampInt(config.max_message_batch(), 1),
            config.max_retry_count(),
            clampInt(config.finalization_chunk_size(), 1),
            clampLong(config.finalization_chunk_delay_ms(), 0L),
            effectiveVerifierThreads,
            config.processed_retention_ms(),
            config.persistence_enabled(),
            config.persistence_flush_interval_ms(),
            config.persistence_flush_batch(),
            config.persistence_compact_checkpoints(),
            clampLong(config.max_pending_messages(), 1L),
            clampLong(config.backpressure_timeout_ms(), 1L),
            config.backpressure_park_nanos(),
            clampLong(config.counter_rotation_interval_ms(), 0L),
            AdaptiveReleaseMode.fromValue(config.release_mode()),
            config.validator_hosted_binary_upload_enabled(),
            clampLong(config.payload_inline_max_bytes(), 0L),
            clampLong(config.payload_spill_soft_pending(), 1L),
            clampLong(config.payload_spill_max_bytes(), 1L),
            clampLong(config.hard_max_pending_proposals(), 1L),
            config.payload_spill_dir(),
            !"both".equalsIgnoreCase(config.admission_envelope() != null ? config.admission_envelope().trim() : null)
        );
    }

    static int resolveRequiredConfirmations(int configured) {
        return configured > 0
            ? configured
            : BlockchainConfig.getInstance().getMode().getDefaultRequiredConfirmations();
    }

    private static int clampInt(int value, int minValue) {
        if (value < minValue) {
            return minValue;
        }
        return value;
    }

    private static long clampLong(long value, long minValue) {
        if (value < minValue) {
            return minValue;
        }
        return value;
    }

    private static int defaultVerifierThreads() {
        int cores = Runtime.getRuntime().availableProcessors();
        int recommended = Math.max(DEFAULT_VERIFIER_THREADS, Math.min(4, Math.max(1, cores / 2)));
        return recommended;
    }
}

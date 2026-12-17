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
package org.apache.jackrabbit.oak.segment.consensus.binarygc;

import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;

/**
 * Member-local binary GC settings. They decide whether this member proposes releases (as leader) and deletes
 * released records; applying a replicated release does not depend on them.
 */
public final class BinaryGcConfig {

    static final long DAY_MS = 86_400_000L;
    static final long DEFAULT_DELETE_DELAY_MS = 600_000L;

    private final boolean enabled;
    private final long intervalMs;
    private final long graceMs;
    private final long deleteDelayMs;

    public BinaryGcConfig(boolean enabled, long intervalMs, long graceMs, long deleteDelayMs) {
        if (intervalMs <= 0 || graceMs < 0 || deleteDelayMs < 0) {
            throw new IllegalArgumentException("Binary GC needs a positive interval and non-negative grace and delay");
        }
        this.enabled = enabled;
        this.intervalMs = intervalMs;
        this.graceMs = graceMs;
        this.deleteDelayMs = deleteDelayMs;
    }

    /** Reads the current configuration. */
    public static BinaryGcConfig fromRuntime() {
        return from(ValidatorConfiguration.current().get(BinaryGcTuningConfig.class));
    }

    static BinaryGcConfig from(BinaryGcTuningConfig config) {
        return new BinaryGcConfig(config.enabled(), config.interval_ms(), config.grace_ms(), config.delete_delay_ms());
    }

    public boolean enabled() {
        return enabled;
    }

    public long intervalMs() {
        return intervalMs;
    }

    /** A binary is released only when its last reference is older than this. */
    public long graceMs() {
        return graceMs;
    }

    /** How long a member waits after a release before deleting the records. */
    public long deleteDelayMs() {
        return deleteDelayMs;
    }
}

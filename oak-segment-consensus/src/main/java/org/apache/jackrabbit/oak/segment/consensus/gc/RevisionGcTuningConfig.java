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
package org.apache.jackrabbit.oak.segment.consensus.gc;

import org.apache.jackrabbit.oak.segment.compaction.SegmentGCOptions;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcTuningConfig",
    name = "Oak Chain - Segment GC",
    description = "Member-local online revision GC of the segment store."
)
public @interface RevisionGcTuningConfig {

    @AttributeDefinition(name = "Enabled", description = "False schedules nothing and pauses Oak's compaction.")
    boolean enabled() default true;

    @AttributeDefinition(name = "Tail Interval (ms)", description = "How often tail GC runs; at least 60000.")
    long tail_interval_ms() default RevisionGcConfig.DEFAULT_TAIL_INTERVAL_MS;

    @AttributeDefinition(name = "Full Interval (ms)",
        description = "How often full GC runs; at least 60000, rounded to a whole number of tail intervals.")
    long full_interval_ms() default RevisionGcConfig.DEFAULT_FULL_INTERVAL_MS;

    @AttributeDefinition(name = "Retained Generations",
        description = "GC generations cleanup keeps; at least 2. Sets how long remote readers can read an old head.")
    int retained_generations() default SegmentGCOptions.RETAINED_GENERATIONS_DEFAULT;

    @AttributeDefinition(name = "Force Timeout (s)",
        description = "How long Oak may block writers to finish a compaction; 0 never forces.")
    int force_timeout_seconds() default RevisionGcConfig.DEFAULT_FORCE_TIMEOUT_SECONDS;

    @AttributeDefinition(name = "Estimation Size Delta (bytes)",
        description = "A run compacts only when the store grew by more than this since the last full GC; 0 always compacts.")
    long estimation_size_delta_bytes() default SegmentGCOptions.SIZE_DELTA_ESTIMATION_DEFAULT;

    @AttributeDefinition(name = "Memory Threshold (%)",
        description = "Compaction stops when free heap drops below this; 0 turns the check off.")
    int memory_threshold_percent() default SegmentGCOptions.MEMORY_THRESHOLD_DEFAULT;
}

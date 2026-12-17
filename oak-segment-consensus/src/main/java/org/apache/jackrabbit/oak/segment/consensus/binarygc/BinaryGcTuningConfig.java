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

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.binarygc.BinaryGcTuningConfig",
    name = "Oak Chain - Binary GC",
    description = "Mark and release of unreferenced binaries. Every validator applies replicated releases regardless."
)
public @interface BinaryGcTuningConfig {

    @AttributeDefinition(name = "Enabled",
        description = "As leader, mark and propose releases; delete the records this member releases.")
    boolean enabled() default true;

    @AttributeDefinition(name = "Interval (ms)", description = "Time between marks; the first runs at most ten minutes after start.")
    long interval_ms() default BinaryGcConfig.DAY_MS;

    @AttributeDefinition(name = "Grace (ms)",
        description = "How long ago a binary must last have been referenced, and its record modified, before it is released. "
            + "Keep it above the longest a write may wait between upload and commit.")
    long grace_ms() default BinaryGcConfig.DAY_MS;

    @AttributeDefinition(name = "Delete Delay (ms)",
        description = "How long a member waits after applying a release before deleting the records.")
    long delete_delay_ms() default BinaryGcConfig.DEFAULT_DELETE_DELAY_MS;
}

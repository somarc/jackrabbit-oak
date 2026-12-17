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
package org.apache.jackrabbit.oak.segment.consensus.config;

import org.apache.jackrabbit.oak.segment.consensus.service.FileStoreFlushService;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.FileStoreFlushTuningConfig",
    name = "Oak Chain - FileStore Flush",
    description = "How replicated applies are flushed to the segment store."
)
public @interface FileStoreFlushTuningConfig {

    @AttributeDefinition(name = "Flush Interval (ms)",
        description = "Flush every this many ms, or after Flush Batch changes. With 0 and a batch of 1, every apply flushes "
            + "synchronously.")
    long flush_interval_ms() default FileStoreFlushService.DEFAULT_FLUSH_INTERVAL_MS;

    @AttributeDefinition(name = "Flush Batch", description = "Flush after this many pending changes.")
    int flush_batch() default FileStoreFlushService.DEFAULT_FLUSH_BATCH;
}

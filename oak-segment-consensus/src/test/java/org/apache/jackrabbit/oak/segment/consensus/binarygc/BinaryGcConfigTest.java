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

import org.apache.jackrabbit.oak.segment.consensus.config.ConfigProxy;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.junit.Rule;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class BinaryGcConfigTest {

    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void binaryGcIsOnByDefaultWithDailyMarksAndADayOfGrace() {
        BinaryGcConfig config = BinaryGcConfig.fromRuntime();
        assertTrue(config.enabled());
        assertEquals(86_400_000L, config.intervalMs());
        assertEquals(86_400_000L, config.graceMs());
        assertEquals(600_000L, config.deleteDelayMs());
    }

    @Test
    public void settingsAreReadAndMalformedValuesFailStartup() {
        config.set(BinaryGcTuningConfig.class, "enabled", " FALSE ");
        config.set(BinaryGcTuningConfig.class, "interval.ms", "1000");
        config.set(BinaryGcTuningConfig.class, "grace.ms", "0");
        config.set(BinaryGcTuningConfig.class, "delete.delay.ms", "5");
        BinaryGcConfig binaryGc = BinaryGcConfig.fromRuntime();
        assertFalse(binaryGc.enabled());
        assertEquals(1000L, binaryGc.intervalMs());
        assertEquals(0L, binaryGc.graceMs());
        assertEquals(5L, binaryGc.deleteDelayMs());

        assertThrows(IllegalArgumentException.class, () -> tuning(Map.of("enabled", "yes")));
        assertThrows(IllegalArgumentException.class, () -> tuning(Map.of("interval.ms", "daily")));
        assertThrows(IllegalArgumentException.class, () -> BinaryGcConfig.from(tuning(Map.of("interval.ms", 0))));
        assertThrows(IllegalArgumentException.class,
            () -> BinaryGcConfig.from(tuning(Map.of("interval.ms", 10, "grace.ms", -1))));
    }

    private static BinaryGcTuningConfig tuning(Map<String, ?> properties) {
        return ConfigProxy.of(BinaryGcTuningConfig.class, properties);
    }
}

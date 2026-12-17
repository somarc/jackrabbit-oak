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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.junit.Test;

public class ConfigProxyTest {

    @interface Prefixed {
        String PREFIX_ = "pre.";

        int some_value() default 1;
    }

    @Test
    public void mapsMethodNamesLikeDeclarativeServices() {
        assertEquals("tail.interval.ms", ConfigProxy.propertyName("tail_interval_ms"));
        assertEquals("a_b", ConfigProxy.propertyName("a__b"));
        assertEquals("a-b", ConfigProxy.propertyName("a$_$b"));
        assertEquals("a$b", ConfigProxy.propertyName("a$$b"));
        assertEquals("ab", ConfigProxy.propertyName("a$b"));
        assertEquals("nodeId", ConfigProxy.propertyName("nodeId"));
        assertEquals(List.of("pre.some.value"), List.copyOf(ConfigProxy.attributesByName(Prefixed.class).keySet()));
    }

    @Test
    public void defaultsAreTheAnnotationDefaults() {
        AeronClusterConfig config = ConfigProxy.defaults(AeronClusterConfig.class);

        assertFalse(config.enabled());
        assertEquals(9000, config.basePort());
        assertEquals("http", config.peerProbeMode());
        assertArrayEquals(new String[0], config.hostnames());
        assertSame(AeronClusterConfig.class, config.annotationType());
    }

    @Test
    public void convertsJsonValuesToTheAttributeType() {
        AeronClusterConfig config = ConfigProxy.of(AeronClusterConfig.class, Map.of(
            "enabled", "TRUE",
            "nodeId", 2L,
            "basePort", "9100",
            "snapshotIntervalMs", new BigDecimal("5000"),
            "hostnames", List.of("a", "b"),
            "peerUrls", "http://b:8090",
            "selfUrl", List.of("http://a:8090"),
            "clusterEnvironment", 12));

        assertTrue(config.enabled());
        assertEquals(2, config.nodeId());
        assertEquals(9100, config.basePort());
        assertEquals(5000L, config.snapshotIntervalMs());
        assertArrayEquals(new String[] {"a", "b"}, config.hostnames());
        assertArrayEquals(new String[] {"http://b:8090"}, config.peerUrls());
        assertEquals("http://a:8090", config.selfUrl());
        assertEquals("12", config.clusterEnvironment());
    }

    @Test
    public void rejectsWhatCannotBeConverted() {
        assertInvalid("nodeId", "abc");
        assertInvalid("nodeId", 3_000_000_000L);
        assertInvalid("snapshotIntervalMs", new BigDecimal("1.5"));
        assertInvalid("enabled", "yes");
        assertInvalid("selfUrl", Map.of("a", "b"));
        assertInvalid("selfUrl", List.of("a", "b"));
        assertThrows(IllegalArgumentException.class,
            () -> ConfigProxy.of(AeronClusterConfig.class, Map.of("node.id", 1)));
    }

    @Test
    public void returnsCopiesOfArrays() {
        AeronClusterConfig config = ConfigProxy.of(AeronClusterConfig.class, Map.of("hostnames", List.of("a")));

        config.hostnames()[0] = "changed";

        assertEquals("a", config.hostnames()[0]);
    }

    @Test
    public void toStringNamesTheTypeOnly() {
        TokenAuthTuningConfig config = ConfigProxy.of(TokenAuthTuningConfig.class, Map.of("auth.token", "secret-value"));

        assertFalse(config.toString().contains("secret-value"));
        assertTrue(config.toString().contains(TokenAuthTuningConfig.class.getName()));
    }

    private static void assertInvalid(String property, Object value) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> ConfigProxy.of(AeronClusterConfig.class, Map.of(property, value)));
        assertTrue(e.getMessage(), e.getMessage().startsWith(property + " must be"));
    }
}

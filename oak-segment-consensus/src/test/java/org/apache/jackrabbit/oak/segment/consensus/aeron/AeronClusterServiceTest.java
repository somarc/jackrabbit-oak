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
package org.apache.jackrabbit.oak.segment.consensus.aeron;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.jackrabbit.oak.segment.consensus.config.ConfigProxy;
import org.apache.jackrabbit.oak.segment.consensus.server.AeronClusterStartupResult;
import org.junit.Test;

public class AeronClusterServiceTest {

    @Test
    public void activateKeepsTheTypedConfig() {
        AeronClusterService service = new AeronClusterService();
        AeronClusterConfig config = newConfig();

        service.activate(config);

        assertTrue(service.isEnabled());
        assertSame(config, service.getConfig());
        assertEquals(2, service.getConfig().nodeId());
        assertArrayEquals(new String[] {"http://validator-1:8090", "http://validator-2:8090"},
            service.getConfig().peerUrls());
    }

    @Test
    public void activateWritesNoSystemProperties() {
        Properties before = (Properties) System.getProperties().clone();

        new AeronClusterService().activate(newConfig());

        assertEquals(before, System.getProperties());
    }

    @Test
    public void disabledOrUnconfiguredServiceIsNotEnabled() {
        AeronClusterService service = new AeronClusterService();
        assertFalse(service.isEnabled());

        service.activate(ConfigProxy.defaults(AeronClusterConfig.class));
        assertFalse(service.isEnabled());
    }

    @Test
    public void deactivateShutsDownLauncher() throws Exception {
        AeronClusterService service = new AeronClusterService();
        AeronClusterLauncher launcher = mock(AeronClusterLauncher.class);

        service.activate(newConfig());
        setField(service, "startupResult",
            new AeronClusterStartupResult(null, launcher, Collections.singletonList("validator-0"), 0));

        service.deactivate();

        verify(launcher).shutdown();
    }

    private static AeronClusterConfig newConfig() {
        return ConfigProxy.of(AeronClusterConfig.class, Map.of(
            "enabled", true,
            "nodeId", 2,
            "selfUrl", "http://validator-0:8090",
            "peerUrls", List.of("http://validator-1:8090", "http://validator-2:8090"),
            "logClusterStateDetails", true,
            "clusterEnvironment", "staging",
            "sessionTimeoutSeconds", 15,
            "reachabilityCacheMs", 60000L));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = AeronClusterService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}

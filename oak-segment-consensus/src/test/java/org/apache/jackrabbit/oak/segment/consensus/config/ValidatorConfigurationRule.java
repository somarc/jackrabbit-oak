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

import java.lang.annotation.Annotation;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.rules.ExternalResource;

/**
 * Installs a {@link ValidatorConfiguration} for one test and restores the previous one afterwards.
 * Properties set before the test starts apply from its start; properties set during the test apply at once.
 */
public final class ValidatorConfigurationRule extends ExternalResource {

    private final Map<Class<? extends Annotation>, Map<String, Object>> properties = new LinkedHashMap<>();
    private ValidatorConfiguration previous;
    private boolean active;

    /** A rule whose tests run without an API token, as routers and servers built in tests do. */
    public static ValidatorConfigurationRule withoutAuth() {
        return new ValidatorConfigurationRule().set(TokenAuthTuningConfig.class, "auth.required", false);
    }

    public ValidatorConfigurationRule set(Class<? extends Annotation> type, String property, Object value) {
        properties.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(property, value);
        installIfActive();
        return this;
    }

    public ValidatorConfigurationRule remove(Class<? extends Annotation> type, String property) {
        Map<String, Object> values = properties.get(type);
        if (values != null) {
            values.remove(property);
        }
        installIfActive();
        return this;
    }

    @Override
    protected void before() {
        previous = ValidatorConfiguration.current();
        active = true;
        ValidatorConfiguration.install(ValidatorConfiguration.of(properties));
    }

    @Override
    protected void after() {
        active = false;
        ValidatorConfiguration.install(previous);
    }

    private void installIfActive() {
        if (active) {
            ValidatorConfiguration.install(ValidatorConfiguration.of(properties));
        }
    }
}

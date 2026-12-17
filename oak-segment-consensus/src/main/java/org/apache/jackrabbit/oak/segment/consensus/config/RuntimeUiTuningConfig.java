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

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(
    pid = "org.apache.jackrabbit.oak.segment.consensus.config.RuntimeUiTuningConfig",
    name = "Oak Chain - Browser UI",
    description = "The validator's local diagnostic pages."
)
public @interface RuntimeUiTuningConfig {

    @AttributeDefinition(name = "Browser UI Enabled",
        description = "Serve the dashboard, explorer, API browser and configuration console.")
    boolean browser_ui_enabled() default true;

    @AttributeDefinition(name = "External Dashboard URL", description = "Link shown on the dashboard. Empty: none.")
    String external_dashboard_url() default "";
}

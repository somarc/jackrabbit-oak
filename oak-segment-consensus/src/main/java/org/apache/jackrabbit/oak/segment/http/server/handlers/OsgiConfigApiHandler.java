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
package org.apache.jackrabbit.oak.segment.http.server.handlers;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.jackrabbit.oak.segment.consensus.config.ConfigProxy;
import org.apache.jackrabbit.oak.segment.consensus.config.MetatypeCatalog;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonOutputUtil;

/**
 * {@code GET /v1/config}: every PID the validator reads, and for each attribute its type, default,
 * effective value, where the value came from ({@code default}, {@code file}, {@code env} or
 * {@code secret}) and whether it differs from the default. Credentials report only whether they are
 * set. Values are read at startup; changes apply on restart.
 */
public class OsgiConfigApiHandler {

    public static final String CONTRACT_VERSION = "config.v1";

    /** JVM settings read by Oak, Aeron, Agrona, logback or the JVM itself rather than by the validator. */
    private static final List<String> JVM_PROPERTY_PREFIXES =
        List.of("aeron.", "agrona.", "oak.", "logback.", "java.io.tmpdir", "java.version", "user.dir");

    record AttributeView(ValidatorConfiguration.Attribute attribute, String name, String description) {
    }

    record PidView(ValidatorConfiguration.Pid pid, String name, String description, List<AttributeView> attributes) {

        long changed() {
            return attributes.stream().filter(a -> a.attribute().changed()).count();
        }
    }

    private final Supplier<ValidatorConfiguration> configuration;

    public OsgiConfigApiHandler() {
        this(ValidatorConfiguration::current);
    }

    OsgiConfigApiHandler(Supplier<ValidatorConfiguration> configuration) {
        this.configuration = configuration;
    }

    public void handleConfig(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json; charset=UTF-8");
        response.getWriter().write(JsonOutputUtil.toJson(buildPayload()));
    }

    Map<String, Object> buildPayload() {
        ValidatorConfiguration config = configuration.get();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("contractVersion", CONTRACT_VERSION);
        payload.put("generatedAtMs", System.currentTimeMillis());
        if (config.directory() != null) {
            payload.put("directory", config.directory().toString());
        }
        payload.put("appliesOn", "restart");
        List<Map<String, Object>> pids = new ArrayList<>();
        for (PidView view : describe(config)) {
            Map<String, Object> pid = new LinkedHashMap<>();
            pid.put("pid", view.pid().pid());
            pid.put("name", view.name());
            pid.put("description", view.description());
            if (view.pid().file() != null) {
                pid.put("file", view.pid().file().toString());
            }
            pid.put("changed", view.changed());
            List<Map<String, Object>> attributes = new ArrayList<>();
            for (AttributeView attributeView : view.attributes()) {
                attributes.add(toJson(attributeView));
            }
            pid.put("attributes", attributes);
            pids.add(pid);
        }
        payload.put("pids", pids);
        payload.put("jvm", jvm(System.getProperties(), ManagementFactory.getRuntimeMXBean().getInputArguments()));
        return payload;
    }

    private static Map<String, Object> toJson(AttributeView view) {
        ValidatorConfiguration.Attribute attribute = view.attribute();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", attribute.id());
        json.put("name", view.name());
        json.put("description", view.description());
        json.put("type", ConfigProxy.typeName(attribute.type()));
        json.put("default", attribute.defaultValue());
        if (attribute.sensitive()) {
            json.put("configured", isSet(attribute.value()));
        } else {
            json.put("value", attribute.value());
        }
        json.put("source", attribute.source().label());
        json.put("changed", attribute.changed());
        return json;
    }

    /** The configuration with the names and descriptions of its metatype, attributes in declaration order. */
    static List<PidView> describe(ValidatorConfiguration config) {
        List<PidView> views = new ArrayList<>();
        for (ValidatorConfiguration.Pid pid : config.pids()) {
            MetatypeCatalog.Definition definition = MetatypeCatalog.load(pid.type());
            Map<String, MetatypeCatalog.Attribute> declared = new LinkedHashMap<>();
            if (definition != null) {
                for (MetatypeCatalog.Attribute attribute : definition.attributes) {
                    declared.put(attribute.id, attribute);
                }
            }
            List<String> order = new ArrayList<>(declared.keySet());
            List<AttributeView> attributes = new ArrayList<>();
            for (ValidatorConfiguration.Attribute attribute : pid.attributes()) {
                MetatypeCatalog.Attribute meta = declared.get(attribute.id());
                attributes.add(new AttributeView(attribute,
                    meta != null && !meta.name.isEmpty() ? meta.name : attribute.id(),
                    meta != null ? meta.description : ""));
            }
            attributes.sort(Comparator.comparingInt(a -> {
                int index = order.indexOf(a.attribute().id());
                return index >= 0 ? index : Integer.MAX_VALUE;
            }));
            views.add(new PidView(pid,
                definition != null ? definition.name : pid.type().getSimpleName(),
                definition != null ? definition.description : "",
                attributes));
        }
        return views;
    }

    /**
     * Settings that stay JVM options: system properties of Oak, Aeron, Agrona and logback, and the JVM's
     * own arguments. Credential-like values are redacted.
     */
    static Map<String, Object> jvm(Properties systemProperties, List<String> inputArguments) {
        Map<String, Object> properties = new TreeMap<>();
        for (String name : systemProperties.stringPropertyNames()) {
            for (String prefix : JVM_PROPERTY_PREFIXES) {
                if (name.startsWith(prefix)) {
                    properties.put(name, redact(name, systemProperties.getProperty(name)));
                    break;
                }
            }
        }
        List<String> arguments = new ArrayList<>();
        for (String argument : inputArguments) {
            int equals = argument.indexOf('=');
            arguments.add(argument.startsWith("-D") && equals > 0
                ? argument.substring(0, equals + 1) + redact(argument.substring(2, equals), argument.substring(equals + 1))
                : argument);
        }
        Map<String, Object> jvm = new LinkedHashMap<>();
        jvm.put("properties", properties);
        jvm.put("inputArguments", arguments);
        return jvm;
    }

    private static String redact(String name, String value) {
        return ValidatorConfiguration.isSensitive(name) ? "(redacted)" : value;
    }

    static boolean isSet(Object value) {
        if (value instanceof String[]) {
            return ((String[]) value).length > 0;
        }
        return value != null && !String.valueOf(value).trim().isEmpty();
    }
}

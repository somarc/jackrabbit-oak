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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds component property types (OSGi DS 112.8.2) without an OSGi runtime: an annotation
 * interface whose methods return the configured value, or the method's default.
 */
public final class ConfigProxy {

    private static final List<Class<?>> SUPPORTED_TYPES = Arrays.asList(
        String.class, boolean.class, int.class, long.class, String[].class);

    private ConfigProxy() {
    }

    /**
     * A configuration of {@code type} with the given properties, keyed by property name
     * ({@code tail.interval.ms} for {@code tail_interval_ms()}). Values are converted as in a
     * {@code .cfg.json} file.
     *
     * @throws IllegalArgumentException for an unknown property or a value of the wrong type
     */
    public static <A extends Annotation> A of(Class<A> type, Map<String, ?> properties) {
        Map<String, Method> byName = attributesByName(type);
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : properties.entrySet()) {
            Method method = byName.get(entry.getKey());
            if (method == null) {
                throw new IllegalArgumentException(type.getName() + " has no property " + entry.getKey());
            }
            values.put(entry.getKey(), convert(entry.getValue(), method.getReturnType(), entry.getKey()));
        }
        return create(type, values);
    }

    /** Every annotation default of {@code type}. */
    public static <A extends Annotation> A defaults(Class<A> type) {
        return create(type, Collections.emptyMap());
    }

    static <A extends Annotation> A create(Class<A> type, Map<String, Object> values) {
        Map<String, Method> byName = attributesByName(type);
        Map<Method, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, Method> entry : byName.entrySet()) {
            Object value = values.get(entry.getKey());
            resolved.put(entry.getValue(), value != null ? value : entry.getValue().getDefaultValue());
        }
        Object proxy = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) -> {
            if (resolved.containsKey(method)) {
                Object value = resolved.get(method);
                return value instanceof String[] ? ((String[]) value).clone() : value;
            }
            switch (method.getName()) {
                case "annotationType":
                    return type;
                case "hashCode":
                    return resolved.hashCode();
                case "equals":
                    return self == args[0];
                case "toString":
                    return "@" + type.getName();
                default:
                    throw new UnsupportedOperationException(method.toString());
            }
        });
        return type.cast(proxy);
    }

    /** The configurable methods of {@code type}, by property name, sorted by name. */
    static Map<String, Method> attributesByName(Class<?> type) {
        String prefix = prefix(type);
        List<Method> methods = new ArrayList<>();
        for (Method method : type.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && !Modifier.isStatic(method.getModifiers())) {
                if (!SUPPORTED_TYPES.contains(method.getReturnType())) {
                    throw new IllegalStateException(type.getName() + "." + method.getName()
                        + " returns an unsupported type " + method.getReturnType().getSimpleName());
                }
                methods.add(method);
            }
        }
        methods.sort(Comparator.comparing(Method::getName));
        Map<String, Method> byName = new LinkedHashMap<>();
        for (Method method : methods) {
            byName.put(prefix + propertyName(method.getName()), method);
        }
        return byName;
    }

    /**
     * The DS 1.4 mapping of a method name to a property name: {@code $_$} becomes {@code -},
     * {@code $$} becomes {@code $}, any other {@code $} is dropped, {@code __} becomes {@code _}
     * and {@code _} becomes {@code .}.
     */
    static String propertyName(String methodName) {
        StringBuilder name = new StringBuilder(methodName.length());
        for (int i = 0; i < methodName.length(); i++) {
            char c = methodName.charAt(i);
            boolean hasNext = i + 1 < methodName.length();
            if (c == '$') {
                if (methodName.startsWith("$_$", i)) {
                    name.append('-');
                    i += 2;
                } else if (hasNext && methodName.charAt(i + 1) == '$') {
                    name.append('$');
                    i++;
                }
            } else if (c == '_') {
                if (hasNext && methodName.charAt(i + 1) == '_') {
                    name.append('_');
                    i++;
                } else {
                    name.append('.');
                }
            } else {
                name.append(c);
            }
        }
        return name.toString();
    }

    /** Converts a JSON value to the attribute's type: strict, so a typo fails instead of reading as a default. */
    static Object convert(Object raw, Class<?> type, String key) {
        if (raw == null) {
            return null;
        }
        if (type == String[].class) {
            List<?> items = raw instanceof List ? (List<?>) raw : Collections.singletonList(raw);
            String[] result = new String[items.size()];
            for (int i = 0; i < result.length; i++) {
                result[i] = (String) convert(items.get(i), String.class, key);
                if (result[i] == null) {
                    throw invalid(key, raw, "a list of strings");
                }
            }
            return result;
        }
        if (raw instanceof List) {
            List<?> items = (List<?>) raw;
            if (items.size() != 1) {
                throw invalid(key, raw, "a single value");
            }
            return convert(items.get(0), type, key);
        }
        if (raw instanceof Map) {
            throw invalid(key, raw, "a single value");
        }
        if (type == String.class) {
            return raw instanceof BigDecimal ? ((BigDecimal) raw).toPlainString() : String.valueOf(raw);
        }
        if (type == boolean.class) {
            if (raw instanceof Boolean) {
                return raw;
            }
            String text = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(text) || "false".equals(text)) {
                return Boolean.valueOf(text);
            }
            throw invalid(key, raw, "true or false");
        }
        long value;
        try {
            if (raw instanceof Long || raw instanceof Integer) {
                value = ((Number) raw).longValue();
            } else if (raw instanceof BigDecimal) {
                value = ((BigDecimal) raw).longValueExact();
            } else if (raw instanceof String) {
                value = Long.parseLong(((String) raw).trim());
            } else {
                throw invalid(key, raw, "a whole number");
            }
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalid(key, raw, "a whole number");
        }
        if (type == int.class) {
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw invalid(key, raw, "a whole number between " + Integer.MIN_VALUE + " and " + Integer.MAX_VALUE);
            }
            return (int) value;
        }
        return value;
    }

    /** The type name the OSGi metatype uses for {@code type}. */
    public static String typeName(Class<?> type) {
        if (type == boolean.class) {
            return "Boolean";
        }
        if (type == int.class) {
            return "Integer";
        }
        if (type == long.class) {
            return "Long";
        }
        return type == String[].class ? "String[]" : "String";
    }

    private static String prefix(Class<?> type) {
        try {
            Field field = type.getField("PREFIX_");
            Object value = field.get(null);
            return value instanceof String ? (String) value : "";
        } catch (NoSuchFieldException e) {
            return "";
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static IllegalArgumentException invalid(String key, Object raw, String expected) {
        return new IllegalArgumentException(key + " must be " + expected + ", not " + raw);
    }
}

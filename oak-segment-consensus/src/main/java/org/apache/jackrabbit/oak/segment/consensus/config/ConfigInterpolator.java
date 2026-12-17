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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

/**
 * Resolves the placeholders of the Felix Configuration Admin interpolation plugin in a string value:
 * {@code $[env:NAME]} reads an environment variable and {@code $[secret:name]} reads the file
 * {@code name} of the secrets directory. {@code ;default=value} applies when the variable or file
 * is missing; {@code ;type=} is accepted and ignored, because values are converted to the
 * attribute's type. A missing variable or secret without a default is an error, never left as text.
 */
final class ConfigInterpolator {

    enum Reference { ENV, SECRET }

    record Result(String value, Set<Reference> references) {
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\[(env|secret):([^;\\]]*)((?:;[^\\]]*)?)\\]");
    private static final Pattern SECRET_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    private final Function<String, String> environment;
    @Nullable
    private final Path secretsDirectory;

    ConfigInterpolator(Function<String, String> environment, @Nullable Path secretsDirectory) {
        this.environment = environment;
        this.secretsDirectory = secretsDirectory;
    }

    Result interpolate(String value) {
        Matcher matcher = PLACEHOLDER.matcher(value);
        Set<Reference> references = EnumSet.noneOf(Reference.class);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            Reference kind = "env".equals(matcher.group(1)) ? Reference.ENV : Reference.SECRET;
            String name = matcher.group(2).trim();
            String fallback = defaultValue(matcher.group(3), matcher.group());
            String resolved = kind == Reference.ENV ? environment.apply(name) : readSecret(name);
            if (resolved == null) {
                if (fallback == null) {
                    throw new IllegalArgumentException(kind == Reference.ENV
                        ? "environment variable " + name + " is not set"
                        : "secret " + name + " is missing" + (secretsDirectory == null ? " (no --secrets directory)" : ""));
                }
                resolved = fallback;
            }
            references.add(kind);
            matcher.appendReplacement(result, Matcher.quoteReplacement(resolved));
        }
        matcher.appendTail(result);
        return new Result(result.toString(), references);
    }

    @Nullable
    private static String defaultValue(String directives, String placeholder) {
        String fallback = null;
        for (String directive : directives.split(";")) {
            if (directive.isEmpty() || directive.startsWith("type=")) {
                continue;
            }
            if (!directive.startsWith("default=")) {
                throw new IllegalArgumentException("unknown directive '" + directive + "' in " + placeholder);
            }
            fallback = directive.substring("default=".length());
        }
        return fallback;
    }

    @Nullable
    private String readSecret(String name) {
        if (secretsDirectory == null) {
            return null;
        }
        if (!SECRET_NAME.matcher(name).matches() || name.startsWith(".")) {
            throw new IllegalArgumentException("invalid secret name '" + name + "'");
        }
        Path file = secretsDirectory.resolve(name);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String secret = Files.readString(file, StandardCharsets.UTF_8);
            return secret.endsWith("\r\n") ? secret.substring(0, secret.length() - 2)
                : secret.endsWith("\n") ? secret.substring(0, secret.length() - 1) : secret;
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot read secret " + name + ": " + e.getMessage(), e);
        }
    }
}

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
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig;
import org.apache.jackrabbit.oak.segment.consensus.binarygc.BinaryGcTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.federation.FederationTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.gc.RevisionGcTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.queue.ProposalQueueTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.sharding.ShardingTuningConfig;
import org.apache.jackrabbit.oak.segment.http.server.RateLimiterTuningConfig;
import org.apache.jackrabbit.oak.segment.http.server.binary.BlobUrlTuningConfig;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The validator's configuration: one typed component property type per PID, read from
 * {@code <PID>.cfg.json} files (the Felix and Sling Configurator format) and falling back to each
 * attribute's default. The PID of a configuration is the name of its annotation type. Values are
 * read once at startup; changes apply on restart.
 */
public final class ValidatorConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ValidatorConfiguration.class);

    /** Every PID this validator reads, in the order the console lists them. */
    public static final List<Class<? extends Annotation>> TYPES = List.of(
        AeronClusterConfig.class,
        NodeRuntimeTuningConfig.class,
        TokenAuthTuningConfig.class,
        HttpTlsTuningConfig.class,
        RateLimiterTuningConfig.class,
        RuntimeUiTuningConfig.class,
        StorageBackendTuningConfig.class,
        BlobUrlTuningConfig.class,
        BlockchainConfigTuningConfig.class,
        ProposalQueueTuningConfig.class,
        FileStoreFlushTuningConfig.class,
        RevisionGcTuningConfig.class,
        BinaryGcTuningConfig.class,
        ShardingTuningConfig.class,
        FederationTuningConfig.class);

    public static final String FILE_SUFFIX = ".cfg.json";

    /** Attributes whose value is never reported or logged. */
    private static final Pattern SENSITIVE = Pattern.compile(
        "(?i).*(token|password|passphrase|secret|connection\\.string|access\\.key|rpc\\.url).*|keys");

    /**
     * Validator settings once read from {@code -D} options: a prefix ends with a dot. Oak's and Aeron's own
     * system properties ({@link #LIBRARY_PROPERTIES}) are still read by those libraries.
     */
    private static final List<String> REMOVED_PROPERTIES = List.of(
        "consensus.", "aeron.cluster.nodeId", "aeron.cluster.hostnames", "aeron.cluster.basePort", "aeron.dir.name",
        "http.port", "http.bind.host", "tls.", "rate.limit.", "wallet.keystore.path", "validator.wallet.passphrase",
        "oak.validator.auth.", "oak.consensus.", "oak.blockchain.", "oak.proposal.", "oak.cluster.", "oak.aeron.",
        "oak.health.", "oak.http.", "oak.dashboard.", "oak.filestore.flush.", "oak.gc.", "oak.blob.",
        "oak.segment.backend", "oak.segment.aws.", "oak.segment.azure.", "oak.sharding.", "oak.federation.");

    private static final List<String> LIBRARY_PROPERTIES = List.of(
        "oak.gc.backoff", "oak.blob.fileCache.", "oak.segment.aws.lock.", "oak.segment.azure.lock.");

    public enum Source {
        DEFAULT, FILE, ENV, SECRET;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** One attribute: its property name, type, default, effective value and where the value came from. */
    public record Attribute(String id, Class<?> type, Object defaultValue, Object value, Source source) {

        public boolean changed() {
            return !Objects.deepEquals(value, defaultValue);
        }

        public boolean sensitive() {
            return isSensitive(id);
        }
    }

    /** One PID: its configuration type, the file it was read from (null when none) and its attributes. */
    public record Pid(String pid, Class<? extends Annotation> type, @Nullable Path file, List<Attribute> attributes) {
    }

    private static volatile ValidatorConfiguration current = defaults();

    @Nullable
    private final Path directory;
    private final Map<Class<?>, Object> configs = new LinkedHashMap<>();
    private final List<Pid> pids = new ArrayList<>();

    private ValidatorConfiguration(@Nullable Path directory,
                                   Map<Class<?>, Path> files,
                                   Map<Class<?>, Map<String, Object>> values,
                                   Map<Class<?>, Map<String, Source>> sources) {
        this.directory = directory;
        for (Class<? extends Annotation> type : TYPES) {
            Map<String, Object> typeValues = values.getOrDefault(type, Collections.emptyMap());
            Map<String, Source> typeSources = sources.getOrDefault(type, Collections.emptyMap());
            configs.put(type, ConfigProxy.create(type, typeValues));
            List<Attribute> attributes = new ArrayList<>();
            for (Map.Entry<String, Method> entry : ConfigProxy.attributesByName(type).entrySet()) {
                String id = entry.getKey();
                Object defaultValue = entry.getValue().getDefaultValue();
                Object value = typeValues.containsKey(id) ? typeValues.get(id) : defaultValue;
                attributes.add(new Attribute(id, entry.getValue().getReturnType(), defaultValue, value,
                    typeSources.getOrDefault(id, Source.DEFAULT)));
            }
            pids.add(new Pid(pid(type), type, files.get(type), Collections.unmodifiableList(attributes)));
        }
    }

    /** The configuration this process runs with: every default until {@link #install} is called. */
    @NotNull
    public static ValidatorConfiguration current() {
        return current;
    }

    public static void install(@NotNull ValidatorConfiguration configuration) {
        current = Objects.requireNonNull(configuration);
    }

    /** Every attribute at its default. */
    public static ValidatorConfiguration defaults() {
        return new ValidatorConfiguration(null, Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * A configuration with the given properties per type, as if read from files; everything else at its default.
     *
     * @throws IllegalArgumentException for an unknown type, property or a value of the wrong type
     */
    public static ValidatorConfiguration of(Map<Class<? extends Annotation>, ? extends Map<String, ?>> properties) {
        Map<Class<?>, Map<String, Object>> values = new LinkedHashMap<>();
        Map<Class<?>, Map<String, Source>> sources = new LinkedHashMap<>();
        for (Map.Entry<Class<? extends Annotation>, ? extends Map<String, ?>> entry : properties.entrySet()) {
            Class<? extends Annotation> type = entry.getKey();
            if (!TYPES.contains(type)) {
                throw new IllegalArgumentException("Not a validator configuration: " + type.getName());
            }
            Map<String, Method> attributes = ConfigProxy.attributesByName(type);
            for (Map.Entry<String, ?> property : entry.getValue().entrySet()) {
                Method method = attributes.get(property.getKey());
                if (method == null) {
                    throw new IllegalArgumentException(pid(type) + " has no property " + property.getKey());
                }
                values.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(property.getKey(),
                    ConfigProxy.convert(property.getValue(), method.getReturnType(), property.getKey()));
                sources.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(property.getKey(), Source.FILE);
            }
        }
        return new ValidatorConfiguration(null, Collections.emptyMap(), values, sources);
    }

    /**
     * Reads every {@code <PID>.cfg.json} file of {@code directory}. String values may use
     * {@code $[env:NAME]} and {@code $[secret:name]} (see {@link ConfigInterpolator}).
     *
     * @param required whether a missing directory is an error; otherwise it means every default
     * @throws IllegalArgumentException listing every problem: an unknown PID or property, malformed JSON,
     *                                  a value of the wrong type, or a missing variable or secret
     */
    public static ValidatorConfiguration load(Path directory, boolean required, Function<String, String> environment,
                                              @Nullable Path secretsDirectory) {
        Map<Class<?>, Path> files = new LinkedHashMap<>();
        Map<Class<?>, Map<String, Object>> values = new LinkedHashMap<>();
        Map<Class<?>, Map<String, Source>> sources = new LinkedHashMap<>();
        if (!Files.isDirectory(directory)) {
            if (required) {
                throw new IllegalArgumentException("Configuration directory does not exist: " + directory);
            }
            log.info("No configuration directory {}: every setting is at its default", directory);
            return new ValidatorConfiguration(directory, files, values, sources);
        }
        Map<String, Class<? extends Annotation>> byPid = new LinkedHashMap<>();
        for (Class<? extends Annotation> type : TYPES) {
            byPid.put(pid(type), type);
        }
        ConfigInterpolator interpolator = new ConfigInterpolator(environment, secretsDirectory);
        List<String> errors = new ArrayList<>();
        for (Path file : list(directory)) {
            String name = file.getFileName().toString();
            if (!name.endsWith(FILE_SUFFIX)) {
                if (name.endsWith(".cfg") || name.endsWith(".config") || name.endsWith(".json")) {
                    log.warn("Ignoring {}: only <PID>{} files are read", file, FILE_SUFFIX);
                }
                continue;
            }
            Class<? extends Annotation> type = byPid.get(name.substring(0, name.length() - FILE_SUFFIX.length()));
            if (type == null) {
                errors.add(name + ": unknown PID; the PIDs are " + String.join(", ", byPid.keySet()));
                continue;
            }
            Map<String, Object> typeValues = new LinkedHashMap<>();
            Map<String, Source> typeSources = new LinkedHashMap<>();
            if (read(type, file, interpolator, typeValues, typeSources, errors)) {
                files.put(type, file);
                values.put(type, typeValues);
                sources.put(type, typeSources);
                log.info("Configuration {}: {} from {}", pid(type), new TreeSet<>(typeValues.keySet()), file);
            }
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid configuration in " + directory + ":\n  - "
                + String.join("\n  - ", errors));
        }
        return new ValidatorConfiguration(directory, files, values, sources);
    }

    private static boolean read(Class<? extends Annotation> type, Path file, ConfigInterpolator interpolator,
                                Map<String, Object> values, Map<String, Source> sources, List<String> errors) {
        String name = file.getFileName().toString();
        Map<String, Object> json;
        try {
            json = JsonParser.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            errors.add(name + ": not a JSON object (" + e.getMessage() + ")");
            return false;
        }
        Map<String, Method> attributes = ConfigProxy.attributesByName(type);
        int errorCount = errors.size();
        for (Map.Entry<String, Object> entry : json.entrySet()) {
            String key = withoutTypeHint(entry.getKey());
            Method method = attributes.get(key);
            if (method == null) {
                errors.add(name + ": unknown property " + key);
                continue;
            }
            if (entry.getValue() == null) {
                continue;
            }
            try {
                Source[] source = {Source.FILE};
                Object raw = interpolate(entry.getValue(), interpolator, source);
                values.put(key, ConfigProxy.convert(raw, method.getReturnType(), key));
                sources.put(key, source[0]);
            } catch (IllegalArgumentException e) {
                errors.add(name + ": " + (e.getMessage().startsWith(key) ? "" : key + ": ") + e.getMessage());
            }
        }
        return errors.size() == errorCount;
    }

    private static Object interpolate(Object raw, ConfigInterpolator interpolator, Source[] source) {
        if (raw instanceof String) {
            ConfigInterpolator.Result result = interpolator.interpolate((String) raw);
            if (result.references().contains(ConfigInterpolator.Reference.SECRET)) {
                source[0] = Source.SECRET;
            } else if (result.references().contains(ConfigInterpolator.Reference.ENV) && source[0] != Source.SECRET) {
                source[0] = Source.ENV;
            }
            return result.value();
        }
        if (raw instanceof List) {
            List<Object> items = new ArrayList<>();
            for (Object item : (List<?>) raw) {
                items.add(interpolate(item, interpolator, source));
            }
            return items;
        }
        return raw;
    }

    /** Felix {@code .cfg.json} keys may carry a type hint, {@code "port:Integer"}; values are converted by attribute type. */
    private static String withoutTypeHint(String key) {
        int colon = key.lastIndexOf(':');
        return colon > 0 ? key.substring(0, colon) : key;
    }

    private static List<Path> list(Path directory) {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                if (Files.isRegularFile(file)) {
                    files.add(file);
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read configuration directory " + directory + ": " + e.getMessage(), e);
        }
        Collections.sort(files);
        return files;
    }

    /**
     * Fails when a validator setting is still passed as a {@code -D} option: they are read only from
     * configuration files now, so the option would be ignored.
     */
    public static void rejectRemovedSystemProperties(Properties properties) {
        List<String> removed = new ArrayList<>();
        for (String name : properties.stringPropertyNames()) {
            if (matches(REMOVED_PROPERTIES, name) && !matches(LIBRARY_PROPERTIES, name)) {
                removed.add(name);
            }
        }
        if (!removed.isEmpty()) {
            Collections.sort(removed);
            throw new IllegalStateException("Validator settings are no longer read from -D options: " + removed
                + ". Set them in <PID>" + FILE_SUFFIX + " files of the --config directory.");
        }
    }

    private static boolean matches(List<String> names, String name) {
        for (String candidate : names) {
            if (candidate.endsWith(".") ? name.startsWith(candidate) : name.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a value of this name is a credential, never reported or logged. */
    public static boolean isSensitive(String name) {
        return SENSITIVE.matcher(name).matches();
    }

    public static String pid(Class<?> type) {
        return type.getName();
    }

    public <A extends Annotation> A get(Class<A> type) {
        Object config = configs.get(type);
        if (config == null) {
            throw new IllegalArgumentException("Not a validator configuration: " + type.getName());
        }
        return type.cast(config);
    }

    public List<Pid> pids() {
        return Collections.unmodifiableList(pids);
    }

    public Pid pidOf(Class<? extends Annotation> type) {
        for (Pid pid : pids) {
            if (pid.type() == type) {
                return pid;
            }
        }
        throw new IllegalArgumentException("Not a validator configuration: " + type.getName());
    }

    /** The directory the files were read from; null for {@link #defaults()} and {@link #of}. */
    @Nullable
    public Path directory() {
        return directory;
    }
}

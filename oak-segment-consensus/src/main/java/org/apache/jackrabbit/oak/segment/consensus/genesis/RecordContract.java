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
package org.apache.jackrabbit.oak.segment.consensus.genesis;

import org.apache.jackrabbit.oak.api.Blob;
import org.apache.jackrabbit.oak.api.PropertyState;
import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.plugins.memory.EmptyNodeState;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.segment.http.server.util.JsonParser;
import org.apache.jackrabbit.oak.spi.state.NodeBuilder;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How a write is stored, as genesis publishes it: JCR's own properties where the spec defines one, provenance under
 * {@code oak:}, payload fields as typed properties, bytes in an {@code nt:file} child. Admission and every member's
 * apply call the same code, and the only state it reads is genesis, so all members store the same record.
 */
public final class RecordContract {

    public static final String CONTENT_TYPE = "contentType";
    public static final String MESSAGE = "oak:message";
    public static final String SIGNATURE = "oak:signature";
    public static final String ORGANIZATION = "oak:organization";
    public static final String PROPOSAL_ID = "oak:proposalId";
    public static final String CONTENT_COUNT = "oak:contentCount";
    public static final String TOTAL_WRITES = "oak:totalWrites";
    public static final String FILE = "file";

    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Set<String> RESERVED_FIELDS = Set.of(CONTENT_TYPE, FILE);
    private static final int MAX_DEPTH = 4;
    private static final DateTimeFormatter JCR_DATE =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private RecordContract() {
    }

    /** The collection a record of {@code contentType} is stored in: its genesis shape's, else the contentType itself. */
    public static String collection(@Nullable NodeState root, String contentType) {
        NodeState shape = shape(root, contentType);
        return shape != null ? shape.getProperty("collection").getValue(Type.STRING) : contentType;
    }

    /** A log time as a JCR {@code DATE} value: UTC, millisecond precision. */
    public static String date(long epochMillis) {
        return JCR_DATE.format(Instant.ofEpochMilli(Math.max(0L, epochMillis)));
    }

    /** A {@code DATE} property of {@code node} as epoch millis, or null when it is absent. */
    public static @Nullable Long millis(NodeState node, String dateProperty) {
        PropertyState property = node.getProperty(dateProperty);
        return property != null && property.getType() == Type.DATE
            ? Instant.parse(property.getValue(Type.DATE)).toEpochMilli() : null;
    }

    /** The validator-stamped properties of a record applied at {@code appliedAt}, signed by {@code signer}. */
    public static void stamp(NodeBuilder record, String contentType, String message, String signature, String signer,
                             @Nullable String organization, @Nullable String proposalId, long appliedAt) {
        String created = date(appliedAt);
        record.setProperty("jcr:primaryType", WalletPathUtil.RECORD_TYPE, Type.NAME);
        record.setProperty(CONTENT_TYPE, contentType);
        record.setProperty("jcr:created", created, Type.DATE);
        record.setProperty("jcr:createdBy", signer);
        record.setProperty("jcr:lastModified", created, Type.DATE);
        record.setProperty("jcr:lastModifiedBy", signer);
        record.setProperty(MESSAGE, message);
        record.setProperty(SIGNATURE, signature);
        if (organization != null && !organization.isEmpty()) {
            record.setProperty(ORGANIZATION, organization);
        }
        if (proposalId != null && !proposalId.isEmpty()) {
            record.setProperty(PROPOSAL_ID, proposalId);
        }
    }

    /** Puts a record's bytes in its {@code file} child, the shape Sling and JCR tools serve as a file. */
    public static void file(NodeBuilder record, Blob blob, @Nullable String mimeType, long appliedAt) {
        String created = date(appliedAt);
        NodeBuilder file = record.child(FILE);
        file.setProperty("jcr:primaryType", "nt:file", Type.NAME);
        file.setProperty("jcr:created", created, Type.DATE);
        NodeBuilder content = file.child("jcr:content");
        content.setProperty("jcr:primaryType", "oak:Resource", Type.NAME);
        content.setProperty("jcr:data", blob, Type.BINARY);
        content.setProperty("jcr:mimeType", mimeType != null && !mimeType.isEmpty() ? mimeType : "application/octet-stream");
        content.setProperty("jcr:lastModified", created, Type.DATE);
    }

    /**
     * Projects a JSON object message {@code {"title": ..., "payload": {...}}} onto the record: the title as
     * {@code jcr:title}, payload fields as typed properties. Fields its genesis shape declares take the declared type;
     * others take their JSON type, and nested objects become child nodes. A message that is not a JSON object is
     * stored only verbatim.
     *
     * @throws MutationRejectedException if a field name is invalid or reserved, or a value does not fit its type
     */
    public static void project(@Nullable NodeState root, String contentType, String message, NodeBuilder record) {
        Map<String, Object> json;
        try {
            json = JsonParser.parseObject(message.trim());
        } catch (IllegalArgumentException e) {
            return;
        }
        if (json.get("title") instanceof String) {
            record.setProperty("jcr:title", (String) json.get("title"));
        }
        Object payload = json.get("payload");
        if (payload == null) {
            return;
        }
        if (!(payload instanceof Map)) {
            throw new MutationRejectedException("payload must be a JSON object");
        }
        NodeState shape = shape(root, contentType);
        Map<String, String> declared = shape != null ? declaredTypes(root, shape) : Map.of();
        writeFields(record, (Map<?, ?>) payload, declared, 1);
    }

    /** The reason a message cannot be stored as a record of {@code contentType}, or null. */
    public static @Nullable String validate(@Nullable NodeState root, String contentType, String message) {
        try {
            project(root, contentType, message, EmptyNodeState.EMPTY_NODE.builder());
            return null;
        } catch (MutationRejectedException e) {
            return e.getMessage();
        }
    }

    private static void writeFields(NodeBuilder node, Map<?, ?> fields, Map<String, String> declared, int depth) {
        for (Map.Entry<?, ?> entry : fields.entrySet()) {
            String name = String.valueOf(entry.getKey());
            if (!FIELD_NAME.matcher(name).matches()) {
                throw new MutationRejectedException("field name " + name + " must match " + FIELD_NAME.pattern());
            }
            if (depth == 1 && RESERVED_FIELDS.contains(name)) {
                throw new MutationRejectedException("field name " + name + " is reserved");
            }
            Object value = entry.getValue();
            String type = depth == 1 ? declared.get(name) : null;
            if (value == null) {
                continue;
            }
            if (type != null) {
                writeDeclared(node, name, type, value);
            } else if (value instanceof Map) {
                if (depth >= MAX_DEPTH) {
                    throw new MutationRejectedException("field " + name + " nests deeper than " + MAX_DEPTH + " levels");
                }
                NodeBuilder child = node.child(name);
                child.setProperty("jcr:primaryType", WalletPathUtil.RECORD_TYPE, Type.NAME);
                writeFields(child, (Map<?, ?>) value, Map.of(), depth + 1);
            } else {
                writeGeneric(node, name, value);
            }
        }
    }

    private static void writeDeclared(NodeBuilder node, String name, String type, Object value) {
        switch (type) {
            case "String":
                node.setProperty(name, require(name, type, value, String.class));
                break;
            case "Long":
                node.setProperty(name, require(name, type, value, Long.class));
                break;
            case "Boolean":
                node.setProperty(name, require(name, type, value, Boolean.class));
                break;
            case "Date":
                node.setProperty(name, date(name, require(name, type, value, String.class)), Type.DATE);
                break;
            case "String[]":
                List<String> values = new ArrayList<>();
                for (Object item : require(name, type, value, List.class)) {
                    values.add(require(name, type, item, String.class));
                }
                node.setProperty(name, values, Type.STRINGS);
                break;
            default:
                throw new IllegalStateException("genesis declares unknown field type " + type);
        }
    }

    private static void writeGeneric(NodeBuilder node, String name, Object value) {
        if (value instanceof String) {
            node.setProperty(name, (String) value);
        } else if (value instanceof Long) {
            node.setProperty(name, (Long) value);
        } else if (value instanceof Boolean) {
            node.setProperty(name, (Boolean) value);
        } else if (value instanceof BigDecimal) {
            node.setProperty(name, (BigDecimal) value, Type.DECIMAL);
        } else if (value instanceof List) {
            writeArray(node, name, (List<?>) value);
        } else {
            throw new MutationRejectedException("field " + name + " has an unsupported value");
        }
    }

    private static void writeArray(NodeBuilder node, String name, List<?> items) {
        if (items.stream().allMatch(String.class::isInstance)) {
            node.setProperty(name, items.stream().map(String.class::cast).toList(), Type.STRINGS);
        } else if (items.stream().allMatch(Long.class::isInstance)) {
            node.setProperty(name, items.stream().map(Long.class::cast).toList(), Type.LONGS);
        } else if (items.stream().allMatch(Boolean.class::isInstance)) {
            node.setProperty(name, items.stream().map(Boolean.class::cast).toList(), Type.BOOLEANS);
        } else if (items.stream().allMatch(item -> item instanceof Long || item instanceof BigDecimal)) {
            node.setProperty(name, items.stream().map(item -> item instanceof Long
                ? BigDecimal.valueOf((Long) item) : (BigDecimal) item).toList(), Type.DECIMALS);
        } else {
            throw new MutationRejectedException("field " + name + " must be an array of one scalar type");
        }
    }

    private static <T> T require(String name, String type, Object value, Class<T> javaType) {
        if (!javaType.isInstance(value)) {
            throw new MutationRejectedException("field " + name + " must be " + type);
        }
        return javaType.cast(value);
    }

    private static String date(String name, String value) {
        try {
            Instant instant = OffsetDateTime.parse(value).toInstant();
            if (instant.getNano() % 1_000_000 != 0) {
                throw new MutationRejectedException("field " + name + " must be a Date with at most millisecond precision");
            }
            return JCR_DATE.format(instant);
        } catch (DateTimeParseException e) {
            throw new MutationRejectedException("field " + name + " must be an ISO-8601 Date with an offset, e.g. "
                + "2026-01-01T00:00:00.000Z");
        }
    }

    private static @Nullable NodeState shape(@Nullable NodeState root, String contentType) {
        if (root == null || contentType == null || contentType.isEmpty()) {
            return null;
        }
        NodeState shape = CanonicalGenesisContent.getGenesisNode(root).getChildNode("shapes").getChildNode(contentType);
        return shape.hasProperty("collection") ? shape : null;
    }

    private static Map<String, String> declaredTypes(NodeState root, NodeState shape) {
        Map<String, String> types = new HashMap<>();
        NodeState record = CanonicalGenesisContent.getGenesisNode(root).getChildNode("shapes").getChildNode("record");
        for (NodeState fields : List.of(record.getChildNode("fields"), shape.getChildNode("fields"))) {
            for (String field : fields.getChildNodeNames()) {
                PropertyState type = fields.getChildNode(field).getProperty("type");
                if (type != null) {
                    types.put(field, type.getValue(Type.STRING));
                }
            }
        }
        return types;
    }
}

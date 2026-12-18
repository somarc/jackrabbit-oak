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

import org.apache.jackrabbit.oak.segment.http.server.util.JsonParser;

import java.util.List;
import java.util.Map;

import static org.apache.jackrabbit.oak.segment.consensus.aeron.AeronIngressPayloadSupport.appendOptional;
import static org.apache.jackrabbit.oak.segment.consensus.aeron.AeronIngressPayloadSupport.escapeJson;

final class AeronIngressControlPayloadBuilder {

    // Stamped on every command that changes the Oak store, like writes and deletes (AeronIngressWritePayloadBuilder),
    // so that a member in another payment mode stops instead of applying it. Null stamps nothing.
    private final String paymentMode;

    AeronIngressControlPayloadBuilder() {
        this(null);
    }

    AeronIngressControlPayloadBuilder(String paymentMode) {
        this.paymentMode = paymentMode;
    }

    AeronEncodedMessage buildBinaryRelease(long markedAtPosition, long maxLastModified, List<String> blobIds) {
        StringBuilder json = new StringBuilder();
        json.append("{\"markedAtPosition\":").append(markedAtPosition);
        json.append(",\"maxLastModified\":").append(maxLastModified);
        json.append(",\"blobIds\":[");
        for (int i = 0; i < blobIds.size(); i++) {
            json.append(i == 0 ? "\"" : ",\"").append(escapeJson(blobIds.get(i))).append("\"");
        }
        json.append("]");
        appendOptional(json, "paymentMode", paymentMode);
        json.append("}");
        return AeronIngressPayloadSupport.encode(SimpleMessageHeader.TEMPLATE_ID_BINARY_RELEASE, json.toString());
    }

    /** A CHARTER or DIRECTORY_UPDATE command, its JSON object stamped with the payment mode. */
    AeronEncodedMessage buildFederation(int templateId, String json) {
        if (paymentMode == null) {
            return AeronIngressPayloadSupport.encode(templateId, json);
        }
        Map<String, Object> command = JsonParser.parseObject(json);
        command.put("paymentMode", paymentMode);
        return AeronIngressPayloadSupport.encode(templateId, JsonParser.toJson(command));
    }

    AeronEncodedMessage buildSegmentPersisted(String proposalId,
                                              int memberId,
                                              boolean success,
                                              String durableHead,
                                              String error) {
        StringBuilder json = new StringBuilder();
        json.append("{");
        json.append("\"proposalId\":\"").append(escapeJson(proposalId)).append("\",");
        json.append("\"memberId\":").append(memberId).append(",");
        json.append("\"success\":").append(success);
        appendOptional(json, "durableHead", durableHead);
        appendOptional(json, "error", error);
        json.append("}");
        return AeronIngressPayloadSupport.encode(SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED, json.toString());
    }
}

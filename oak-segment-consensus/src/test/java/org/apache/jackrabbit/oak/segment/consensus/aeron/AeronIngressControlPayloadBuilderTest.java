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

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AeronIngressControlPayloadBuilderTest {

    private final AeronIngressControlPayloadBuilder builder = new AeronIngressControlPayloadBuilder();

    @Test
    public void durabilityMessagesEncodeOptionalFields() {
        AeronEncodedMessage persisted = builder.buildSegmentPersisted("proposal-1", 4, false, "head-1", "disk full");
        AeronEncodedMessage withoutError = builder.buildSegmentPersisted("proposal-1", 5, true, "head-2", null);

        assertEquals(SimpleMessageHeader.TEMPLATE_ID_SEGMENT_PERSISTED, persisted.templateId);
        assertTrue(persisted.json.contains("\"memberId\":4"));
        assertTrue(persisted.json.contains("\"error\":\"disk full\""));
        assertTrue(withoutError.json.contains("\"durableHead\":\"head-2\""));
        assertFalse(withoutError.json.contains("\"error\""));
        assertPayloadMatches(persisted);
        assertPayloadMatches(withoutError);
    }

    @Test
    public void storeCommandsCarryThePaymentMode() {
        AeronIngressControlPayloadBuilder leader = new AeronIngressControlPayloadBuilder("mock");
        String charter = "{\"charter\":{\"chainId\":0,\"mode\":\"mock\"}}";

        AeronEncodedMessage release = leader.buildBinaryRelease(64L, 7L, List.of("a", "b"));
        AeronEncodedMessage stamped = leader.buildFederation(SimpleMessageHeader.TEMPLATE_ID_CHARTER, charter);
        AeronEncodedMessage directory = leader.buildFederation(SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE,
            "{\"directory\":{}}");

        assertEquals("{\"markedAtPosition\":64,\"maxLastModified\":7,\"blobIds\":[\"a\",\"b\"],"
            + "\"paymentMode\":\"mock\"}", release.json);
        assertEquals(SimpleMessageHeader.TEMPLATE_ID_CHARTER, stamped.templateId);
        assertEquals("{\"charter\":{\"chainId\":0,\"mode\":\"mock\"},\"paymentMode\":\"mock\"}", stamped.json);
        assertEquals(SimpleMessageHeader.TEMPLATE_ID_DIRECTORY_UPDATE, directory.templateId);
        assertEquals("{\"directory\":{},\"paymentMode\":\"mock\"}", directory.json);
        assertPayloadMatches(release);
        assertPayloadMatches(stamped);
        assertPayloadMatches(directory);
    }

    @Test
    public void withoutAPaymentModeNothingIsStamped() {
        String charter = "{\"charter\":{\"mode\":\"mock\"}}";
        assertFalse(builder.buildBinaryRelease(64L, 7L, List.of()).json.contains("paymentMode"));
        assertEquals(charter, builder.buildFederation(SimpleMessageHeader.TEMPLATE_ID_CHARTER, charter).json);
    }

    private static void assertPayloadMatches(AeronEncodedMessage encoded) {
        SimpleMessageHeader.HeaderInfo header = SimpleMessageHeader.decode(encoded.buffer, 0);
        byte[] payload = new byte[encoded.totalLength - SimpleMessageHeader.ENCODED_LENGTH];
        encoded.buffer.getBytes(SimpleMessageHeader.ENCODED_LENGTH, payload);
        assertEquals(encoded.templateId, header.templateId);
        assertEquals(payload.length, header.blockLength);
        assertEquals(encoded.json, new String(payload, StandardCharsets.UTF_8));
    }
}

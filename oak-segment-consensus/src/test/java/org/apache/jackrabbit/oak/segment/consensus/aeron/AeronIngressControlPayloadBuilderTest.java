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

    private static void assertPayloadMatches(AeronEncodedMessage encoded) {
        SimpleMessageHeader.HeaderInfo header = SimpleMessageHeader.decode(encoded.buffer, 0);
        byte[] payload = new byte[encoded.totalLength - SimpleMessageHeader.ENCODED_LENGTH];
        encoded.buffer.getBytes(SimpleMessageHeader.ENCODED_LENGTH, payload);
        assertEquals(encoded.templateId, header.templateId);
        assertEquals(payload.length, header.blockLength);
        assertEquals(encoded.json, new String(payload, StandardCharsets.UTF_8));
    }
}

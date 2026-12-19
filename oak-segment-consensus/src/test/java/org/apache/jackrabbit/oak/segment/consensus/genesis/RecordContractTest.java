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

import org.apache.jackrabbit.oak.InitialContent;
import org.apache.jackrabbit.oak.OakInitializer;
import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.plugins.memory.ArrayBasedBlob;
import org.apache.jackrabbit.oak.plugins.memory.EmptyNodeState;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.plugins.name.NamespaceEditorProvider;
import org.apache.jackrabbit.oak.plugins.nodetype.TypeEditorProvider;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.apache.jackrabbit.oak.segment.consensus.validation.MutationRejectedException;
import org.apache.jackrabbit.oak.spi.commit.CommitInfo;
import org.apache.jackrabbit.oak.spi.commit.CompositeEditorProvider;
import org.apache.jackrabbit.oak.spi.commit.EditorHook;
import org.apache.jackrabbit.oak.spi.commit.EmptyHook;
import org.apache.jackrabbit.oak.spi.state.NodeBuilder;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RecordContractTest {

    private static final String SIGNER = "0x742d35cc6634c0532925a3b844bc9e7595f1b3e8";

    @Test
    public void declaredShapeFieldsTakeTheirDeclaredTypes() throws Exception {
        NodeBuilder record = project(genesisRoot(), "claim", "{\"title\":\"Recycled bottle\",\"payload\":{"
            + "\"shapeVersion\":1,\"statement\":\"100% recycled\",\"locale\":\"en-US\","
            + "\"effectiveFrom\":\"2026-01-01T00:00:00Z\",\"jurisdictions\":[\"US\",\"CA\"]}}");

        assertEquals("Recycled bottle", record.getString("jcr:title"));
        assertEquals(Type.LONG, record.getProperty("shapeVersion").getType());
        assertEquals(Type.DATE, record.getProperty("effectiveFrom").getType());
        assertEquals("2026-01-01T00:00:00.000Z", record.getProperty("effectiveFrom").getValue(Type.DATE));
        assertEquals(List.of("US", "CA"), record.getProperty("jurisdictions").getValue(Type.STRINGS));
    }

    @Test
    public void otherFieldsTakeTheirJsonTypesAndObjectsBecomeChildNodes() throws Exception {
        NodeBuilder record = project(genesisRoot(), "page", "{\"payload\":{\"name\":\"x\",\"count\":3,\"ratio\":0.25,"
            + "\"live\":true,\"tags\":[\"a\",\"b\"],\"ids\":[1,2],\"seo\":{\"robots\":\"noindex\"}}}");

        assertEquals(Type.STRING, record.getProperty("name").getType());
        assertEquals(Type.LONG, record.getProperty("count").getType());
        assertEquals(new BigDecimal("0.25"), record.getProperty("ratio").getValue(Type.DECIMAL));
        assertEquals(Type.BOOLEAN, record.getProperty("live").getType());
        assertEquals(Type.STRINGS, record.getProperty("tags").getType());
        assertEquals(Type.LONGS, record.getProperty("ids").getType());
        assertEquals(WalletPathUtil.RECORD_TYPE, record.getChildNode("seo").getName("jcr:primaryType"));
        assertEquals("noindex", record.getChildNode("seo").getString("robots"));
    }

    @Test
    public void invalidFieldsAreRejectedIdenticallyAtAdmissionAndApply() throws Exception {
        NodeState root = genesisRoot();
        for (String message : List.of(
                "{\"payload\":{\"effectiveFrom\":123}}",
                "{\"payload\":{\"effectiveFrom\":\"2026-01-01T00:00:00.0001Z\"}}",
                "{\"payload\":{\"jurisdictions\":[\"US\",1]}}",
                "{\"payload\":{\"a:b\":\"x\"}}",
                "{\"payload\":{\"file\":\"x\"}}",
                "{\"payload\":{\"contentType\":\"x\"}}",
                "{\"payload\":{\"mixed\":[1,\"a\"]}}",
                "{\"payload\":\"not an object\"}",
                "{\"payload\":{\"a\":{\"b\":{\"c\":{\"d\":{}}}}}}")) {
            assertTrue(message, RecordContract.validate(root, "claim", message) != null);
            assertThrows(message, MutationRejectedException.class,
                () -> RecordContract.project(root, "claim", message, EmptyNodeState.EMPTY_NODE.builder()));
        }
        assertNull(RecordContract.validate(root, "claim", "{\"payload\":{\"statement\":\"ok\"}}"));
    }

    @Test
    public void aMessageThatIsNotAJsonObjectIsStoredOnlyVerbatim() throws Exception {
        NodeBuilder record = project(genesisRoot(), "page", "plain text");
        assertFalse(record.hasProperty("jcr:title"));
        assertEquals(0, record.getPropertyCount());
    }

    @Test
    public void collectionsComeFromGenesisShapes() throws Exception {
        NodeState root = genesisRoot();
        assertEquals("claims", RecordContract.collection(root, "claim"));
        assertEquals("receipts", RecordContract.collection(root, "receipt"));
        assertEquals("page", RecordContract.collection(root, "page"));
        assertEquals("record", RecordContract.collection(root, "record"));
        assertEquals("claim", RecordContract.collection(null, "claim"));
    }

    /** What AEM reads through the connector's JCR mount must satisfy Oak's built-in node types. */
    @Test
    public void aStoredRecordWithBytesIsValidJcrContent() throws Exception {
        EditorHook jcrTypes = new EditorHook(new CompositeEditorProvider(new NamespaceEditorProvider(), new TypeEditorProvider()));
        MemoryNodeStore store = new MemoryNodeStore();
        OakInitializer.initialize(store, new InitialContent(), jcrTypes);
        NodeBuilder rootBuilder = store.getRoot().builder();
        new CanonicalGenesisContent(store, null).populate(rootBuilder, 1700000000000L, "https://validator.example:8090");
        store.merge(rootBuilder, jcrTypes, CommitInfo.EMPTY);

        NodeState root = store.getRoot();
        rootBuilder = root.builder();
        NodeBuilder parent = rootBuilder;
        for (String part : (WalletPathUtil.getContentPath(SIGNER) + "/assets").substring(1).split("/")) {
            parent = parent.child(part);
            parent.setProperty("jcr:primaryType", WalletPathUtil.CONTAINER_TYPE, Type.NAME);
        }
        NodeBuilder record = parent.child("asset-1700000000000-5e4a1c0b");
        String message = "{\"title\":\"Bottle hero\",\"payload\":{\"sha256\":\"ab\",\"mimeType\":\"image/jpeg\","
            + "\"byteSize\":3,\"usageUntil\":\"2027-12-31T23:59:59.000Z\"}}";
        RecordContract.stamp(record, "asset", message, "0xsig", SIGNER, null, "0x5e4a1c0b", 1700000000000L);
        RecordContract.project(root, "asset", message, record);
        RecordContract.file(record, new ArrayBasedBlob(new byte[] {1, 2, 3}), "image/jpeg", 1700000000000L);
        store.merge(rootBuilder, jcrTypes, CommitInfo.EMPTY);

        NodeState stored = store.getRoot();
        for (String part : (WalletPathUtil.getContentPath(SIGNER) + "/assets/asset-1700000000000-5e4a1c0b").substring(1).split("/")) {
            stored = stored.getChildNode(part);
        }
        assertEquals("2023-11-14T22:13:20.000Z", stored.getProperty("jcr:created").getValue(Type.DATE));
        assertEquals(SIGNER, stored.getString("jcr:createdBy"));
        assertEquals(Type.DATE, stored.getProperty("usageUntil").getType());
        assertEquals("nt:file", stored.getChildNode(RecordContract.FILE).getName("jcr:primaryType"));
        assertEquals("oak:Resource", stored.getChildNode(RecordContract.FILE).getChildNode("jcr:content").getName("jcr:primaryType"));
        assertEquals(Long.valueOf(1700000000000L), RecordContract.millis(stored, "jcr:created"));
    }

    private static NodeBuilder project(NodeState root, String contentType, String message) {
        NodeBuilder record = EmptyNodeState.EMPTY_NODE.builder();
        RecordContract.project(root, contentType, message, record);
        return record;
    }

    private static NodeState genesisRoot() throws Exception {
        MemoryNodeStore store = new MemoryNodeStore();
        NodeBuilder root = store.getRoot().builder();
        new CanonicalGenesisContent(store, null).populate(root, 1700000000000L, "https://validator.example:8090");
        store.merge(root, EmptyHook.INSTANCE, CommitInfo.EMPTY);
        return store.getRoot();
    }
}

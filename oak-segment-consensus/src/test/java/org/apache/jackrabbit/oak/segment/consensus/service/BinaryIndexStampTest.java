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
package org.apache.jackrabbit.oak.segment.consensus.service;

import org.apache.jackrabbit.oak.segment.consensus.genesis.RecordContract;
import org.apache.jackrabbit.oak.api.Type;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.spi.blob.BlobStore;
import org.apache.jackrabbit.oak.spi.state.NodeState;
import org.junit.Test;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Binary index entries and stamps written at replicated apply. */
public class BinaryIndexStampTest {

    private static final String WALLET = "0x1234567890abcdef1234567890abcdef12345678";
    private static final String ROOT = "/oak-chain/aa/bb/cc/" + WALLET + "/Acme/content/";
    private static final String BLOB = "ab".repeat(32);

    @Test
    public void stampsAreTheSameOnEveryMemberApplyingTheSameEntries() {
        MemoryNodeStore first = new MemoryNodeStore();
        MemoryNodeStore second = new MemoryNodeStore();
        for (MemoryNodeStore member : new MemoryNodeStore[] {first, second}) {
            WriteApplicationService service = service(member);
            write(service, "doc-1", BLOB + "#40000", 100, 1_000L);
            write(service, "doc-2", BLOB + "#40000", 200, 2_000L);
            // A text-only write is no binary reference
            write(service, "doc-3", null, 300, 3_000L);
        }

        assertEquals(entries(first), entries(second));
        assertEquals(Map.of(BLOB, "200@2000"), entries(first));
        assertEquals(first.getRoot().getChildNode(ReplicatedBinaryIndex.ROOT),
            second.getRoot().getChildNode(ReplicatedBinaryIndex.ROOT));
    }

    @Test
    public void aStoredBinaryIsAReferencedBinaryWithoutAnyCid() {
        MemoryNodeStore member = new MemoryNodeStore();
        WriteApplicationService service = service(member);
        write(service, "upload", BLOB + "#40000", 100, 1_000L);

        NodeState upload = content(member, "upload");
        NodeState bytes = upload.getChildNode(RecordContract.FILE).getChildNode("jcr:content");
        assertEquals(Type.BINARY, bytes.getProperty("jcr:data").getType());
        assertEquals(BLOB + "#40000", bytes.getProperty("jcr:data").getValue(Type.BINARY).getContentIdentity());
        assertFalse(upload.hasProperty("jcr:data"));
        assertFalse(upload.hasProperty("ipfsCid"));
        assertFalse(upload.hasProperty("ipfsGateway"));
        assertEquals(Map.of(BLOB, "100@1000"), entries(member));

        write(service, "text", null, 200, 2_000L);
        NodeState text = content(member, "text");
        assertFalse(text.hasProperty("jcr:data"));
        assertFalse(text.hasChildNode(RecordContract.FILE));
        assertEquals(Map.of(BLOB, "100@1000"), entries(member));
    }

    @Test
    public void everyBinaryWriteRegistersItsEntryAndInlineIdsAreSkipped() {
        MemoryNodeStore member = new MemoryNodeStore();
        WriteApplicationService service = service(member);
        write(service, "first", BLOB + "#40000", 100, 1_000L);
        assertEquals(Map.of(BLOB, "100@1000"), entries(member));

        write(service, "inline", "0x0102030405", 200, 2_000L);
        write(service, "again", BLOB + "#40000", 300, 3_000L);
        assertEquals(Map.of(BLOB, "300@3000"), entries(member));
        assertTrue(ReplicatedBinaryIndex.contains(member.getRoot(), BLOB));
        assertFalse(ReplicatedBinaryIndex.contains(member.getRoot(), "cd".repeat(32)));
    }

    private static void write(WriteApplicationService service, String name, String blobId, long position, long time) {
        service.applyWriteWithAuditMetadata(WALLET, ROOT + name, "file", "m", "0xsig", blobId,
            "image/png", MutationAuditMetadata.write(null, null, "p-" + name, null, null, null, null)
                .withAppliedAt(time).withAppliedLogPosition(new AppliedLogPosition(position, 0, 1)));
    }

    private static WriteApplicationService service(MemoryNodeStore member) {
        FileStore fileStore = mock(FileStore.class, RETURNS_DEEP_STUBS);
        when(fileStore.getHead().getRecordId().toString()).thenReturn("head");
        when(fileStore.getHead().getRecordId().toString10()).thenReturn("head");
        BlobStore blobStore = mock(BlobStore.class);
        return new WriteApplicationService(fileStore, () -> member, () -> blobStore,
            mock(FileStoreFlushService.class));
    }

    static Map<String, String> entries(MemoryNodeStore member) {
        Map<String, String> entries = new TreeMap<>();
        ReplicatedBinaryIndex.forEach(member.getRoot(), entry -> entries.put(entry.identifier(),
            entry.refPosition() + "@" + entry.refTime()));
        return entries;
    }

    private static NodeState content(MemoryNodeStore member, String name) {
        NodeState current = member.getRoot();
        for (String part : (ROOT + name).substring(1).split("/")) {
            current = current.getChildNode(part);
        }
        return current;
    }
}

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
package org.apache.jackrabbit.oak.segment.consensus.queue;

import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfigurationRule;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static org.apache.jackrabbit.oak.segment.consensus.queue.QueueTestSupport.longStat;
import static org.apache.jackrabbit.oak.segment.consensus.queue.QueueTestSupport.waitForCondition;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ProposalQueueCheckpointTest {
    private static final String WALLET = "0x742d35cc6634c0532925a3b844bc9e7595f0beb0";

    @Rule
    public final TemporaryFolder directory = new TemporaryFolder();
    @Rule
    public final ValidatorConfigurationRule config = new ValidatorConfigurationRule();

    @Test
    public void checkpointsOnlyRestorableStatesAndReclaimsUnreferencedLocalPayloadsOnRestore() throws Exception {
        Path root = directory.newFolder().toPath();
        Path spool = root.resolve("payloads");
        var payloads = new ProposalPayloadStore(spool, false);
        var pending = proposal("pending", ProposalState.PENDING, DurabilityState.PENDING);
        var verified = proposal("verified", ProposalState.VERIFIED, DurabilityState.PENDING);
        var awaiting = proposal("awaiting", ProposalState.PROCESSED, DurabilityState.PENDING);
        var acked = proposal("acked", ProposalState.PROCESSED, DurabilityState.ACKED);
        var failed = proposal("failed", ProposalState.PROCESSED, DurabilityState.FAILED);
        var rejected = proposal("rejected", ProposalState.REJECTED, DurabilityState.PENDING);
        for (var proposal : List.of(pending, awaiting, acked, failed, rejected)) {
            attach(payloads, proposal);
        }
        Path unrelated = Files.writeString(spool.resolve("keep.txt"), "unrelated");
        Path partial = Files.writeString(spool.resolve("tmp.payload.tmp"), "partial");
        var queue = manager(root, 0, 1);
        seed(queue, pending, verified, awaiting, acked, failed, rejected);
        queue.updateDurability("awaiting", DurabilityState.PENDING, null, null);
        assertEquals(Set.of("pending", "verified", "awaiting"), savedIds(root));
        assertNotNull("terminal status stays available before restart", queue.getProposal("acked"));
        assertTrue(Files.exists(spool.resolve(acked.getPayloadRef())));

        var restored = manager(root, 0, 1);
        restored.setReplicatedDurability(id -> new ReplicatedDurability.Decision(true, "h-log", null));
        restore(restored);
        assertEquals(ProposalState.PENDING, restored.getProposal("pending").getState());
        assertEquals(ProposalState.VERIFIED, restored.getProposal("verified").getState());
        assertEquals(DurabilityState.ACKED, restored.getProposal("awaiting").getDurabilityState());
        assertNull(restored.getProposal("acked"));
        assertTrue(Files.exists(spool.resolve(pending.getPayloadRef())));
        assertFalse(Files.exists(spool.resolve(acked.getPayloadRef())));
        assertFalse(Files.exists(spool.resolve(failed.getPayloadRef())));
        assertFalse(Files.exists(spool.resolve(rejected.getPayloadRef())));
        assertFalse(Files.exists(partial));
        assertTrue(Files.exists(unrelated));
        assertEquals(Set.of("pending", "verified"), savedIds(root));
    }

    @Test
    public void onlyAReadableCheckpointCanSweepThePrivateSpool() throws Exception {
        Path root = directory.newFolder().toPath();
        Path spool = Files.createDirectory(root.resolve("payloads"));
        Path leftover = Files.writeString(spool.resolve("leftover.payload"), "payload");
        restore(manager(root, 0, 1));
        assertTrue(Files.exists(leftover));
        Files.writeString(root.resolve("queued-proposals.bin"), "unreadable checkpoint");
        restore(manager(root, 0, 1));
        assertTrue(Files.exists(leftover));
        assertTrue(new ProposalPersistenceStore(root).save(List.of()));
        restore(manager(root, 0, 1));
        assertFalse(Files.exists(leftover));
    }

    @Test
    public void preservesLegacyCleanupForAnExplicitSpool() throws Exception {
        Path root = directory.newFolder().toPath();
        Path spool = directory.newFolder().toPath();
        config.set(ProposalQueueTuningConfig.class, "payload.spill.dir", spool.toString());
        var terminal = proposal("tracked", ProposalState.PROCESSED, DurabilityState.ACKED);
        var other = proposal("untracked", ProposalState.PENDING, DurabilityState.PENDING);
        var payloads = new ProposalPayloadStore(spool, false);
        attach(payloads, terminal);
        attach(payloads, other);
        var queue = manager(root, 0, 1);
        seed(queue, terminal);
        queue.updateDurability("tracked", DurabilityState.ACKED, "head", null);
        assertEquals(Set.of("tracked"), savedIds(root));

        restore(manager(root, 0, 1));
        assertTrue(savedIds(root).isEmpty());
        assertFalse(Files.exists(spool.resolve(terminal.getPayloadRef())));
        assertTrue(Files.exists(spool.resolve(other.getPayloadRef())));
    }

    @Test
    public void canKeepFullCheckpointsWithoutSweeping() throws Exception {
        Path root = directory.newFolder().toPath();
        config.set(ProposalQueueTuningConfig.class, "persistence.compact.checkpoints", false);
        var queue = manager(root, 0, 1);
        Path untracked = Files.writeString(root.resolve("payloads/keep.payload"), "payload");
        seed(queue, proposal("processed", ProposalState.PROCESSED, DurabilityState.PENDING));
        queue.updateDurability("processed", DurabilityState.ACKED, "head", null);
        assertEquals(Set.of("processed"), savedIds(root));
        restore(manager(root, 0, 1));
        assertTrue(Files.exists(untracked));
    }

    @Test
    public void periodicWriterSavesUpdatesArrivingAfterCaptureWithoutNewTraffic() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 25, 0);
        var proposal = new PausedProposal();
        queue.start();
        try {
            seed(queue, proposal);
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            queue.updateDurability("paused", DurabilityState.ACKED, "head", null);
            assertEquals(2L, stat(queue, "persistencePendingChanges"));
            // Make the first completed attempt overrun one configured interval.
            Thread.sleep(50);
            proposal.resume.countDown();

            awaitDrained(queue);
            assertEquals(2L, stat(queue, "persistenceFlushCount"));
            assertTrue(stat(queue, "persistenceFlushOverrunCount") >= 1);
            assertTrue(stat(queue, "persistenceFlushLastNanos") > 0);
            assertTrue(savedIds(root).isEmpty());
        } finally {
            proposal.resume.countDown();
            queue.stop();
        }
    }

    @Test
    public void batchDoesNotBlockCallerAndStopDrainsTheTailOnTheWriter() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 0, 2);
        var proposal = new PausedProposal();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        queue.start();
        try {
            seed(queue, proposal);
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            assertEquals(0L, stat(queue, "persistenceFlushCount"));
            caller.submit(() -> queue.updateDurability("paused", DurabilityState.PENDING, null, null))
                .get(3, TimeUnit.SECONDS);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            assertEquals("proposal-persist-flusher", proposal.writer);
            queue.updateDurability("paused", DurabilityState.ACKED, "head", null);
            var stopped = caller.submit(queue::stop);
            proposal.resume.countDown();
            stopped.get(5, TimeUnit.SECONDS);
            assertEquals(2L, stat(queue, "persistenceFlushCount"));
            assertEquals(0L, stat(queue, "persistencePendingChanges"));
            assertTrue(savedIds(root).isEmpty());
        } finally {
            proposal.resume.countDown();
            caller.shutdownNow();
            queue.stop();
        }
    }

    @Test
    public void failedBatchLeavesThePreviousCheckpointAndRetriesWithoutMoreUpdates() throws Exception {
        Path root = directory.newFolder().toPath();
        assertTrue(new ProposalPersistenceStore(root).save(List.of()));
        Path obstruction = Files.createDirectory(root.resolve("queued-proposals.bin.tmp"));
        var queue = manager(root, 0, 2);
        queue.start();
        try {
            seed(queue, proposal("awaiting", ProposalState.PROCESSED, DurabilityState.PENDING));
            queue.updateDurability("awaiting", DurabilityState.PENDING, null, null);
            queue.updateDurability("awaiting", DurabilityState.PENDING, null, null);
            assertTrue(waitForCondition(() -> stat(queue, "persistenceFlushFailureCount") > 0, 5000, 5));
            assertEquals(2L, stat(queue, "persistencePendingChanges"));
            assertEquals(0L, stat(queue, "persistenceFlushCount"));
            assertTrue(savedIds(root).isEmpty());
            Files.delete(obstruction);

            awaitDrained(queue);
            assertEquals(1L, stat(queue, "persistenceFlushCount"));
            assertEquals(Set.of("awaiting"), savedIds(root));
        } finally {
            queue.stop();
        }
    }

    @Test
    public void gracefulStopDoesNotCancelASlowFinalCheckpoint() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 0, 2);
        var proposal = new PausedProposal();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        queue.start();
        try {
            seed(queue, proposal);
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            var stopped = caller.submit(queue::stop);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> stopped.get(5200, TimeUnit.MILLISECONDS));
            proposal.resume.countDown();
            stopped.get(5, TimeUnit.SECONDS);
            assertEquals(Set.of("paused"), savedIds(root));
        } finally {
            proposal.resume.countDown();
            caller.shutdownNow();
            queue.stop();
        }
    }

    private ProposalQueueManagerOptimized manager(Path root, int intervalMs, int batch) {
        config.set(ProposalQueueTuningConfig.class, "persistence.flush.interval.ms", intervalMs);
        config.set(ProposalQueueTuningConfig.class, "persistence.flush.batch", batch);
        return new ProposalQueueManagerOptimized(null, null, new BackpressureManager(), null, root.toString());
    }

    private static void seed(ProposalQueueManagerOptimized queue, QueuedProposal... proposals) throws Exception {
        var field = ProposalQueueManagerOptimized.class.getDeclaredField("allProposals");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var existing = (Map<String, QueuedProposal>) field.get(queue);
        for (QueuedProposal proposal : proposals) {
            existing.put(proposal.getProposalId(), proposal);
        }
    }

    private static void restore(ProposalQueueManagerOptimized queue) throws Exception {
        var method = ProposalQueueManagerOptimized.class.getDeclaredMethod("restorePersistedProposals");
        method.setAccessible(true);
        method.invoke(queue);
    }

    private static QueuedProposal proposal(String id, ProposalState state, DurabilityState durability) {
        var proposal = new QueuedProposal(id, id, System.currentTimeMillis(), Long.MAX_VALUE, state);
        proposal.setWalletAddress(WALLET);
        proposal.setDurabilityState(durability, null, null);
        return proposal;
    }

    private static void attach(ProposalPayloadStore store, QueuedProposal proposal) {
        var payload = store.storePayload(proposal.getProposalId(), "content", 1024);
        proposal.setPayloadRef(payload.getPayloadRef());
        proposal.setPayloadSizeBytes(payload.getSizeBytes());
        proposal.setPayloadSha256(payload.getSha256());
    }

    private static Set<String> savedIds(Path root) {
        var entries = new ProposalPersistenceStore(root).load();
        assertNotNull("checkpoint readable", entries);
        return entries.stream().map(QueuedProposal::getProposalId).collect(Collectors.toSet());
    }

    private static long stat(ProposalQueueManagerOptimized queue, String key) {
        return longStat(queue.getQueueStats(), key);
    }

    private static void awaitDrained(ProposalQueueManagerOptimized queue) throws InterruptedException {
        assertTrue("pending changes drained", waitForCondition(() -> stat(queue, "persistencePendingChanges") == 0, 5000, 5));
    }

    private static final class PausedProposal extends QueuedProposal {
        private final CountDownLatch captured = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private volatile String writer;

        private PausedProposal() {
            super("paused", "paused", System.currentTimeMillis(), Long.MAX_VALUE, ProposalState.PROCESSED);
        }

        @Override
        public OakEnvelope getEnvelope() {
            // The store has already copied the durability fields at this point in capture.
            writer = Thread.currentThread().getName();
            captured.countDown();
            try {
                if (!resume.await(12, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("checkpoint capture not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return super.getEnvelope();
        }
    }
}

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
import org.apache.jackrabbit.oak.segment.consensus.economics.ValidatorEarningsTracker;
import org.apache.jackrabbit.oak.segment.consensus.evm.impl.MockEventDrivenEvmBridge;
import org.apache.jackrabbit.oak.segment.consensus.queue.QueueTestSupport.NoopRaftAppendCallback;
import org.apache.jackrabbit.oak.segment.consensus.security.OakEnvelope;
import org.apache.jackrabbit.oak.segment.consensus.security.TestSigner;
import org.apache.jackrabbit.oak.segment.consensus.util.WalletPathUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ObjectOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    public void explicitSpoolReleasesPayloadsAtTerminalTransitionsAndCheckpointsOnlyUnfinished() throws Exception {
        Path root = directory.newFolder().toPath();
        Path spool = directory.newFolder().toPath();
        config.set(ProposalQueueTuningConfig.class, "payload.spill.dir", spool.toString());
        var payloads = new ProposalPayloadStore(spool, false);
        var pending = proposal("pending", ProposalState.PENDING, DurabilityState.PENDING);
        var acked = proposal("acked", ProposalState.PROCESSED, DurabilityState.PENDING);
        var failed = proposal("failed", ProposalState.PROCESSED, DurabilityState.PENDING);
        var ackedEarly = proposal("acked-early", ProposalState.VERIFIED, DurabilityState.PENDING);
        for (var proposal : List.of(pending, acked, failed, ackedEarly)) {
            attach(payloads, proposal);
        }
        Path foreign = Files.writeString(spool.resolve("foreign.payload"), "not ours");
        var queue = manager(root, 0, 1);
        seed(queue, pending, acked, failed, ackedEarly);

        queue.updateDurability("acked", DurabilityState.ACKED, "head", null);
        queue.updateDurability("failed", DurabilityState.FAILED, null, "error");
        queue.updateDurability("acked-early", DurabilityState.ACKED, "head", null);
        assertEquals("not terminal before it is processed", Set.of("pending", "acked-early"), savedIds(root));
        assertTrue(Files.exists(spool.resolve("acked-early.payload")));
        invoke(queue, "transitionProposalToProcessed", ackedEarly);
        queue.updateDurability("pending", DurabilityState.PENDING, null, null);

        assertEquals(Set.of("pending"), savedIds(root));
        assertEquals(Set.of("pending.payload", "foreign.payload"), files(spool));
        assertEquals(DurabilityState.ACKED, queue.getProposal("acked").getDurabilityState());
        assertEquals(DurabilityState.FAILED, queue.getProposal("failed").getDurabilityState());
        assertNull(queue.getProposal("acked").getPayloadRef());
        assertEquals(Files.size(spool.resolve("pending.payload")) + Files.size(foreign),
            stat(queue, "payloadSpoolBytes"));

        restore(manager(root, 0, 1));
        assertEquals(Set.of("pending.payload", "foreign.payload"), files(spool));
        assertEquals(Set.of("pending"), savedIds(root));
    }

    @Test
    public void restartRestoresProposalsThatFinishedAfterTheirCheckpointWithoutLeakingPayloads() throws Exception {
        Path root = directory.newFolder().toPath();
        Path spool = directory.newFolder().toPath();
        config.set(ProposalQueueTuningConfig.class, "payload.spill.dir", spool.toString());
        var payloads = new ProposalPayloadStore(spool, false);
        var processed = proposal("processed", ProposalState.PROCESSED, DurabilityState.PENDING);
        var verified = proposal("verified", ProposalState.VERIFIED, DurabilityState.PENDING);
        var localFailure = proposal("local-failure", ProposalState.PROCESSED, DurabilityState.PENDING);
        var unfinished = proposal("unfinished", ProposalState.PROCESSED, DurabilityState.PENDING);
        for (var proposal : List.of(processed, verified, localFailure, unfinished)) {
            attach(payloads, proposal);
        }
        // An async writer that is never started: only the explicit save below reaches the disk.
        var crashed = manager(root, 60_000, 0);
        seed(crashed, processed, verified, localFailure, unfinished);
        crashed.updateDurability("processed", DurabilityState.PENDING, null, null);
        assertTrue((Boolean) invoke(crashed, "flushPersistedProposals"));
        Set<String> checkpointed = Set.of("processed", "verified", "local-failure", "unfinished");
        assertEquals(checkpointed, savedIds(root));

        crashed.updateDurability("processed", DurabilityState.ACKED, "head", null);
        invoke(crashed, "transitionProposalToProcessed", verified);
        crashed.updateDurability("verified", DurabilityState.ACKED, "head", null);
        crashed.updateDurability("local-failure", DurabilityState.FAILED, null, "retries exhausted");
        assertEquals("no checkpoint since", checkpointed, savedIds(root));
        assertEquals(Set.of("unfinished.payload"), files(spool));

        var restarted = manager(root, 0, 1);
        restarted.setReplicatedDurability(id -> id.equals("local-failure") ? null
            : new ReplicatedDurability.Decision(true, "log-head", null));
        restore(restarted);
        for (String id : List.of("processed", "verified")) {
            assertEquals(ProposalState.PROCESSED, restarted.getProposal(id).getState());
            assertEquals(DurabilityState.ACKED, restarted.getProposal(id).getDurabilityState());
        }
        assertNull("finished without a log decision: nothing to replay", restarted.getProposal("local-failure"));
        assertEquals(1L, stat(restarted, "payloadRestoreMissingCount"));
        assertEquals(DurabilityState.ACKED, restarted.getProposal("unfinished").getDurabilityState());
        assertTrue(savedIds(root).isEmpty());
        assertTrue("no payload outlives its proposal", files(spool).isEmpty());
    }

    @Test
    public void restoreDeletesPayloadsOfTerminalRowsInAnExplicitSpool() throws Exception {
        Path root = directory.newFolder().toPath();
        Path spool = directory.newFolder().toPath();
        config.set(ProposalQueueTuningConfig.class, "payload.spill.dir", spool.toString());
        var payloads = new ProposalPayloadStore(spool, false);
        var terminal = proposal("terminal", ProposalState.PROCESSED, DurabilityState.ACKED);
        var other = proposal("other", ProposalState.PENDING, DurabilityState.PENDING);
        attach(payloads, terminal);
        attach(payloads, other);
        // A full checkpoint, or one written before terminal payloads were released, still lists terminal rows.
        assertTrue(new ProposalPersistenceStore(root).save(List.of(terminal)));

        restore(manager(root, 0, 1));
        assertTrue(savedIds(root).isEmpty());
        assertEquals(Set.of("other.payload"), files(spool));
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
            seed(queue, proposal, proposal("other", ProposalState.PROCESSED, DurabilityState.PENDING));
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            // The paused proposal's own update would wait for its snapshot; update another one.
            queue.updateDurability("other", DurabilityState.ACKED, "head", null);
            assertEquals(2L, stat(queue, "persistencePendingChanges"));
            // Make the first completed attempt overrun one configured interval.
            Thread.sleep(50);
            proposal.resume.countDown();

            awaitDrained(queue);
            assertEquals(2L, stat(queue, "persistenceFlushCount"));
            assertTrue(stat(queue, "persistenceFlushOverrunCount") >= 1);
            assertTrue(stat(queue, "persistenceFlushLastNanos") > 0);
            assertEquals(Set.of("paused"), savedIds(root));
        } finally {
            proposal.resume.countDown();
            queue.stop();
        }
    }

    @Test
    public void batchDoesNotBlockCallerAndStopDrainsTheTailOnTheWriter() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 60_000, 2);
        var proposal = new PausedProposal();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        queue.start();
        try {
            seed(queue, proposal, proposal("other", ProposalState.PROCESSED, DurabilityState.PENDING));
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            assertEquals(0L, stat(queue, "persistenceFlushCount"));
            caller.submit(() -> queue.updateDurability("paused", DurabilityState.PENDING, null, null))
                .get(3, TimeUnit.SECONDS);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            assertEquals("proposal-persist-flusher", proposal.writer);
            queue.updateDurability("other", DurabilityState.ACKED, "head", null);
            var stopped = caller.submit(queue::stop);
            proposal.resume.countDown();
            stopped.get(5, TimeUnit.SECONDS);
            assertEquals(2L, stat(queue, "persistenceFlushCount"));
            assertEquals(0L, stat(queue, "persistencePendingChanges"));
            assertEquals(Set.of("paused"), savedIds(root));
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
        var queue = manager(root, 200, 2);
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
    public void checkpointNeverSeesALocalDurabilityFailureHalfWay() throws Exception {
        assertCheckpointWaitsForTerminalTransition(ProposalState.PROCESSED,
            queue -> queue.updateDurability("racing", DurabilityState.FAILED, null, "retries exhausted"));
    }

    @Test
    public void checkpointNeverSeesARejectionHalfWay() throws Exception {
        assertCheckpointWaitsForTerminalTransition(ProposalState.VERIFIED, queue -> {
            var reject = ProposalQueueManagerOptimized.class.getDeclaredMethod(
                "transitionProposalToRejected", QueuedProposal.class, String.class);
            reject.setAccessible(true);
            reject.invoke(queue, queue.getProposal("racing"), "rejected");
        });
    }

    /**
     * Holds a terminal transition after it cleared the payload reference and before it wrote the terminal state, runs
     * a checkpoint meanwhile, then restarts from that checkpoint with no replicated decision.
     */
    private void assertCheckpointWaitsForTerminalTransition(ProposalState state, Transition transition)
            throws Exception {
        Path root = directory.newFolder().toPath();
        var racing = new HeldReleaseProposal(state);
        attach(new ProposalPayloadStore(root.resolve("payloads"), false), racing);
        // An async writer that is never started: only the explicit checkpoint below reaches the disk.
        var queue = manager(root, 60_000, 0);
        seed(queue, racing);
        queue.updateDurability("racing", DurabilityState.PENDING, null, null);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            racing.hold = true;
            var transitioned = threads.submit(() -> {
                transition.run(queue);
                return null;
            });
            assertTrue(racing.held.await(5, TimeUnit.SECONDS));
            assertNull(racing.getPayloadRef());
            var checkpointThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
            var checkpoint = threads.submit(() -> {
                checkpointThread.set(Thread.currentThread());
                return invoke(queue, "flushPersistedProposals");
            });
            // Fixed: the checkpoint blocks on the proposal. Unfixed: it completes inside the transition's window.
            assertTrue(waitForCondition(() -> checkpoint.isDone() || blockedOn(checkpointThread.get(), racing),
                5000, 1));
            racing.release.countDown();
            transitioned.get(5, TimeUnit.SECONDS);
            assertEquals(Boolean.TRUE, checkpoint.get(5, TimeUnit.SECONDS));
        } finally {
            racing.release.countDown();
            threads.shutdownNow();
        }

        var entries = new ProposalPersistenceStore(root).load();
        assertNotNull(entries);
        for (QueuedProposal saved : entries) {
            assertTrue("checkpointed a terminal transition half-way: " + saved.getState() + " without its payload",
                saved.getPayloadRef() != null || saved.getState() == ProposalState.REJECTED
                    || saved.getDurabilityState() != DurabilityState.PENDING);
        }
        var restarted = manager(root, 0, 1);
        restore(restarted);
        assertNull("restored without its payload", restarted.getProposal("racing"));
    }

    @FunctionalInterface
    private interface Transition {
        void run(ProposalQueueManagerOptimized queue) throws Exception;
    }

    private static boolean blockedOn(Thread thread, Object monitor) {
        if (thread == null) {
            return false;
        }
        var info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
            && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
    }

    @Test
    public void gracefulStopWaitsForASlowFinalCheckpoint() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 60_000, 2);
        var proposal = new PausedProposal();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        queue.start();
        try {
            seed(queue, proposal);
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            var stopped = caller.submit(queue::stop);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            assertFalse("stop waits for the final checkpoint", stopped.isDone());
            proposal.resume.countDown();
            stopped.get(5, TimeUnit.SECONDS);
            assertEquals(Set.of("paused"), savedIds(root));
        } finally {
            proposal.resume.countDown();
            caller.shutdownNow();
            queue.stop();
        }
    }

    @Test
    public void gracefulStopWaitIsBoundedAndDoesNotCancelTheFinalCheckpoint() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 60_000, 2);
        queue.finalCheckpointTimeoutMs = 50;
        var proposal = new PausedProposal();
        queue.start();
        try {
            seed(queue, proposal);
            queue.updateDurability("paused", DurabilityState.PENDING, null, null);
            queue.stop();
            assertEquals("stop returned before the paused checkpoint finished",
                0L, stat(queue, "persistenceFlushCount"));
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            proposal.resume.countDown();
            assertTrue(waitForCondition(() -> stat(queue, "persistenceFlushCount") == 1, 5000, 5));
            assertEquals(Set.of("paused"), savedIds(root));
        } finally {
            proposal.resume.countDown();
        }
    }

    @Test
    public void intervalZeroWithABatchIsRejectedAtStart() throws Exception {
        var queue = manager(directory.newFolder().toPath(), 0, 2);
        var error = assertThrows(IllegalStateException.class, queue::start);
        assertTrue(error.getMessage().contains("persistence.flush.interval.ms must be positive"));
        assertThrows("not marked running", IllegalStateException.class, queue::start);
    }

    @Test
    public void enqueueCrossingTheBatchNeverSavesOnTheCallerThread() throws Exception {
        Path root = directory.newFolder().toPath();
        config.set(ProposalQueueTuningConfig.class, "persistence.flush.interval.ms", 60_000);
        config.set(ProposalQueueTuningConfig.class, "persistence.flush.batch", 2);
        var bridge = new MockEventDrivenEvmBridge("sepolia", "0x742d35Cc6634C0532925a3b844Bc9e7595f0bEb0");
        bridge.start();
        var queue = new ProposalQueueManagerOptimized(bridge, new NoopRaftAppendCallback(), new BackpressureManager(),
            null, root.toString());
        var proposal = new PausedProposal();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        queue.start();
        try {
            seed(queue, proposal);
            String shard = WalletPathUtil.getShardRoot(TestSigner.ADDRESS);
            caller.submit(() -> {
                for (int i = 0; i < 2; i++) {
                    String message = "message " + i;
                    queue.queueProposal(TestSigner.proposalId("enqueue-" + i), "0xtx-enqueue-" + i,
                        TestSigner.ADDRESS, shard + "/content/enqueue-" + i, "page", message,
                        TestSigner.sign(message), ValidatorEarningsTracker.PaymentTier.STANDARD);
                }
                return null;
            }).get(3, TimeUnit.SECONDS);
            assertTrue(proposal.captured.await(5, TimeUnit.SECONDS));
            assertEquals("proposal-persist-flusher", proposal.writer);
            proposal.resume.countDown();
            awaitDrained(queue);
            assertEquals(3, savedIds(root).size());
        } finally {
            proposal.resume.countDown();
            caller.shutdownNow();
            queue.stop();
            bridge.stop();
        }
    }

    @Test
    public void changesBelowTheBatchAreSavedByTheTimer() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 100, 1_000);
        queue.start();
        try {
            seed(queue, proposal("pending", ProposalState.PENDING, DurabilityState.PENDING));
            queue.updateDurability("pending", DurabilityState.PENDING, null, null);
            awaitDrained(queue);
            assertEquals(1L, stat(queue, "persistenceFlushCount"));
            assertEquals(Set.of("pending"), savedIds(root));
        } finally {
            queue.stop();
        }
    }

    @Test
    public void periodicCheckpointSurvivesAnError() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 25, 0);
        queue.start();
        try {
            seed(queue, new FailingOnceProposal());
            queue.updateDurability("failing", DurabilityState.PENDING, null, null);
            awaitDrained(queue);
            assertEquals(1L, stat(queue, "persistenceFlushFailureCount"));
            assertEquals(Set.of("failing"), savedIds(root));
        } finally {
            queue.stop();
        }
    }

    @Test
    public void batchCheckpointErrorDoesNotLeaveTheRequestStuck() throws Exception {
        Path root = directory.newFolder().toPath();
        var queue = manager(root, 300, 2);
        queue.start();
        try {
            seed(queue, new FailingOnceProposal());
            queue.updateDurability("failing", DurabilityState.PENDING, null, null);
            queue.updateDurability("failing", DurabilityState.PENDING, null, null);
            awaitDrained(queue);
            assertEquals(1L, stat(queue, "persistenceFlushFailureCount"));
            assertTrue("batch request released",
                waitForCondition(() -> !flushRequested(queue), 5000, 5));
            assertEquals(Set.of("failing"), savedIds(root));
        } finally {
            queue.stop();
        }
    }

    @Test
    public void unrecognisedCheckpointEntriesAreSkippedAndDisableTheSweep() throws Exception {
        Path root = directory.newFolder().toPath();
        Path leftover = Files.writeString(Files.createDirectory(root.resolve("payloads")).resolve("x.payload"), "x");
        List<Object> entries = new ArrayList<>();
        entries.add("entry from a newer format");
        entries.add(proposal("pending", ProposalState.PENDING, DurabilityState.PENDING));
        try (var out = new ObjectOutputStream(Files.newOutputStream(root.resolve("queued-proposals.bin")))) {
            out.writeObject(entries);
        }
        var checkpoint = new ProposalPersistenceStore(root).loadCheckpoint();
        assertNotNull(checkpoint);
        assertEquals(1, checkpoint.skipped());

        var restored = manager(root, 0, 1);
        restore(restored);
        assertEquals(ProposalState.PENDING, restored.getProposal("pending").getState());
        assertTrue("a partly understood checkpoint does not authorize the sweep", Files.exists(leftover));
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

    private static Object invoke(ProposalQueueManagerOptimized queue, String name, QueuedProposal... args)
            throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        Arrays.fill(types, QueuedProposal.class);
        var method = ProposalQueueManagerOptimized.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(queue, (Object[]) args);
    }

    private static boolean flushRequested(ProposalQueueManagerOptimized queue) {
        try {
            var field = ProposalQueueManagerOptimized.class.getDeclaredField("persistenceFlushRequested");
            field.setAccessible(true);
            return ((AtomicBoolean) field.get(queue)).get();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Set<String> files(Path directory) throws Exception {
        try (var listing = Files.list(directory)) {
            return listing.map(path -> path.getFileName().toString()).collect(Collectors.toSet());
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

    /** Holds a payload release after the reference is cleared, inside the transition's critical section. */
    private static final class HeldReleaseProposal extends QueuedProposal {
        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean hold;

        private HeldReleaseProposal(ProposalState state) {
            super("racing", "racing", System.currentTimeMillis(), Long.MAX_VALUE, state);
            setWalletAddress(WALLET);
        }

        @Override
        public void setPayloadSha256(String payloadSha256) {
            super.setPayloadSha256(payloadSha256);
            if (hold && payloadSha256 == null) {
                held.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("payload release not resumed");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    private static final class FailingOnceProposal extends QueuedProposal {
        private final AtomicBoolean failed = new AtomicBoolean();

        private FailingOnceProposal() {
            super("failing", "failing", System.currentTimeMillis(), Long.MAX_VALUE, ProposalState.PROCESSED);
        }

        @Override
        public OakEnvelope getEnvelope() {
            if (failed.compareAndSet(false, true)) {
                throw new LinkageError("injected checkpoint failure");
            }
            return super.getEnvelope();
        }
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

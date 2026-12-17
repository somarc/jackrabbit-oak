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

import java.io.IOException;
import java.util.Queue;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.jackrabbit.oak.segment.consensus.config.FileStoreFlushTuningConfig;
import org.apache.jackrabbit.oak.segment.consensus.config.ValidatorConfiguration;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronous FileStore flush coordinator.
 *
 * <p>Determinism is provided by Aeron commit ordering. This service batches
 * {@link FileStore#flush()} calls to avoid per-write fsync contention.</p>
 */
public final class FileStoreFlushService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(FileStoreFlushService.class);

    public static final long DEFAULT_FLUSH_INTERVAL_MS = 250L;
    public static final int DEFAULT_FLUSH_BATCH = 100;

    private final FileStore fileStore;
    private final long flushIntervalMs;
    private final int flushBatch;
    private final AtomicLong pendingChanges = new AtomicLong(0);
    private final AtomicBoolean flushInProgress = new AtomicBoolean(false);
    private final Object flushLock = new Object();
    private final Queue<Runnable> pendingFlushCallbacks = new ConcurrentLinkedQueue<>();
    private static final Runnable NO_CALLBACK = () -> { };
    private final ScheduledExecutorService scheduler;

    public FileStoreFlushService(FileStore fileStore) {
        this.fileStore = fileStore;
        FileStoreFlushTuningConfig config = ValidatorConfiguration.current().get(FileStoreFlushTuningConfig.class);
        this.flushIntervalMs = config.flush_interval_ms();
        this.flushBatch = config.flush_batch();

        if (isAsyncEnabled()) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "oak-filestore-flush");
                t.setDaemon(true);
                return t;
            });
            this.scheduler.scheduleAtFixedRate(
                this::flushIfDirty,
                flushIntervalMs,
                flushIntervalMs,
                TimeUnit.MILLISECONDS
            );
            log.info("✅ FileStore flush: async (every {}ms or {} changes)",
                flushIntervalMs, flushBatch);
        } else {
            this.scheduler = null;
            log.info("✅ FileStore flush: synchronous (per-change)");
        }
    }

    public boolean onChangeApplied() {
        return onChangeApplied(null);
    }

    public boolean onChangeApplied(Runnable onFlushed) {
        pendingFlushCallbacks.offer(onFlushed != null ? onFlushed : NO_CALLBACK);
        pendingChanges.incrementAndGet();
        if (!isAsyncEnabled()) {
            return flushIfDirty();
        }
        if (flushBatch > 0 && pendingChanges.get() >= flushBatch) {
            return flushIfDirty();
        }
        return false;
    }

    private boolean isAsyncEnabled() {
        return flushIntervalMs > 0 || flushBatch > 1;
    }

    private boolean flushIfDirty() {
        boolean flushed = false;
        do {
            if (pendingChanges.get() == 0 || !flushInProgress.compareAndSet(false, true)) {
                return flushed;
            }
            List<Runnable> flushedCallbacks = new ArrayList<>();
            try {
                long pendingBefore = pendingChanges.get();
                if (pendingBefore == 0 || !flushNow()) {
                    return flushed;
                }
                pendingChanges.addAndGet(-pendingBefore);
                // New registrations during this flush belong to the next durable cohort.
                for (long i = 0; i < pendingBefore; i++) {
                    flushedCallbacks.add(pendingFlushCallbacks.remove());
                }
            } finally {
                flushInProgress.set(false);
            }
            runPendingFlushCallbacks(flushedCallbacks);
            flushed = true;
        } while (!isAsyncEnabled() && pendingChanges.get() > 0);
        return flushed;
    }

    private boolean flushNow() {
        synchronized (flushLock) {
            try {
                fileStore.flush();
                return true;
            } catch (IOException e) {
                log.warn("FileStore flush failed: {}", e.getMessage());
                return false;
            }
        }
    }

    private void runPendingFlushCallbacks(List<Runnable> callbacks) {
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (RuntimeException e) {
                log.warn("Flush callback failed: {}", e.getMessage(), e);
            }
        }
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdown();
            try {
                scheduler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        flushIfDirty();
    }
}

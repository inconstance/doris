// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package org.apache.doris.master;

import org.apache.doris.catalog.Env;
import org.apache.doris.common.Config;
import org.apache.doris.common.FeConstants;
import org.apache.doris.common.util.MasterDaemon;
import org.apache.doris.meta.MetaContext;
import org.apache.doris.persist.EditLog;
import org.apache.doris.persist.Storage;
import org.apache.doris.persist.meta.MetaHeader;
import org.apache.doris.qe.VariableMgr;
import org.apache.doris.thrift.TCheckpointResources;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.apache.doris.master.CheckpointTask.require;

/** One permanent checkpoint thread per FE. No publication or journal deletion on this thread. */
public final class CheckpointWorker extends MasterDaemon {
    private static final Logger LOG = LogManager.getLogger(CheckpointWorker.class);

    private CheckpointTask active;
    private CompletableFuture<Image> result;
    private long epoch;
    private long sequence;
    private volatile TCheckpointResources diskSample;
    private long nextSampleNanos;

    // Keep filesystem I/O off the heartbeat RPC thread. Recheck live resources before replay.
    private void sampleDisk() {
        long now = System.nanoTime();
        if (now - nextSampleNanos < 0 && nextSampleNanos != 0) {
            return;
        }
        nextSampleNanos = now + TimeUnit.SECONDS.toNanos(Math.max(1, Config.heartbeat_interval_second));
        if (Env.getServingEnv().isMaster()) {
            return;
        }
        try {
            String dir = Env.getServingEnv().getImageDir();
            long usable = Files.getFileStore(Paths.get(dir)).getUsableSpace();
            long version = new Storage(dir).getLatestImageSeq();
            diskSample = new TCheckpointResources(0, usable, false, version);
        } catch (IOException e) {
            diskSample = null;
            LOG.warn("Cannot sample checkpoint storage", e);
        }
    }

    public TCheckpointResources heartbeatResources() {
        TCheckpointResources sample = diskSample;
        if (sample == null) {
            return null;
        }
        int heap = heapPercent();
        boolean available = isIdle() && heap < Config.metadata_checkpoint_memory_threshold
                && sample.getUsableBytes() > Config.checkpoint_offload_min_free_mb * 1048576L;
        return new TCheckpointResources(heap, sample.getUsableBytes(), available, sample.getImageVersion());
    }

    public CheckpointWorker() {
        super("checkpointWorker", 100);
        MetaContext context = new MetaContext();
        context.setMetaVersion(FeConstants.meta_version);
        setMetaContext(context);
    }

    static final class Image implements AutoCloseable {
        final long actual;
        final Path path;
        final String digest;

        Image(Path path, long actual) throws IOException {
            this.actual = actual;
            this.path = path;
            try (InputStream in = Files.newInputStream(path)) {
                digest = DigestUtils.sha256Hex(in);
            }
        }

        @Override
        public void close() throws IOException {
            FileUtils.deleteDirectory(path.getParent().toFile());
        }
    }

    static final class ReplayFailure extends IOException {
        ReplayFailure(Throwable cause) {
            super("Checkpoint journal replay failed", cause);
        }
    }

    public synchronized boolean isIdle() {
        return active == null;
    }

    // A peer must not acknowledge a new image while an earlier reader can still need old journals.
    synchronized void reserve(CheckpointTask task) throws IOException {
        require(active == null, "busy checkpoint worker");
        require(task.epoch > epoch || (task.epoch == epoch && task.sequence > sequence), "duplicate task");
        epoch = task.epoch;
        sequence = task.sequence;
    }

    Image submit(CheckpointTask task) throws Exception {
        task.check(false);
        CompletableFuture<Image> future = new CompletableFuture<>();
        synchronized (this) {
            reserve(task);
            active = task;
            result = future;
        }
        try {
            return future.get(task.remaining(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // Ownership may have passed to the future just as the caller timed out.
            if (!future.cancel(false) && !future.isCompletedExceptionally()) {
                future.join().close();
            }
            if (e.getCause() instanceof ReplayFailure) {
                throw (ReplayFailure) e.getCause();
            }
            throw e;
        }
    }

    @Override
    protected void runAfterCatalogReady() {
        CheckpointTask task;
        CompletableFuture<Image> future;
        synchronized (this) {
            task = active;
            future = result;
        }
        if (task == null) {
            sampleDisk();
            return;
        }
        try {
            if (future.isCancelled()) {
                return;
            }
            Image image = generate(task);
            if (!future.complete(image)) {
                image.close();
            }
        } catch (Throwable e) {
            future.completeExceptionally(e);
        } finally {
            synchronized (this) {
                active = null;
                result = null;
            }
        }
    }

    static int heapPercent() {
        Runtime jvm = Runtime.getRuntime();
        long used = jvm.totalMemory() - jvm.freeMemory();
        return (int) (used * 100 / jvm.maxMemory());
    }

    static void resources(Path dir) throws IOException {
        require(heapPercent() < Config.metadata_checkpoint_memory_threshold, "heap pressure");
        require(Files.getFileStore(dir).getUsableSpace() > Config.checkpoint_offload_min_free_mb * 1048576L,
                "disk pressure");
    }

    private Image generate(CheckpointTask task) throws Exception {
        Env serving = Env.getServingEnv();
        require(Env.isOffloadReplay(), "wrong checkpoint thread");
        task.check(false);
        Path dir = Paths.get(serving.getImageDir());
        resources(dir);
        EditLog log = serving.getEditLog();
        long min = log.getMinJournalId();
        require(min > 0 && min <= task.base + 1 && log.getFinalizedJournalId() >= task.target
                && (serving.isMaster() || serving.getReplayedJournalId() >= task.target), "journal unavailable");
        Path stage = Files.createTempDirectory(dir, "offload-");
        long pos = task.base;
        Path image;
        try {
            try {
                VariableMgr.createDefaultSessionVariableForCkpt();
                Env copy = Env.getCurrentEnv();
                require(copy != serving, "serving env selected");
                copy.setEditLog(log);
                copy.loadImage(dir.toString());
                require(copy.getReplayedJournalId() == task.base, "image base changed");

                while (pos < task.target) {
                    require(!result.isCancelled(), "cancelled checkpoint");
                    task.check(false);
                    resources(dir);
                    pos += Math.min(1024, task.target - pos);
                    try {
                        copy.replayJournal(pos);
                        require(copy.getReplayedJournalId() == pos, "incomplete replay");
                    } catch (Exception e) {
                        throw new ReplayFailure(e);
                    }
                    if (heapPercent() >= Config.checkpoint_offload_stop_heap_percent) {
                        break;
                    }
                }
                copy.postProcessAfterMetadataReplayed(false);
                task.check(false);
                resources(dir);
                image = stage.resolve("image." + pos);
                copy.saveImage(image.toFile(), pos);
            } finally {
                release();
            }
            resources(dir);
            Files.copy(dir.resolve(Storage.VERSION_FILE), stage.resolve(Storage.VERSION_FILE));
            try (DataInputStream in = new DataInputStream(Files.newInputStream(image))) {
                IOUtils.skipFully(in, MetaHeader.read(image.toFile()).getEnd());
                require(in.readInt() == FeConstants.meta_version && in.readLong() == pos, "invalid header");
            }
            task.check(false);
            try {
                VariableMgr.createDefaultSessionVariableForCkpt();
                Env verify = Env.getCurrentEnv();
                require(verify != serving, "serving env selected");
                verify.loadImage(stage.toString());
                require(verify.getReplayedJournalId() == pos, "invalid image");
            } finally {
                release();
            }
            Image verified = new Image(image, pos);
            task.check(false);
            return verified;
        } catch (Throwable e) {
            FileUtils.deleteDirectory(stage.toFile());
            throw e;
        }
    }

    private void release() {
        Env.destroyCheckpoint();
        VariableMgr.destroyDefaultSessionVariableForCkpt();
        MetaContext.get().setMetaVersion(FeConstants.meta_version);
    }
}

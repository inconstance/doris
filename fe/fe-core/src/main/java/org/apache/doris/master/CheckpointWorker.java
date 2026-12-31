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
import org.apache.doris.ha.BDBHA;
import org.apache.doris.meta.MetaContext;
import org.apache.doris.persist.EditLog;
import org.apache.doris.persist.MetaCleaner;
import org.apache.doris.persist.Storage;
import org.apache.doris.qe.VariableMgr;
import org.apache.doris.thrift.TCheckpointProgress;
import org.apache.doris.thrift.TCheckpointStage;
import org.apache.doris.thrift.TFinishCheckpointRequest;
import org.apache.doris.thrift.TStartCheckpointRequest;
import org.apache.doris.thrift.TStatus;
import org.apache.doris.thrift.TStatusCode;

import com.google.common.base.Strings;
import org.apache.commons.io.input.CountingInputStream;
import org.apache.commons.io.output.CountingOutputStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.LongSupplier;

/** The only thread allowed to create a checkpoint Env, including after promotion. */
public final class CheckpointWorker extends MasterDaemon {
    private static final Logger LOG = LogManager.getLogger(CheckpointWorker.class);
    private TStartCheckpointRequest pendingTask;
    private TCheckpointStage stage;
    private volatile LongSupplier position;
    private boolean recoveryRequested;
    private int memoryNotEnoughCount;
    private long lastEpoch;
    private long lastTaskId;

    public CheckpointWorker() {
        super("checkpointWorker", 100);
        MetaContext context = new MetaContext();
        context.setMetaVersion(FeConstants.meta_version);
        setMetaContext(context);
    }

    public synchronized boolean isIdle() {
        return pendingTask == null && stage == null && !recoveryRequested;
    }

    public synchronized TCheckpointProgress getProgress() {
        if (stage == null) {
            return null;
        }
        return new TCheckpointProgress(lastEpoch, lastTaskId, stage, position == null ? 0 : position.getAsLong());
    }

    private synchronized void setStage(TCheckpointStage stage) {
        this.stage = stage;
        position = null;
    }

    // Count below buffering so the heartbeat never has to query the filesystem.
    public static InputStream trackRead(InputStream in) {
        if (Thread.currentThread() instanceof CheckpointWorker) {
            CheckpointWorker worker = (CheckpointWorker) Thread.currentThread();
            CountingInputStream counter = new CountingInputStream(in);
            worker.position = counter::getByteCount;
            return counter;
        }
        return in;
    }

    public static OutputStream trackWrite(OutputStream out) {
        if (Thread.currentThread() instanceof CheckpointWorker) {
            CheckpointWorker worker = (CheckpointWorker) Thread.currentThread();
            CountingOutputStream counter = new CountingOutputStream(out);
            worker.position = counter::getByteCount;
            return counter;
        }
        return out;
    }

    public TStatus setNextCheckpoint(TStartCheckpointRequest task) {
        Env env = Env.getServingEnv();
        try {
            validateRequest(env, task);
            checkDiskSpace(env);
        } catch (IOException e) {
            LOG.warn("Rejected checkpoint {}: {}", task.taskId, e.getMessage());
            return new TStatus(TStatusCode.CANCELLED);
        }
        boolean admitted = canStart(Checkpoint.getMemoryUsedPercent());
        synchronized (this) {
            if (!isIdle() || task.epoch < lastEpoch || (task.epoch == lastEpoch && task.taskId <= lastTaskId)) {
                return new TStatus(TStatusCode.CANCELLED);
            }
            lastEpoch = task.epoch;
            lastTaskId = task.taskId;
            if (!admitted) {
                // Reject immediately so the controller can try another FE while this worker reclaims memory.
                recoveryRequested = !env.isMaster();
                return new TStatus(TStatusCode.CANCELLED);
            }
            pendingTask = task;
            setStage(TCheckpointStage.QUEUED);
        }
        return new TStatus(TStatusCode.OK);
    }

    @Override
    protected void runAfterCatalogReady() {
        TStartCheckpointRequest task;
        synchronized (this) {
            if (pendingTask == null && !recoveryRequested) {
                return;
            }
            task = pendingTask;
            pendingTask = null;
        }
        Env env = Env.getServingEnv();
        TFinishCheckpointRequest result;
        try {
            if (task == null) {
                recoverMemory(env);
                return;
            }
            result = createImage(env, task);
        } catch (Exception e) {
            if (task == null) {
                LOG.warn("Cannot reclaim checkpoint memory", e);
                return;
            }
            LOG.warn("Checkpoint {} at epoch {} failed", task.taskId, task.epoch, e);
            result = new TFinishCheckpointRequest(task.epoch, task.taskId, task.worker,
                    new TStatus(TStatusCode.INTERNAL_ERROR), env.getToken());
        } finally {
            synchronized (this) {
                recoveryRequested = false;
                setStage(null);
            }
        }
        finishCheckpoint(env, task, result);
    }

    private TFinishCheckpointRequest createImage(Env env, TStartCheckpointRequest task) throws Exception {
        if (!Env.isOffloadReplay()) {
            throw new IllegalStateException("Wrong checkpoint thread");
        }
        checkEpochAndDeadline(env, task);
        if (!canStart(Checkpoint.getMemoryUsedPercent())) {
            recoverMemory(env);
            throw new IOException("Insufficient memory to start checkpoint");
        }
        memoryNotEnoughCount = 0;
        checkDiskSpace(env);
        Path dir = Paths.get(env.getImageDir());
        Storage storage = new Storage(env.getImageDir());
        if (storage.getClusterID() != task.clusterId) {
            throw new IOException("Checkpoint storage belongs to another cluster");
        }
        long local = storage.getDurableImageSeq();
        long version;
        if (local == task.target) {
            verifyImage(env, dir, local);
            version = local;
        } else {
            checkJournalRange(env.getEditLog(), local, task.target);
            version = doCheckpoint(env, task, dir, local);
            if (!env.isMaster()) {
                cleanOldImages(env);
            }
        }
        TFinishCheckpointRequest result = new TFinishCheckpointRequest(task.epoch, task.taskId, task.worker,
                new TStatus(TStatusCode.OK), env.getToken());
        result.setImageVersion(version);
        if (!task.worker.equals(task.leader)) {
            setStage(TCheckpointStage.CHECKSUM);
            result.setSha256(MetaHelper.imageDigest(dir.resolve("image." + version)));
        }
        return result;
    }

    private long doCheckpoint(Env env, TStartCheckpointRequest task, Path dir, long local) throws Exception {
        Path stage = Files.createTempDirectory(dir, "checkpoint-");
        try {
            Files.copy(dir.resolve(Storage.VERSION_FILE), stage.resolve(Storage.VERSION_FILE));
            long version = saveCheckpointImage(env, task, stage, local);
            checkEpochAndDeadline(env, task);
            verifyImage(env, stage, version);
            setStage(TCheckpointStage.PUBLISHING);
            Storage.publishImage(stage.resolve("image." + version), version, local,
                    () -> checkEpochAndDeadline(env, task));
            return version;
        } finally {
            MetaHelper.deleteTempDirectory(stage);
        }
    }

    private long saveCheckpointImage(Env env, TStartCheckpointRequest task, Path stage, long local) throws Exception {
        try {
            VariableMgr.createDefaultSessionVariableForCkpt();
            Env copy = Env.getCurrentEnv();
            copy.setEditLog(env.getEditLog());
            setStage(TCheckpointStage.LOADING);
            copy.loadImage(env.getImageDir());
            if (copy.getReplayedJournalId() != local) {
                throw new IOException("Checkpoint base changed");
            }
            long version = replayJournal(env, task, copy);
            setStage(TCheckpointStage.POST_PROCESSING);
            copy.postProcessAfterMetadataReplayed(false);
            checkEpochAndDeadline(env, task);
            checkDiskSpace(env);
            setStage(TCheckpointStage.SAVING);
            copy.saveImage(stage.resolve("image." + version).toFile(), version);
            return version;
        } finally {
            destroyCheckpointEnv();
        }
    }

    private long replayJournal(Env env, TStartCheckpointRequest task, Env copy) throws IOException {
        checkEpochAndDeadline(env, task);
        if (shouldStop(Checkpoint.getMemoryUsedPercent())) {
            throw new IOException("Checkpoint memory limit reached before replay");
        }
        setStage(TCheckpointStage.REPLAYING);
        position = copy::getReplayedJournalId;
        copy.replayJournal(task.target, () -> {
            try {
                checkEpochAndDeadline(env, task);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return shouldStop(Checkpoint.getMemoryUsedPercent());
        });
        long version = copy.getReplayedJournalId();
        if (version <= task.base || version > task.target) {
            throw new IOException("Checkpoint did not advance the leader image");
        }
        checkEpochAndDeadline(env, task);
        return version;
    }

    private void verifyImage(Env env, Path dir, long version) throws Exception {
        try {
            VariableMgr.createDefaultSessionVariableForCkpt();
            Env verifier = Env.getCurrentEnv();
            if (verifier == env) {
                throw new IllegalStateException("Serving Env cannot verify checkpoint images");
            }
            setStage(TCheckpointStage.VERIFYING);
            verifier.loadImage(dir.toString());
            if (verifier.getReplayedJournalId() != version) {
                throw new IOException("Unexpected reloaded image version");
            }
        } finally {
            destroyCheckpointEnv();
        }
    }

    private void finishCheckpoint(Env env, TStartCheckpointRequest task, TFinishCheckpointRequest result) {
        try {
            checkEpochAndDeadline(env, task);
            if (task.worker.equals(task.leader)) {
                env.getCheckpointer().finishCheckpoint(result);
            } else {
                CheckpointController.sendCheckpointRpc(env.getFeByName(task.leader),
                        client -> client.finishCheckpoint(result));
            }
        } catch (Exception e) {
            LOG.warn("Cannot report checkpoint {}: {}", task.taskId, e.getMessage());
        }
    }

    private void validateRequest(Env env, TStartCheckpointRequest task) throws IOException {
        if (Strings.isNullOrEmpty(task.leader) || !env.getNodeName().equals(task.worker)
                || task.clusterId != env.getClusterId() || task.metaVersion != FeConstants.meta_version
                || task.taskId <= 0 || task.base < 0 || task.target <= task.base) {
            throw new IOException("Invalid checkpoint request");
        }
        checkEpochAndDeadline(env, task);
    }

    private void checkEpochAndDeadline(Env env, TStartCheckpointRequest task) throws IOException {
        BDBHA.checkCheckpointEpoch(env, task.epoch, task.leader);
        if (System.currentTimeMillis() >= task.deadlineMs || env.getFeByName(task.leader) == null
                || env.getFeByName(task.worker) == null) {
            throw new IOException("Expired checkpoint or removed frontend");
        }
    }

    private void checkJournalRange(EditLog log, long local, long target) throws IOException {
        if (local > target) {
            throw new IOException("Checkpoint target precedes the local image");
        }
        long min = log.getMinJournalId();
        if (min <= 0 || min > local + 1 || log.getFinalizedJournalId() < target) {
            throw new IOException("Journal does not cover checkpoint range");
        }
    }

    void recoverMemory(Env env) {
        if (env.isMaster() || canStart(Checkpoint.getMemoryUsedPercent())) {
            memoryNotEnoughCount = 0;
            return;
        }
        env.releaseMemoryForCheckpoint();
        if (canStart(Checkpoint.getMemoryUsedPercent())) {
            memoryNotEnoughCount = 0;
        } else if (++memoryNotEnoughCount == Config.checkpoint_manual_gc_threshold && !env.isMaster()) {
            LOG.warn("Requesting GC after {} checkpoint memory rejections", memoryNotEnoughCount);
            System.gc();
            if (canStart(Checkpoint.getMemoryUsedPercent())) {
                memoryNotEnoughCount = 0;
            }
        }
    }

    private void checkDiskSpace(Env env) throws IOException {
        long available = Paths.get(env.getImageDir()).toFile().getUsableSpace();
        if (available <= Config.checkpoint_offload_min_free_mb * 1048576L) {
            throw new IOException("Insufficient checkpoint disk space");
        }
    }

    static boolean canStart(long used) {
        return used <= Config.metadata_checkpoint_memory_threshold || Config.force_do_metadata_checkpoint;
    }

    static boolean shouldStop(long used) {
        int limit = Config.checkpoint_offload_stop_heap_percent;
        return limit > 0 && used >= limit;
    }

    private void destroyCheckpointEnv() {
        Env.destroyCheckpoint();
        VariableMgr.destroyDefaultSessionVariableForCkpt();
        MetaContext.get().setMetaVersion(FeConstants.meta_version);
    }

    private void cleanOldImages(Env env) {
        try {
            new MetaCleaner(env.getImageDir()).clean();
        } catch (IOException e) {
            LOG.warn("Cannot clean old checkpoint images", e);
        }
    }
}

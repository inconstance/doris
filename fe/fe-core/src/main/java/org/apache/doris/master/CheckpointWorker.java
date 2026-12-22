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
import org.apache.doris.persist.MetaCleaner;
import org.apache.doris.persist.Storage;
import org.apache.doris.qe.VariableMgr;
import org.apache.doris.thrift.TFinishCheckpointRequest;
import org.apache.doris.thrift.TStartCheckpointRequest;
import org.apache.doris.thrift.TStatus;
import org.apache.doris.thrift.TStatusCode;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** The only thread allowed to create a checkpoint Env, including after promotion. */
public final class CheckpointWorker extends MasterDaemon {
    private static final Logger LOG = LogManager.getLogger(CheckpointWorker.class);
    private volatile TStartCheckpointRequest active;
    private long lastEpoch;
    private long lastTaskId;

    public CheckpointWorker() {
        super("checkpointWorker", 100);
        MetaContext context = new MetaContext();
        context.setMetaVersion(FeConstants.meta_version);
        setMetaContext(context);
    }

    public boolean isIdle() {
        return active == null;
    }

    public static double heapUsedPercent() {
        Runtime runtime = Runtime.getRuntime();
        return 100.0 * (runtime.totalMemory() - runtime.freeMemory()) / runtime.maxMemory();
    }

    public synchronized TStatus submit(TStartCheckpointRequest task) {
        if (!isIdle() || task.taskId <= 0 || task.epoch < lastEpoch
                || (task.epoch == lastEpoch && task.taskId <= lastTaskId)) {
            return new TStatus(TStatusCode.CANCELLED);
        }
        try {
            checkTask(Env.getServingEnv(), task);
        } catch (IOException e) {
            LOG.warn("Rejected checkpoint {}: {}", task.taskId, e.getMessage());
            return new TStatus(TStatusCode.CANCELLED);
        }
        lastEpoch = task.epoch;
        lastTaskId = task.taskId;
        active = task;
        return new TStatus(TStatusCode.OK);
    }

    private void checkTask(Env env, TStartCheckpointRequest task) throws IOException {
        if (!env.getNodeName().equals(task.worker) || task.clusterId != env.getClusterId()
                || task.metaVersion != FeConstants.meta_version || env.getFeByName(task.leader) == null
                || task.base < 0 || task.target <= task.base || System.currentTimeMillis() >= task.deadlineMs) {
            throw new IOException("Invalid or expired checkpoint " + task.taskId);
        }
        CheckpointImage.validateTerm(env, task.epoch, task.leader);
        checkHeap(heapUsedPercent());
    }

    static void checkHeap(double used) throws IOException {
        if (used >= Config.metadata_checkpoint_memory_threshold) {
            throw new IOException("Checkpoint heap limit reached");
        }
    }

    @Override
    protected void runAfterCatalogReady() {
        TStartCheckpointRequest task = active;
        if (task == null) {
            return;
        }
        Env env = Env.getServingEnv();
        TFinishCheckpointRequest result = new TFinishCheckpointRequest(task.epoch, task.taskId, task.worker,
                new TStatus(TStatusCode.INTERNAL_ERROR), env.getToken());
        try {
            CheckpointImage image = generate(env, task);
            result.setImageVersion(image.version);
            result.setSha256(image.sha256);
            result.setStatus(new TStatus(TStatusCode.OK));
        } catch (Exception e) {
            LOG.warn("Failed checkpoint {} at epoch {}", task.taskId, task.epoch, e);
        } finally {
            active = null;
        }
        try {
            if (task.worker.equals(task.leader)) {
                env.getCheckpointer().finishCheckpoint(result);
            } else {
                CheckpointController.call(env.getFeByName(task.leader), client -> client.finishCheckpoint(result));
            }
        } catch (Exception e) {
            LOG.warn("Cannot report checkpoint {}", task.taskId, e);
        }
    }

    private CheckpointImage generate(Env env, TStartCheckpointRequest task) throws Exception {
        if (!Env.isOffloadReplay()) {
            throw new IllegalStateException("Wrong checkpoint thread");
        }
        checkTask(env, task);
        Path dir = Paths.get(env.getImageDir());
        Storage storage = new Storage(dir.toString());
        long local = storage.getLatestImageSeq();
        if (local == task.target) {
            return verify(env, task, dir, local);
        }
        EditLog log = env.getEditLog();
        long min = log.getMinJournalId();
        if (local > task.target || min <= 0 || min > local + 1 || log.getFinalizedJournalId() < task.target) {
            throw new IOException("Journal does not cover checkpoint range");
        }
        if (dir.toFile().getUsableSpace() <= Config.checkpoint_offload_min_free_mb * 1048576L) {
            throw new IOException("Insufficient checkpoint disk space");
        }
        Path stage = Files.createTempDirectory(dir, "checkpoint-");
        try {
            Files.copy(dir.resolve(Storage.VERSION_FILE), stage.resolve(Storage.VERSION_FILE));
            long version = replayAndSave(env, task, stage, local);
            CheckpointImage image = verify(env, task, stage, version);
            CheckpointImage.publish(stage.resolve("image." + version), version, local, () -> checkTask(env, task));
            new MetaCleaner(env.getImageDir()).clean();
            return image;
        } finally {
            FileUtils.deleteDirectory(stage.toFile());
        }
    }

    private long replayAndSave(Env env, TStartCheckpointRequest task, Path stage, long local) throws Exception {
        try {
            VariableMgr.createDefaultSessionVariableForCkpt();
            Env copy = Env.getCurrentEnv();
            copy.setEditLog(env.getEditLog());
            copy.loadImage(env.getImageDir());
            if (copy.getReplayedJournalId() != local) {
                throw new IOException("Checkpoint base changed");
            }
            checkTask(env, task);
            copy.replayJournal(task.target, () -> {
                try {
                    checkTask(env, task);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return shouldStop(heapUsedPercent());
            });
            long version = copy.getReplayedJournalId();
            if (version <= task.base || version > task.target) {
                throw new IOException("No checkpoint progress beyond " + task.base);
            }
            checkTask(env, task);
            copy.postProcessAfterMetadataReplayed(false);
            checkTask(env, task);
            copy.saveImage(stage.resolve("image." + version).toFile(), version);
            return version;
        } finally {
            release();
        }
    }

    static boolean shouldStop(double used) {
        int limit = Config.checkpoint_offload_stop_heap_percent;
        return limit > 0 && used >= limit;
    }

    private CheckpointImage verify(Env env, TStartCheckpointRequest task, Path dir, long version) throws Exception {
        checkTask(env, task);
        try {
            VariableMgr.createDefaultSessionVariableForCkpt();
            Env verify = Env.getCurrentEnv();
            verify.loadImage(dir.toString());
            if (verify.getReplayedJournalId() != version) {
                throw new IOException("Unexpected reloaded image version");
            }
        } finally {
            release();
        }
        return new CheckpointImage(version, CheckpointImage.digest(dir.resolve("image." + version)));
    }

    private void release() {
        Env.destroyCheckpoint();
        VariableMgr.destroyDefaultSessionVariableForCkpt();
        MetaContext.get().setMetaVersion(FeConstants.meta_version);
    }
}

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
import org.apache.doris.common.ClientPool;
import org.apache.doris.common.Config;
import org.apache.doris.common.FeConstants;
import org.apache.doris.ha.BDBHA;
import org.apache.doris.persist.MetaCleaner;
import org.apache.doris.persist.Storage;
import org.apache.doris.system.Frontend;
import org.apache.doris.thrift.FrontendService;
import org.apache.doris.thrift.TCheckpointProgress;
import org.apache.doris.thrift.TCheckpointStage;
import org.apache.doris.thrift.TFinishCheckpointRequest;
import org.apache.doris.thrift.TNetworkAddress;
import org.apache.doris.thrift.TStartCheckpointRequest;
import org.apache.doris.thrift.TStatus;
import org.apache.doris.thrift.TStatusCode;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.thrift.TException;

import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantReadWriteLock;

final class CheckpointController {
    private static final Logger LOG = LogManager.getLogger(CheckpointController.class);
    private final Map<String, Long> lastFailedTime = new HashMap<>();
    private long nextTaskId;
    private long digestVersion;
    private String imageDigest;
    private volatile Attempt pending;

    void runCheckpoint(ReentrantReadWriteLock backupLock) throws Exception {
        Env env = Env.getServingEnv();
        long epoch = env.getEpoch();
        BDBHA.checkCheckpointEpoch(env, epoch, env.getNodeName());
        long base = new Storage(env.getImageDir()).getLatestImageSeq();
        long finalized = env.getEditLog().getFinalizedJournalId();
        if (finalized > base) {
            createImage(env, epoch, base, finalized);
        }

        // A failed attempt may still have installed an image before losing the callback.
        BDBHA.checkCheckpointEpoch(env, epoch, env.getNodeName());
        Storage storage = new Storage(env.getImageDir());
        long version = storage.getDurableImageSeq();
        if (version == 0) {
            return;
        }
        List<Frontend> members = env.getFrontends(null);
        long deleteVersion = 0;
        if (pushImage(env, epoch, storage, members)) {
            long minReplayed = getMinReplayedJournalId(env, members, version);
            deleteVersion = Math.min(storage.getLatestValidatedImageSeq(), minReplayed);
        }

        // A backup reads both the image and the journals. Network I/O must finish before taking this lock.
        backupLock.writeLock().lock();
        try {
            BDBHA.checkCheckpointEpoch(env, epoch, env.getNodeName());
            if (deleteVersion > 0) {
                deleteOldJournals(env, epoch, members, deleteVersion);
            }
            new MetaCleaner(env.getImageDir()).clean();
        } finally {
            backupLock.writeLock().unlock();
        }
    }

    private void createImage(Env env, long epoch, long base, long target)
            throws IOException, InterruptedException {
        Attempt attempt = selectWorker(env, epoch, base, target);
        if (attempt == null) {
            LOG.warn("No worker accepted checkpoint {}", target);
            return;
        }
        TStartCheckpointRequest task = attempt.task;
        try {
            TFinishCheckpointRequest result = attempt.waitForCheckpoint(env);
            if (!task.worker.equals(task.leader)) {
                downloadImage(env, attempt, result);
            }
            lastFailedTime.clear();
            LOG.info("Checkpoint {} on {} advanced {} to {} (target {})",
                    task.taskId, task.worker, base, result.imageVersion, target);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            lastFailedTime.put(task.worker, System.currentTimeMillis());
            LOG.warn("Checkpoint {} on {} failed", task.taskId, task.worker, e);
        } finally {
            pending = null;
        }
    }

    private Attempt selectWorker(Env env, long epoch, long base, long target) throws IOException {
        List<Frontend> candidates = env.getFrontends(null);
        orderWorkers(candidates, env.getNodeName());
        for (Frontend worker : candidates) {
            BDBHA.checkCheckpointEpoch(env, epoch, env.getNodeName());
            TStartCheckpointRequest task = new TStartCheckpointRequest(epoch, ++nextTaskId, env.getNodeName(),
                    worker.getNodeName(), base, target,
                    System.currentTimeMillis() + Config.checkpoint_offload_timeout_seconds * 1000L,
                    env.getClusterId(), FeConstants.meta_version, env.getToken());
            // Completion can race the return of startCheckpoint, even for a local worker.
            pending = new Attempt(task);
            try {
                if (startCheckpoint(env, worker, task).getStatusCode() == TStatusCode.OK) {
                    return pending;
                }
            } catch (Exception e) {
                // A lost reply does not mean rejection. Keep the original callback and deadline.
                LOG.warn("Unknown acceptance of checkpoint {} on {}", task.taskId, task.worker, e);
                return pending;
            }
            pending = null;
        }
        return null;
    }

    void orderWorkers(List<Frontend> candidates, String leader) {
        candidates.removeIf(fe -> !fe.isAlive() && !leader.equals(fe.getNodeName()));
        // Freeze heartbeat values for the duration of the sort.
        Map<Frontend, Double> heap = new HashMap<>();
        for (Frontend fe : candidates) {
            heap.put(fe, leader.equals(fe.getNodeName()) ? Double.POSITIVE_INFINITY : fe.getHeapUsedPercent());
        }
        candidates.sort(Comparator.comparingLong((Frontend fe) -> lastFailedTime.getOrDefault(fe.getNodeName(), -1L))
                .thenComparingDouble(heap::get));
    }

    private TStatus startCheckpoint(Env env, Frontend worker, TStartCheckpointRequest task) throws Exception {
        if (task.worker.equals(task.leader)) {
            return env.getCheckpointWorker().setNextCheckpoint(task);
        }
        return sendCheckpointRpc(worker, client -> client.startCheckpoint(task));
    }

    TStatus finishCheckpoint(TFinishCheckpointRequest result) {
        Attempt attempt = pending;
        if (attempt == null) {
            return new TStatus(TStatusCode.CANCELLED);
        }
        try {
            attempt.checkLeadership(Env.getServingEnv());
            if (attempt.acceptResult(result)) {
                return new TStatus(TStatusCode.OK);
            }
        } catch (IOException e) {
            LOG.warn("Rejected checkpoint {}: {}", result.taskId, e.getMessage());
        }
        return new TStatus(TStatusCode.CANCELLED);
    }

    private void downloadImage(Env env, Attempt attempt, TFinishCheckpointRequest result) throws IOException {
        Frontend worker = env.getFeByName(result.worker);
        if (worker == null) {
            throw new IOException("Worker removed before download");
        }
        // Independently created images at the same position can have different bytes.
        if (MetaHelper.downloadImage(env, worker, result.imageVersion, result.sha256,
                () -> attempt.checkLeadership(env))) {
            imageDigest = result.sha256;
            digestVersion = result.imageVersion;
        }
    }

    private boolean pushImage(Env env, long epoch, Storage storage, List<Frontend> members) throws IOException {
        long version = storage.getLatestImageSeq();
        boolean allInstalled = true;
        for (Frontend peer : members) {
            if (peer.getNodeName().equals(env.getNodeName())) {
                continue;
            }
            // Formal images are immutable. Only cache the digest, never a peer's acknowledgement.
            if (digestVersion != version) {
                imageDigest = MetaHelper.imageDigest(storage.getImageFile(version).toPath());
                digestVersion = version;
            }
            BDBHA.checkCheckpointEpoch(env, epoch, env.getNodeName());
            try {
                MetaHelper.pushImage(env, peer, epoch, version, imageDigest);
            } catch (IOException e) {
                LOG.warn("Cannot confirm image {} on {}", version, peer.getNodeName(), e);
                allInstalled = false;
            }
        }
        return allInstalled;
    }

    private long getMinReplayedJournalId(Env env, List<Frontend> members, long version) {
        long minimum = version;
        for (Frontend peer : members) {
            if (peer.getNodeName().equals(env.getNodeName())) {
                continue;
            }
            try {
                minimum = Math.min(minimum, MetaHelper.getReplayedJournalId(peer));
            } catch (IOException e) {
                LOG.warn("Cannot read replay position from {}", peer.getNodeName(), e);
                return 0;
            }
        }
        return minimum;
    }

    private void deleteOldJournals(Env env, long epoch, List<Frontend> members, long deleteVersion) {
        try {
            env.cleanCheckpointJournals(members, epoch, deleteVersion);
        } catch (IOException e) {
            LOG.warn("Deferring journal cleanup: {}", e.getMessage());
        }
    }

    static final class Attempt {
        private final TStartCheckpointRequest task;
        private final CompletableFuture<TFinishCheckpointRequest> completion = new CompletableFuture<>();

        private TCheckpointProgress lastProgress;
        private long lastAdvanceNs = System.nanoTime();
        private long missingSinceNs = -1;

        Attempt(TStartCheckpointRequest task) {
            this.task = task;
        }

        boolean acceptResult(TFinishCheckpointRequest result) {
            if (result.epoch != task.epoch || result.taskId != task.taskId || !task.worker.equals(result.worker)
                    || System.currentTimeMillis() >= task.deadlineMs) {
                return false;
            }
            if (result.status.getStatusCode() == TStatusCode.OK) {
                if (result.imageVersion <= task.base || result.imageVersion > task.target) {
                    return false;
                }
                if (!task.worker.equals(task.leader)
                        && (!result.isSetSha256() || !result.sha256.matches("[0-9a-f]{64}"))) {
                    return false;
                }
            }
            return completion.complete(result);
        }

        void checkLeadership(Env env) throws IOException {
            BDBHA.checkCheckpointEpoch(env, task.epoch, task.leader);
            if (System.currentTimeMillis() >= task.deadlineMs || env.getFeByName(task.worker) == null) {
                throw new IOException("Expired checkpoint or removed worker");
            }
        }

        void checkProgress(TCheckpointProgress progress, long nowNs) throws IOException {
            if (progress == null || progress.epoch != task.epoch || progress.taskId != task.taskId) {
                // Allow stale samples at submission and idle samples racing the completion RPC.
                if (missingSinceNs == -1) {
                    missingSinceNs = nowNs;
                }
                if (nowNs - missingSinceNs >= TimeUnit.SECONDS.toNanos(3L * Config.heartbeat_interval_second)) {
                    throw new IOException("Worker no longer reports checkpoint " + task.taskId);
                }
                return;
            }
            missingSinceNs = -1;
            if (lastProgress == null || progress.stage != lastProgress.stage
                    || progress.position > lastProgress.position) {
                lastProgress = progress;
                lastAdvanceNs = nowNs;
            }
            // Post-processing has no reliable work counter. The overall deadline still applies.
            int timeout = Config.checkpoint_offload_progress_timeout_seconds;
            if (progress.stage != TCheckpointStage.POST_PROCESSING && timeout > 0
                    && nowNs - lastAdvanceNs >= TimeUnit.SECONDS.toNanos(timeout)) {
                throw new IOException("No progress on " + progress);
            }
        }

        TFinishCheckpointRequest waitForCheckpoint(Env env) throws Exception {
            while (true) {
                checkLeadership(env);
                long remaining = Math.max(1, task.deadlineMs - System.currentTimeMillis());
                try {
                    TFinishCheckpointRequest result = completion.get(Math.min(1000, remaining), TimeUnit.MILLISECONDS);
                    checkLeadership(env);
                    if (result.status.getStatusCode() != TStatusCode.OK) {
                        throw new IOException("Worker failed to create checkpoint");
                    }
                    return result;
                } catch (TimeoutException waiting) {
                    Frontend worker = env.getFeByName(task.worker);
                    if (task.worker.equals(task.leader)) {
                        checkProgress(env.getCheckpointWorker().getProgress(), System.nanoTime());
                    } else if (worker == null || !worker.isAlive()) {
                        throw new IOException("Checkpoint worker unavailable: " + task.worker);
                    } else {
                        checkProgress(worker.getCheckpointProgress(), System.nanoTime());
                    }
                }
            }
        }
    }

    interface CheckpointRpc {
        TStatus invoke(FrontendService.Client client) throws TException;
    }

    static TStatus sendCheckpointRpc(Frontend fe, CheckpointRpc rpc) throws Exception {
        TNetworkAddress address = new TNetworkAddress(fe.getHost(),
                fe.getRpcPort() > 0 ? fe.getRpcPort() : Config.rpc_port);
        FrontendService.Client client = ClientPool.frontendPool.borrowObject(address);
        try {
            TStatus status = rpc.invoke(client);
            ClientPool.frontendPool.returnObject(address, client);
            return status;
        } catch (Exception e) {
            ClientPool.frontendPool.invalidateObject(address, client);
            throw e;
        }
    }
}

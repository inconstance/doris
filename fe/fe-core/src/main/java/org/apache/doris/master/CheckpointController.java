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
import org.apache.doris.persist.MetaCleaner;
import org.apache.doris.persist.Storage;
import org.apache.doris.system.Frontend;
import org.apache.doris.thrift.FrontendService;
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
    private long sequence;
    private volatile Attempt pending;

    void run(ReentrantReadWriteLock lock) throws Exception {
        Env env = Env.getServingEnv();
        long epoch = env.getEpoch();
        CheckpointImage.validateTerm(env, epoch, env.getNodeName());
        Storage storage = new Storage(env.getImageDir());
        long base = storage.getLatestImageSeq();
        long target = target(base, env.getEditLog().getFinalizedJournalId(), Config.checkpoint_offload_max_entries);
        if (target > base) {
            generate(env, epoch, base, target);
        }
        // Retry distribution and reclamation even if this round produced no new image.
        CheckpointImage.validateTerm(env, epoch, env.getNodeName());
        try {
            distributeAndClean(env, epoch, lock);
        } finally {
            new MetaCleaner(env.getImageDir()).clean();
        }
    }

    static long target(long base, long finalized, long limit) {
        return limit > 0 && finalized - base > limit ? base + limit : finalized;
    }

    static void orderWorkers(List<Frontend> candidates, String leader) {
        Map<Frontend, Double> heap = new HashMap<>();
        candidates.removeIf(fe -> !fe.isAlive() && !leader.equals(fe.getNodeName()));
        for (Frontend fe : candidates) {
            heap.put(fe, leader.equals(fe.getNodeName()) ? Double.POSITIVE_INFINITY : fe.getHeapUsedPercent());
        }
        candidates.sort(Comparator.comparingDouble(heap::get));
    }

    private void generate(Env env, long epoch, long base, long target) throws Exception {
        List<Frontend> workers = env.getFrontends(null);
        orderWorkers(workers, env.getNodeName());
        for (Frontend worker : workers) {
            CheckpointImage.validateTerm(env, epoch, env.getNodeName());
            TStartCheckpointRequest task = new TStartCheckpointRequest(epoch, ++sequence, env.getNodeName(),
                    worker.getNodeName(), base, target,
                    System.currentTimeMillis() + Config.checkpoint_offload_timeout_seconds * 1000L,
                    env.getClusterId(), FeConstants.meta_version, env.getToken());
            Attempt attempt = new Attempt(task);
            pending = attempt;
            try {
                boolean local = task.leader.equals(task.worker);
                TStatus status = local ? env.getCheckpointWorker().submit(task)
                        : call(worker, client -> client.startCheckpoint(task));
                if (status.getStatusCode() != TStatusCode.OK) {
                    continue;
                }
                CheckpointImage image = attempt.await(env);
                if (!local) {
                    image.download(env, worker, () -> attempt.checkLeader(env));
                }
                LOG.info("Checkpoint {} from {} advanced {} to {} (target {})",
                        task.taskId, task.worker, base, image.version, target);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                LOG.warn("Checkpoint {} on {} failed", task.taskId, task.worker, e);
                if (new Storage(env.getImageDir()).getLatestImageSeq() != base) {
                    return;
                }
            } finally {
                pending = null;
            }
        }
    }

    TStatus finishCheckpoint(TFinishCheckpointRequest result) {
        Attempt attempt = pending;
        return new TStatus(attempt != null && attempt.complete(result) ? TStatusCode.OK : TStatusCode.CANCELLED);
    }

    // Register before sending the RPC. Even an immediate local completion belongs to exactly one attempt.
    static final class Attempt {
        private final TStartCheckpointRequest task;
        private final CompletableFuture<TFinishCheckpointRequest> completion = new CompletableFuture<>();

        Attempt(TStartCheckpointRequest task) {
            this.task = task;
        }

        boolean complete(TFinishCheckpointRequest result) {
            if (result.epoch != task.epoch || result.taskId != task.taskId || !task.worker.equals(result.worker)
                    || System.currentTimeMillis() >= task.deadlineMs) {
                return false;
            }
            if (result.status.getStatusCode() == TStatusCode.OK
                    && (result.imageVersion <= task.base || result.imageVersion > task.target
                    || result.sha256 == null || !result.sha256.matches("[0-9a-f]{64}"))) {
                return false;
            }
            return completion.complete(result);
        }

        void checkLeader(Env env) throws IOException {
            CheckpointImage.validateTerm(env, task.epoch, task.leader);
            if (System.currentTimeMillis() >= task.deadlineMs || env.getFeByName(task.worker) == null) {
                throw new IOException("Expired checkpoint or removed worker");
            }
        }

        CheckpointImage await(Env env) throws Exception {
            while (true) {
                checkLeader(env);
                try {
                    TFinishCheckpointRequest result = completion.get(1, TimeUnit.SECONDS);
                    checkLeader(env);
                    if (result.status.getStatusCode() != TStatusCode.OK) {
                        throw new IOException("Worker failed to create checkpoint");
                    }
                    return new CheckpointImage(result.imageVersion, result.sha256);
                } catch (TimeoutException waiting) {
                    // Check leadership while the worker is replaying.
                }
            }
        }
    }

    private void distributeAndClean(Env env, long epoch, ReentrantReadWriteLock lock) throws IOException {
        Storage storage = new Storage(env.getImageDir());
        long version = storage.getLatestImageSeq();
        if (version == 0) {
            return;
        }
        long safe = Math.min(version, storage.getLatestValidatedImageSeq());
        List<Frontend> members = env.getFrontends(null);
        CheckpointImage image = null;
        for (Frontend peer : members) {
            if (peer.getNodeName().equals(env.getNodeName())) {
                continue;
            }
            try {
                CheckpointImage.Progress progress = CheckpointImage.readProgress(peer);
                if (progress.installed < version) {
                    if (image == null) {
                        String digest = CheckpointImage.digest(storage.getImageFile(version).toPath());
                        image = new CheckpointImage(version, digest);
                    }
                    image.push(env, peer, epoch);
                }
                safe = Math.min(safe, progress.replayed);
            } catch (Exception e) {
                LOG.warn("Deferring journal cleanup, cannot confirm {}", peer.getNodeName(), e);
                safe = 0;
            }
        }
        if (safe > 0) {
            lock.writeLock().lock();
            try {
                env.cleanCheckpointJournals(members, epoch, safe);
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    interface Rpc {
        TStatus invoke(FrontendService.Client client) throws TException;
    }

    static TStatus call(Frontend fe, Rpc rpc) throws Exception {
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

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
import org.apache.doris.common.Pair;
import org.apache.doris.persist.MetaCleaner;
import org.apache.doris.persist.Storage;
import org.apache.doris.system.Frontend;
import org.apache.doris.system.FrontendHbResponse;
import org.apache.doris.thrift.TCheckpointResources;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.apache.doris.master.CheckpointTask.require;

/** Only entered by the serialized leader checkpointer. Never selects the checkpoint Env. */
final class CheckpointController {
    private static final Logger LOG = LogManager.getLogger(CheckpointController.class);
    private long sequence;
    private CheckpointTask pending;
    private String digest;

    static void orderWorkers(List<Frontend> candidates, String leader, long base, long target, long now) {
        // Freeze the ranking for this round even if a new heartbeat arrives during sorting.
        Map<Frontend, Integer> heap = new HashMap<>();
        long maxAge = Math.max(1, Config.heartbeat_interval_second) * 3000L;
        for (Frontend fe : candidates) {
            FrontendHbResponse hb = fe.getCheckpointHeartbeat();
            if (hb == null || hb.getHbTime() > now || now - hb.getHbTime() > maxAge
                    || hb.getReplayedJournalId() < target) {
                continue;
            }
            TCheckpointResources resources = hb.getCheckpointResources();
            int percent = resources.getHeapUsedPercent();
            if (resources.isAvailable() && resources.getImageVersion() == base && percent >= 0 && percent <= 100
                    && percent < Config.metadata_checkpoint_memory_threshold
                    && resources.getUsableBytes() > Config.checkpoint_offload_min_free_mb * 1048576L) {
                heap.put(fe, percent);
            }
        }
        candidates.removeIf(fe -> !leader.equals(fe.getNodeName()) && (!fe.isAlive() || !heap.containsKey(fe)));
        // Every eligible replica competes on heap usage. Keep the leader as the last resort.
        candidates.sort(Comparator.comparingInt(fe ->
                leader.equals(fe.getNodeName()) ? Integer.MAX_VALUE : heap.get(fe)));
    }

    static long target(long base, long finalized, long limit) {
        return limit > 0 && finalized - base > limit ? base + limit : finalized;
    }

    private CheckpointTask task(Env env, Frontend fe, long base, long target) {
        return new CheckpointTask(env.getClusterId(), env.getEpoch(), ++sequence, base, target,
                env.getNodeName(), fe.getNodeName(),
                System.currentTimeMillis() + Config.checkpoint_offload_timeout_seconds * 1000L);
    }

    void run(ReentrantReadWriteLock lock) throws Exception {
        Env env = Env.getServingEnv();
        require(env.isMaster() && env.isReady() && env.getEpoch() > 0, "not active leader");
        Storage storage = new Storage(env.getImageDir());
        long base = storage.getLatestImageSeq();
        if (pending != null && (pending.epoch != env.getEpoch() || pending.target != base)) {
            pending = null;
        }
        if (pending == null) {
            long target = target(base, env.getEditLog().getFinalizedJournalId(), Config.checkpoint_offload_max_entries);
            if (target <= base) {
                return;
            }
            List<Frontend> candidates = env.getFrontends(null);
            orderWorkers(candidates, env.getNodeName(), base, target, System.currentTimeMillis());
            for (Frontend fe : candidates) {
                CheckpointTask attempt = task(env, fe, base, target);
                attempt.check(true);
                try {
                    Pair<CheckpointTask, String> result = CheckpointTransfer.generate(attempt, fe);
                    pending = result.first;
                    digest = result.second;
                    LOG.info("Published checkpoint {} from {} epoch {} task {}", pending.target, fe.getNodeName(),
                            attempt.epoch, attempt.sequence);
                    break;
                } catch (CheckpointWorker.ReplayFailure e) {
                    throw e;
                } catch (Exception e) {
                    LOG.warn("Failed checkpoint {} on {}", target, fe.getNodeName(), e);
                    // Never retry over a successfully renamed image, even if directory sync failed.
                    if (new Storage(env.getImageDir()).getLatestImageSeq() != base) {
                        throw e;
                    }
                }
            }
            require(pending != null, "no worker completed checkpoint");
        }
        distribute(env, lock);
        pending = null;
    }

    private void distribute(Env env, ReentrantReadWriteLock lock) throws IOException {
        Storage storage = new Storage(env.getImageDir());
        require(storage.getLatestImageSeq() == pending.target, "published image changed");
        Path image = storage.getImageFile(pending.target).toPath();
        long safe = Math.min(pending.base, storage.getLatestValidatedImageSeq());
        List<Frontend> members = env.getFrontends(null);
        for (Frontend fe : members) {
            if (fe.getNodeName().equals(env.getNodeName())) {
                continue;
            }
            CheckpointTask transfer = task(env, fe, pending.base, pending.target);
            require(transfer.epoch == pending.epoch, "term changed");
            long replayed = CheckpointTransfer.push(transfer, fe, image, digest);
            require(replayed >= 0, "missing peer replay progress");
            safe = Math.min(safe, replayed);
        }
        lock.writeLock().lock();
        try {
            env.cleanCheckpointJournals(members, pending.epoch, safe);
            new MetaCleaner(env.getImageDir()).clean();
            LOG.info("Distributed checkpoint {}, journal watermark {}", pending.target, safe);
        } finally {
            lock.writeLock().unlock();
        }
    }
}

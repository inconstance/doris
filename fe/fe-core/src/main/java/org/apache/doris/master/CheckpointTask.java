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
import org.apache.doris.ha.BDBHA;

import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;

// The sequence is scoped to a fenced leader. The signed wire form also binds both endpoints.
final class CheckpointTask {
    final long epoch;
    final long sequence;
    final long base;
    final long target;
    final String leader;
    final String worker;
    final long expires;
    private final int cluster;
    private final long deadline;

    CheckpointTask(int cluster, long epoch, long sequence, long base, long target,
            String leader, String worker, long expires) {
        this.cluster = cluster;
        this.epoch = epoch;
        this.sequence = sequence;
        this.base = base;
        this.target = target;
        this.leader = leader;
        this.worker = worker;
        this.expires = expires;
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.min(expires - System.currentTimeMillis(), Config.checkpoint_offload_timeout_seconds * 1000L));
    }

    CheckpointTask completed(long actual) throws IOException {
        remaining();
        require(base < actual && actual <= target, "invalid completed journal");
        return new CheckpointTask(cluster, epoch, sequence, base, actual, leader, worker, expires);
    }

    String wire() {
        return "v1:" + FeConstants.meta_version + ":" + cluster + ":" + epoch + ":" + sequence + ":"
                + base + ":" + target + ":" + leader + ":" + worker + ":" + expires;
    }

    static CheckpointTask parse(String wire) throws IOException {
        String[] v = wire.split(":", -1);
        require(v.length == 10, "invalid task");
        CheckpointTask t = new CheckpointTask(Integer.parseInt(v[2]), Long.parseLong(v[3]), Long.parseLong(v[4]),
                Long.parseLong(v[5]), Long.parseLong(v[6]), v[7], v[8], Long.parseLong(v[9]));
        require(t.wire().equals(wire) && t.sequence > 0 && t.epoch > 0 && t.base >= 0 && t.target > t.base,
                "invalid task or metadata version");
        return t;
    }

    static String sign(String token, String data) throws IOException {
        require(token != null && !token.isEmpty(), "missing cluster token");
        return new HmacUtils(HmacAlgorithms.HMAC_SHA_256, token).hmacHex("doris-checkpoint/" + data);
    }

    static void authenticate(String token, String data, String signature) throws IOException {
        require(signature != null && MessageDigest.isEqual(sign(token, data).getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII)), "invalid checkpoint signature");
    }

    int remaining() throws IOException {
        long ms = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        require(ms > 0 && expires >= System.currentTimeMillis(), "checkpoint timeout");
        return (int) Math.min(ms, Integer.MAX_VALUE);
    }

    void check(boolean controller) throws IOException {
        remaining();
        Env env = Env.getServingEnv();
        boolean localLeader = controller || leader.equals(worker);
        require(env.isReady() && env.getClusterId() == cluster && env.isMaster() == localLeader
                && (controller ? leader : worker).equals(env.getNodeName())
                && env.getFeByName(worker) != null && env.getFeByName(leader) != null
                && (!localLeader || env.getEpoch() == epoch)
                && env.getHaProtocol() instanceof BDBHA
                && ((BDBHA) env.getHaProtocol()).matchesCheckpointTerm(epoch, leader), "stale checkpoint term");
    }

    static void require(boolean condition, String message) throws IOException {
        if (!condition) {
            throw new IOException(message);
        }
    }
}

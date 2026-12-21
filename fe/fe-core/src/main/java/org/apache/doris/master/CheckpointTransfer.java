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
import org.apache.doris.common.util.HttpURLUtil;
import org.apache.doris.common.util.NetUtils;
import org.apache.doris.persist.MetaCleaner;
import org.apache.doris.persist.Storage;
import org.apache.doris.system.Frontend;

import com.google.common.util.concurrent.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.codec.digest.DigestUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import static org.apache.doris.master.CheckpointTask.require;

/** A POST owns the worker result until the stream closes. PUT installs a verified copy on a peer. */
public final class CheckpointTransfer {
    private static final String TASK = "X-Doris-Checkpoint";
    private static final String MAC = "X-Doris-Signature";
    private static final String SHA = "X-Doris-Sha256";
    private static final String REPLAY = "X-Doris-Replayed";

    private CheckpointTransfer() {
    }

    public static void serve(HttpServletRequest request, HttpServletResponse response) throws Exception {
        Env env = Env.getServingEnv();
        require(env.getCheckpointWorker() != null && !env.isMaster(), "offload unavailable");
        String wire = request.getHeader(TASK);
        if ("HEAD".equals(request.getMethod())) {
            CheckpointTask.authenticate(env.getToken(), "probe/" + wire, request.getHeader(MAC));
            CheckpointTask task = CheckpointTask.parse(wire);
            task.check(false);
            CheckpointWorker.resources(Paths.get(env.getImageDir()));
            require(env.getCheckpointWorker().isIdle() && env.getReplayedJournalId() >= task.target
                    && new Storage(env.getImageDir()).getLatestImageSeq() == task.base, "worker is behind");
            String heap = Integer.toString(CheckpointWorker.heapPercent());
            response.setHeader("X-Doris-Heap", heap);
            response.setHeader(MAC, CheckpointTask.sign(env.getToken(), "heap/" + wire + "/" + heap));
            return;
        }
        boolean push = "PUT".equals(request.getMethod());
        long size = request.getContentLengthLong();
        String digest = request.getHeader(SHA);
        String message = push ? "install/" + wire + "/" + size + "/" + digest : "generate/" + wire;
        CheckpointTask.authenticate(env.getToken(), message, request.getHeader(MAC));
        CheckpointTask task = CheckpointTask.parse(wire);
        task.check(false);
        if (push) {
            env.getCheckpointWorker().reserve(task);
            install(task, request.getInputStream(), size, digest, false);
            new MetaCleaner(env.getImageDir()).clean();
            String replay = Long.toString(env.getReplayedJournalId());
            task.check(false);
            response.setHeader(REPLAY, replay);
            response.setHeader(MAC, CheckpointTask.sign(env.getToken(), "ack/" + message + "/" + replay));
            response.setStatus(200);
            return;
        }
        try (CheckpointWorker.Image image = env.getCheckpointWorker().submit(task)) {
            task.check(false);
            size = Files.size(image.path);
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(size);
            response.setHeader(SHA, image.digest);
            response.setHeader(REPLAY, Long.toString(image.actual));
            response.setHeader(MAC, CheckpointTask.sign(env.getToken(),
                    "result/" + wire + "/" + image.actual + "/" + size + "/" + image.digest));
            Files.copy(image.path, response.getOutputStream());
        } catch (CheckpointWorker.ReplayFailure e) {
            response.setHeader(MAC, CheckpointTask.sign(env.getToken(), "replay-failure/" + wire));
            response.setStatus(422);
            org.apache.logging.log4j.LogManager.getLogger(CheckpointTransfer.class).warn("Replay failed", e);
        }
    }

    private static HttpURLConnection open(CheckpointTask task, Frontend fe, String method, String message)
            throws IOException {
        task.check(true);
        String url = "http://" + NetUtils.getHostPortInAccessibleFormat(fe.getHost(), Config.http_port)
                + "/checkpoint";
        HttpURLConnection c = HttpURLUtil.getConnectionWithNodeIdent(url);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setRequestProperty(TASK, task.wire());
        c.setRequestProperty(MAC, CheckpointTask.sign(Env.getServingEnv().getToken(), message));
        c.setConnectTimeout(Math.min(task.remaining(), 3000));
        c.setReadTimeout(task.remaining());
        return c;
    }

    static int probe(CheckpointTask task, Frontend fe) throws IOException {
        HttpURLConnection c = open(task, fe, "HEAD", "probe/" + task.wire());
        try {
            c.setReadTimeout(Math.min(task.remaining(), 3000));
            require(c.getResponseCode() == 200, "unavailable worker");
            String heap = c.getHeaderField("X-Doris-Heap");
            CheckpointTask.authenticate(Env.getServingEnv().getToken(), "heap/" + task.wire() + "/" + heap,
                    c.getHeaderField(MAC));
            return Integer.parseInt(heap);
        } finally {
            c.disconnect();
        }
    }

    static Pair<CheckpointTask, String> generate(CheckpointTask task, Frontend fe) throws Exception {
        Env env = Env.getServingEnv();
        if (task.leader.equals(task.worker)) {
            try (CheckpointWorker.Image image = env.getCheckpointWorker().submit(task);
                    InputStream in = Files.newInputStream(image.path)) {
                CheckpointTask completed = task.completed(image.actual);
                install(completed, in, Files.size(image.path), image.digest, true);
                return Pair.of(completed, image.digest);
            }
        }
        HttpURLConnection c = open(task, fe, "POST", "generate/" + task.wire());
        try {
            if (c.getResponseCode() == 422) {
                CheckpointTask.authenticate(env.getToken(), "replay-failure/" + task.wire(), c.getHeaderField(MAC));
                throw new CheckpointWorker.ReplayFailure(null);
            }
            require(c.getResponseCode() == 200, "worker rejected checkpoint");
            long actual = Long.parseLong(c.getHeaderField(REPLAY));
            CheckpointTask completed = task.completed(actual);
            long size = c.getContentLengthLong();
            String digest = c.getHeaderField(SHA);
            String result = "result/" + task.wire() + "/" + actual + "/" + size + "/" + digest;
            CheckpointTask.authenticate(env.getToken(), result, c.getHeaderField(MAC));
            try (InputStream in = c.getInputStream()) {
                install(completed, in, size, digest, true);
            }
            return Pair.of(completed, digest);
        } finally {
            c.disconnect();
        }
    }

    static long push(CheckpointTask task, Frontend fe, Path image, String digest) throws IOException {
        long size = Files.size(image);
        String message = "install/" + task.wire() + "/" + size + "/" + digest;
        HttpURLConnection c = open(task, fe, "PUT", message);
        try {
            c.setRequestProperty(SHA, digest);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(size);
            try (OutputStream out = c.getOutputStream()) {
                Files.copy(image, out);
            }
            require(c.getResponseCode() == 200, "peer rejected checkpoint");
            String replay = c.getHeaderField(REPLAY);
            CheckpointTask.authenticate(Env.getServingEnv().getToken(), "ack/" + message + "/" + replay,
                    c.getHeaderField(MAC));
            task.check(true);
            return Long.parseLong(replay);
        } finally {
            c.disconnect();
        }
    }

    static void receive(InputStream in, Path file, long size, String expected, CheckpointTask task) throws IOException {
        require(size > 0 && size < Files.getFileStore(file).getUsableSpace()
                - Config.checkpoint_offload_min_free_mb * 1048576L, "invalid size or insufficient space");
        byte[] buffer = new byte[65536];
        int limit = Config.checkpoint_offload_transfer_mb_per_second;
        RateLimiter limiter = limit > 0 ? RateLimiter.create(limit * 1048576.0) : null;
        try (OutputStream out = Files.newOutputStream(file)) {
            long remaining = size;
            while (remaining > 0) {
                task.remaining();
                int n = in.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                require(n > 0, "truncated checkpoint");
                if (limiter != null) {
                    limiter.acquire(n);
                }
                out.write(buffer, 0, n);
                remaining -= n;
            }
            require(in.read() == -1, "excess checkpoint bytes");
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        try (InputStream staged = Files.newInputStream(file)) {
            require(DigestUtils.sha256Hex(staged).equals(expected), "checkpoint checksum mismatch");
        }
    }

    private static void install(CheckpointTask task, InputStream in, long size, String digest, boolean leader)
            throws IOException {
        Path dir = Paths.get(Env.getServingEnv().getImageDir());
        Path temp = Files.createTempFile(dir, "offload-", ".part");
        try {
            receive(in, temp, size, digest, task);
            publish(task, dir, temp, digest, leader);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static synchronized void publish(CheckpointTask task, Path dir, Path temp, String digest, boolean leader)
            throws IOException {
        Storage storage = new Storage(dir.toString());
        long latest = storage.getLatestImageSeq();
        Path target = storage.getImageFile(task.target).toPath();
        task.check(leader);
        if (!leader && latest == task.target) {
            try (InputStream existing = Files.newInputStream(target)) {
                require(DigestUtils.sha256Hex(existing).equals(digest), "conflicting checkpoint");
            }
        } else {
            require(leader ? latest == task.base : latest < task.target, "stale image");
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        }
        try (FileChannel directory = FileChannel.open(dir, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }
}

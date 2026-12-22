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
import org.apache.doris.common.util.HttpURLUtil;
import org.apache.doris.common.util.NetUtils;
import org.apache.doris.ha.BDBHA;
import org.apache.doris.persist.Storage;
import org.apache.doris.persist.meta.MetaFooter;
import org.apache.doris.persist.meta.MetaHeader;
import org.apache.doris.system.Frontend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;
import org.apache.commons.io.IOUtils;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;

/** A verified image can be installed by the worker, the leader or a peer receiving /put. */
public final class CheckpointImage {
    private static final String EPOCH = "X-Checkpoint-Epoch";
    private static final String DIGEST = "X-Checkpoint-SHA256";
    private static final String SIGNATURE = "X-Checkpoint-Signature";
    private static final String INSTALLED = "X-Checkpoint-Installed";

    final long version;
    final String sha256;

    CheckpointImage(long version, String sha256) {
        this.version = version;
        this.sha256 = sha256;
    }

    interface Guard {
        void check() throws IOException;
    }

    static String digest(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return DigestUtils.sha256Hex(in);
        }
    }

    static void validateTerm(Env env, long epoch, String leader) throws IOException {
        if (!env.isReady() || env.isMaster() != leader.equals(env.getNodeName())
                || (env.isMaster() && env.getEpoch() != epoch)
                || !(env.getHaProtocol() instanceof BDBHA)
                || !((BDBHA) env.getHaProtocol()).matchesCheckpointTerm(epoch, leader)) {
            throw new IOException("Stale checkpoint term " + epoch);
        }
    }

    static String endpoint(Frontend fe) {
        return "http://" + NetUtils.getHostPortInAccessibleFormat(fe.getHost(), Config.http_port);
    }

    // All paths publish from a private file on the same filesystem. Never overwrite a newer image.
    static synchronized void publish(Path file, long version, long expectedBase, Guard validate)
            throws IOException {
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            IOUtils.skipFully(in, MetaHeader.read(file.toFile()).getEnd());
            if (in.readInt() != FeConstants.meta_version || in.readLong() != version) {
                throw new IOException("Unexpected checkpoint header for " + version);
            }
        }
        MetaFooter.read(file.toFile());
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Path dir = file.getParent().getParent();
        Storage storage = new Storage(dir.toString());
        if (storage.getLatestImageSeq() != expectedBase || version <= expectedBase) {
            throw new IOException("Checkpoint base changed before publish");
        }
        validate.check();
        Files.move(file, storage.getImageFile(version).toPath(), StandardCopyOption.ATOMIC_MOVE);
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    void download(Env env, Frontend source, Guard validate) throws IOException {
        Storage storage = new Storage(env.getImageDir());
        long base = storage.getLatestImageSeq();
        if (base >= version) {
            validate.check();
            return;
        }
        Path temp = Files.createTempDirectory(Paths.get(env.getImageDir()).toRealPath(), "download-");
        Path file = temp.resolve("image." + version);
        try {
            MetaHelper.getRemoteFile(endpoint(source) + "/image?version=" + version,
                    Config.sync_image_timeout_second * 1000, file.toFile(), sha256);
            publish(file, version, base, validate);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(temp);
        }
    }

    static final class Progress {
        final long installed;
        final long replayed;

        Progress(long installed, long replayed) {
            this.installed = installed;
            this.replayed = replayed;
        }
    }

    static Progress readProgress(Frontend peer) throws IOException {
        HttpURLConnection conn = HttpURLUtil.getConnectionWithNodeIdent(endpoint(peer) + "/journal_id");
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setInstanceFollowRedirects(false);
            long installed = conn.getHeaderFieldLong("X-Checkpoint-Version", -1);
            long replayed = conn.getHeaderFieldLong("id", -1);
            if (conn.getResponseCode() != 200 || installed < 0 || replayed < 0) {
                throw new IOException("Peer has no confirmed checkpoint progress");
            }
            return new Progress(installed, replayed);
        } finally {
            conn.disconnect();
        }
    }

    // Bind the existing /put pull request to the elected leader and the intended recipient.
    private String signature(Env env, String leader, String peer, long epoch) {
        String data = String.join("/", "put", leader, peer, Long.toString(epoch), Long.toString(version), sha256);
        return new HmacUtils(HmacAlgorithms.HMAC_SHA_256, env.getToken()).hmacHex(data);
    }

    void push(Env env, Frontend peer, long epoch) throws IOException {
        validateTerm(env, epoch, env.getNodeName());
        HttpURLConnection conn = HttpURLUtil.getConnectionWithNodeIdent(endpoint(peer)
                + "/put?port=" + Config.http_port + "&version=" + version);
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(Config.sync_image_timeout_second * 1000);
            conn.setRequestProperty(EPOCH, Long.toString(epoch));
            conn.setRequestProperty(DIGEST, sha256);
            conn.setRequestProperty(SIGNATURE, signature(env, env.getNodeName(), peer.getNodeName(), epoch));
            if (conn.getResponseCode() != 200 || !Long.toString(version).equals(conn.getHeaderField(INSTALLED))) {
                throw new IOException("Image installation not confirmed by " + peer.getNodeName());
            }
        } finally {
            conn.disconnect();
        }
    }

    public static void receive(Env env, Frontend leader, long version,
            HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        long epoch = Long.parseLong(request.getHeader(EPOCH));
        CheckpointImage image = new CheckpointImage(version, request.getHeader(DIGEST));
        String name = leader.getNodeName();
        validateTerm(env, epoch, name);
        String mac = request.getHeader(SIGNATURE);
        if (env.isMaster() || mac == null || env.getToken() == null || env.getToken().isEmpty()
                || !MessageDigest.isEqual(mac.getBytes(StandardCharsets.US_ASCII),
                image.signature(env, name, env.getNodeName(), epoch).getBytes(StandardCharsets.US_ASCII))) {
            throw new IOException("Invalid checkpoint installation request");
        }
        if (version <= 0 || version > env.getMaxJournalId() || !env.getCheckpointWorker().isIdle()) {
            throw new IOException("Peer not ready to install checkpoint " + version);
        }
        image.download(env, leader, () -> validateTerm(env, epoch, name));
        response.setHeader(INSTALLED, Long.toString(version));
    }
}

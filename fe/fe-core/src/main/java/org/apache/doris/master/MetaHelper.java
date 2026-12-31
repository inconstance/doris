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
import org.apache.doris.common.io.IOUtils;
import org.apache.doris.common.util.HttpURLUtil;
import org.apache.doris.common.util.NetUtils;
import org.apache.doris.httpv2.entity.ResponseBody;
import org.apache.doris.httpv2.rest.RestApiStatusCode;
import org.apache.doris.httpv2.rest.manager.HttpUtils;
import org.apache.doris.persist.Storage;
import org.apache.doris.persist.gson.GsonUtils;
import org.apache.doris.system.Frontend;

import com.google.gson.JsonParseException;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;

public class MetaHelper {
    public static final Logger LOG = LogManager.getLogger(MetaHelper.class);
    private static final String PART_SUFFIX = ".part";
    public static final String X_IMAGE_SIZE = "X-Image-Size";
    public static final String X_IMAGE_MD5 = "X-Image-Md5";
    public static final String CHECKPOINT_EPOCH = "X-Checkpoint-Epoch";
    public static final String IMAGE_SHA256 = "X-Checkpoint-SHA256";
    public static final String PUT_SIGNATURE = "X-Checkpoint-Signature";

    private static final int BUFFER_BYTES = 8 * 1024;
    private static final int CHECKPOINT_LIMIT_BYTES = 30 * 1024 * 1024;
    private static final String VALID_FILENAME_REGEX = "^(?!\\.)[a-zA-Z0-9_\\-.]+$";


    public static File getMasterImageDir() {
        String metaDir = Env.getCurrentEnv().getImageDir();
        return new File(metaDir);
    }

    public static int getLimit() {
        return CHECKPOINT_LIMIT_BYTES;
    }

    private static void completeCheck(File dir, File file, File newFile) throws IOException {
        if (!Config.meta_helper_security_mode) {
            return;
        }
        String dirPath = dir.getCanonicalPath(); // Get the canonical path of the directory
        String filePath = file.getCanonicalPath(); // Get the canonical path of the original file
        String newFilePath = newFile.getCanonicalPath(); // Get the canonical path of the new file

        // Ensure both file paths are within the specified directory to prevent path traversal attacks
        if (!filePath.startsWith(dirPath) || !newFilePath.startsWith(dirPath)) {
            throw new SecurityException("File path traversal attempt detected.");
        }

        // Ensure the original file exists and is a valid file to avoid renaming a non-existing file
        if (!file.exists() || !file.isFile()) {
            throw new IOException("Source file does not exist or is not a valid file.");
        }

    }

    // rename the .PART_SUFFIX file to filename
    public static File complete(String filename, File dir) throws IOException {
        // Validate that the filename does not contain illegal path elements
        checkIsValidFileName(filename);

        File file = new File(dir, filename + MetaHelper.PART_SUFFIX); // Original file with a specific suffix
        File newFile = new File(dir, filename); // Target file without the suffix

        completeCheck(dir, file, newFile);
        // Attempt to rename the file. If it fails, throw an exception
        if (!file.renameTo(newFile)) {
            throw new IOException("Complete file " + filename + " failed");
        }

        return newFile; // Return the newly renamed file
    }

    public static File getFile(String filename, File dir) throws IOException {
        checkIsValidFileName(filename);
        File file = new File(dir, filename + MetaHelper.PART_SUFFIX);
        checkFile(dir, file);
        return file;
    }

    private static void checkFile(File dir, File file) throws IOException {
        if (!Config.meta_helper_security_mode) {
            return;
        }
        String dirPath = dir.getCanonicalPath();
        String filePath = file.getCanonicalPath();

        if (!filePath.startsWith(dirPath)) {
            throw new SecurityException("File path traversal attempt detected.");
        }
    }

    protected static void checkIsValidFileName(String filename) {
        if (!Config.meta_helper_security_mode) {
            return;
        }
        if (StringUtils.isBlank(filename)) {
            return;
        }
        if (!filename.matches(VALID_FILENAME_REGEX)) {
            throw new IllegalArgumentException("Invalid filename : " + filename);
        }
    }

    private static void checkFile(File file) throws IOException {
        if (!Config.meta_helper_security_mode) {
            return;
        }
        if (!file.getAbsolutePath().startsWith(file.getCanonicalFile().getParent())) {
            throw new IllegalArgumentException("Invalid file path");
        }

        File parentDir = file.getParentFile();
        if (!parentDir.canWrite()) {
            throw new IOException("No write permission in directory: " + parentDir);
        }

        if (file.exists() && !file.delete()) {
            throw new IOException("Failed to delete existing file: " + file);
        }
        checkIsValidFileName(file.getName());
    }

    public static <T> ResponseBody doGet(String url, int timeout, Class<T> clazz) throws IOException {
        Map<String, String> headers = HttpURLUtil.getNodeIdentHeaders();
        LOG.info("meta helper, url: {}, timeout{}, headers: {}", url, timeout, headers);
        String response = HttpUtils.doGet(url, headers, timeout);
        return parseResponse(response, clazz);
    }

    // download file from remote node
    public static void getRemoteFile(String urlStr, int timeout, File file)
            throws IOException {
        getRemoteFile(urlStr, timeout, file, null);
    }

    static void getRemoteFile(String urlStr, int timeout, File file, String expectedDigest) throws IOException {
        HttpURLConnection conn = null;
        checkFile(file);
        OutputStream out = new FileOutputStream(file);
        try {
            conn = HttpURLUtil.getConnectionWithNodeIdent(urlStr);
            conn.setConnectTimeout(timeout);
            conn.setReadTimeout(timeout);

            if (expectedDigest != null) {
                conn.setRequestProperty(IMAGE_SHA256, expectedDigest);
                conn.setInstanceFollowRedirects(false);
            }
            // Get image size
            long imageSize = -1;
            String imageSizeStr = conn.getHeaderField(X_IMAGE_SIZE);
            if (imageSizeStr != null) {
                imageSize = Long.parseLong(imageSizeStr);
            }
            if (imageSize < 0) {
                throw new IOException(getResponse(conn));
            }
            if (expectedDigest != null && (imageSize == 0
                    || imageSize > file.getUsableSpace() - Config.checkpoint_offload_min_free_mb * 1048576L)) {
                throw new IOException("Invalid checkpoint size or insufficient disk space");
            }
            if (expectedDigest != null) {
                downloadVerifiedImage(conn, out, imageSize, expectedDigest);
                return;
            }
            String remoteMd5 = conn.getHeaderField(X_IMAGE_MD5);
            BufferedInputStream bin = new BufferedInputStream(conn.getInputStream());

            // Do not limit speed in client side.
            long bytes = IOUtils.copyBytes(bin, out, BUFFER_BYTES, CHECKPOINT_LIMIT_BYTES, true);

            if ((imageSize > 0) && (bytes != imageSize)) {
                throw new IOException("Unexpected image size, expected: " + imageSize + ", actual: " + bytes);
            }

            // if remoteMd5 not null ,we need check md5
            if (remoteMd5 != null) {
                String localMd5;
                try (FileInputStream in = new FileInputStream(file)) {
                    localMd5 = DigestUtils.md5Hex(in);
                }
                if (!remoteMd5.equals(localMd5)) {
                    throw new IOException("Unexpected image md5, expected: " + remoteMd5 + ", actual: " + localMd5);
                }
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
            if (out != null) {
                out.close();
            }
        }
    }

    static String imageDigest(Path file) throws IOException {
        try (InputStream in = CheckpointWorker.trackRead(Files.newInputStream(file))) {
            return DigestUtils.sha256Hex(in);
        }
    }

    static String imageEndpoint(Frontend fe) {
        return "http://" + NetUtils.getHostPortInAccessibleFormat(fe.getHost(), Config.http_port);
    }

    // Run once before publishing the worker, when no image creation or download can be active.
    public static void cleanStaleCheckpointDirectories(String imageDir) {
        File[] dirs = new File(imageDir).listFiles((parent, name) -> name.matches("(checkpoint|download)-[0-9]+"));
        if (dirs == null) {
            LOG.warn("Cannot list checkpoint directories in {}", imageDir);
            return;
        }
        for (File dir : dirs) {
            if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            File[] files = dir.listFiles();
            if (files == null || !Arrays.stream(files).allMatch(file ->
                    Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                            && file.getName().matches("VERSION|image\\.[0-9]+"))) {
                LOG.warn("Skipping unrecognized checkpoint directory {}", dir);
                continue;
            }
            try {
                for (File file : files) {
                    Files.deleteIfExists(file.toPath());
                }
                Files.deleteIfExists(dir.toPath());
            } catch (IOException e) {
                LOG.warn("Cannot remove stale checkpoint directory {}", dir, e);
            }
        }
    }

    public static boolean downloadImage(Env env, Frontend source, long version, String sha256,
            Storage.PublicationGuard guard) throws IOException {
        Storage storage = new Storage(env.getImageDir());
        long base = storage.getLatestImageSeq();
        if (base >= version) {
            guard.beforePublish();
            storage.getDurableImageSeq();
            return false;
        }
        Path temp = Files.createTempDirectory(Paths.get(env.getImageDir()).toRealPath(), "download-");
        Path file = temp.resolve("image." + version);
        try {
            getRemoteFile(imageEndpoint(source) + "/image?version=" + version,
                    Config.sync_image_timeout_second * 1000, file.toFile(), sha256);
            Storage.publishImage(file, version, base, guard);
            return true;
        } finally {
            deleteTempDirectory(temp);
        }
    }

    static void deleteTempDirectory(Path dir) {
        try {
            FileUtils.deleteDirectory(dir.toFile());
        } catch (IOException e) {
            LOG.warn("Failed to delete checkpoint temporary directory {}", dir, e);
        }
    }

    static long getReplayedJournalId(Frontend peer) throws IOException {
        HttpURLConnection conn = HttpURLUtil.getConnectionWithNodeIdent(imageEndpoint(peer) + "/journal_id");
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setInstanceFollowRedirects(false);
            long replayed = conn.getHeaderFieldLong("id", -1);
            if (conn.getResponseCode() != 200 || replayed < 0) {
                throw new IOException("Failed to get replayed journal ID from " + peer.getNodeName());
            }
            return replayed;
        } finally {
            conn.disconnect();
        }
    }

    // Bind the existing /put pull request to the elected leader and the intended recipient.
    public static String signImagePush(Env env, String leader, String peer, long epoch,
            long version, String sha256) {
        String data = String.join("/", "put", leader, peer, Long.toString(epoch), Long.toString(version), sha256);
        return new HmacUtils(HmacAlgorithms.HMAC_SHA_256, env.getToken()).hmacHex(data);
    }

    static void pushImage(Env env, Frontend peer, long epoch, long version, String sha256) throws IOException {
        HttpURLConnection conn = HttpURLUtil.getConnectionWithNodeIdent(imageEndpoint(peer)
                + "/put?port=" + Config.http_port + "&version=" + version);
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(Config.sync_image_timeout_second * 1000);
            conn.setRequestProperty(CHECKPOINT_EPOCH, Long.toString(epoch));
            conn.setRequestProperty(IMAGE_SHA256, sha256);
            conn.setRequestProperty(PUT_SIGNATURE,
                    signImagePush(env, env.getNodeName(), peer.getNodeName(), epoch, version, sha256));
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Image installation failed on " + peer.getNodeName());
            }
            ResponseBody<?> response = parseResponse(getResponse(conn), Object.class);
            if (response == null || response.getCode() != RestApiStatusCode.OK.code
                    || !Long.toString(version).equals(response.getData())) {
                throw new IOException("Image installation not confirmed by " + peer.getNodeName());
            }
        } catch (JsonParseException e) {
            throw new IOException("Invalid installation response from " + peer.getNodeName(), e);
        } finally {
            conn.disconnect();
        }
    }

    private static void downloadVerifiedImage(HttpURLConnection conn, OutputStream out, long size,
            String expectedDigest) throws IOException {
        MessageDigest digest = DigestUtils.getSha256Digest();
        try (DigestInputStream stream = new DigestInputStream(conn.getInputStream(), digest)) {
            long bytes = IOUtils.copyBytes(stream, out, BUFFER_BYTES, CHECKPOINT_LIMIT_BYTES, false);
            if (bytes != size || !expectedDigest.equals(Hex.encodeHexString(digest.digest()))) {
                throw new IOException("Checkpoint length or SHA-256 mismatch");
            }
        }
    }

    public static String getResponse(HttpURLConnection conn) throws IOException {
        String response;
        try (BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
            String line;
            StringBuilder sb = new StringBuilder();
            while ((line = bufferedReader.readLine()) != null) {
                sb.append(line);
            }
            response = sb.toString();
        }
        return response;
    }

    public static <T> ResponseBody parseResponse(String response, Class<T> clazz) {
        return GsonUtils.GSON.fromJson(response,
                com.google.gson.internal.$Gson$Types.newParameterizedTypeWithOwner(null, ResponseBody.class, clazz));
    }

}
